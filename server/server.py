"""FamilyChat: private, invitation-only chat API. Run behind a TLS reverse proxy."""
import argparse
import base64
import binascii
import hashlib
import hmac
import ipaddress
import json
import logging
import os
import re
import secrets
import sqlite3
import threading
import queue
import time
from functools import lru_cache
from collections import defaultdict
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from http.cookies import SimpleCookie, CookieError
from pathlib import Path
from urllib.parse import urlsplit, parse_qs, unquote

import vault as vault_mod

DB = Path(os.environ.get("FAMILYCHAT_DB", str(Path(__file__).resolve().parent / "data" / "chat.sqlite3")))
APK = Path(os.environ.get("FAMILYCHAT_APK", str(Path(__file__).resolve().parent.parent / "release" / "familychat.apk")))
VERSION = "1.9.0"
VERSION_CODE = 190
VAULT = None
E2EE_PREFIX = "e2ee1:"
E2EE_MEDIA_MAGIC = b"E2E1"
E2EE_BODY_RE = re.compile(r"^e2ee1:[A-Za-z0-9_-]{16}\.[A-Za-z0-9_-]{22,}\Z")
E2EE_SPKI_RE = re.compile(r"^[A-Za-z0-9_-]{122}\Z")
E2EE_KID_RE = re.compile(r"^[0-9a-f]{32}\Z")
E2EE_WRAP_RE = re.compile(r"^[A-Za-z0-9_-]{80}\Z")
E2EE_P256_SPKI_PREFIX = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d030107034200")
E2EE_BODY_MAX_CHARS = 24576
E2EE_MEDIA_MIN_BYTES = 33
E2EE_MEDIA_MAX_BYTES = 1048608
E2EE_MAX_ENVELOPES = 256
SEARCH_BATCH_SIZE = 500
SEARCH_MAX_MATCHES = 100
SEARCH_MAX_SCANNED = 50000
SEARCH_TIME_BUDGET_SECONDS = 2.0
EDIT_WINDOW_SECONDS = 900
AVATAR_MAX_BYTES = 196608
AVATAR_MAX_DIM = 2048
IMAGE_MAX_DIM = 8192
IMAGE_MAX_PIXELS = 25_000_000
TYPING_TTL_SECONDS = 6.0
DEFAULT_ALLOWED_ORIGINS = ("https://familychat.dataevo.com.br",)
LOCALHOST_ORIGIN_RE = re.compile(r"^http://(?:localhost|127\.0\.0\.1)(?::[0-9]{1,5})?\Z")
SENSITIVE_EXTENSIONS = (".db", ".sqlite", ".sqlite3", ".sqlite3-wal", ".sqlite3-shm", ".sql", ".bak", ".pem", ".key", ".age")
CONTROL_CHAR_RE = re.compile(r"[\x00-\x1f\x7f]")
_REDACT_PATTERNS = (
    (re.compile(r"([a-zA-Z][a-zA-Z0-9+.-]*://[^:\s/@]+:)([^@\s]+)(@)"), r"\1[REDACTED]\3"),
    (re.compile(r"(Authorization\s*:\s*(?:Bearer|Basic)\s+)([^\s,;\"']+)", re.IGNORECASE), r"\1[REDACTED]"),
    (re.compile(r"(\bBearer\s+)([A-Za-z0-9._~+/=-]{8,})", re.IGNORECASE), r"\1[REDACTED]"),
    (re.compile(r"\beyJ[A-Za-z0-9_-]{4,}\.eyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\b"), "[REDACTED_JWT]"),
    (re.compile(r"\b(?:sk|whsec|gsk|pk_live|sk_live|sk_test|rk_live|xoxb|xoxp|ghp|gho|github_pat)_[A-Za-z0-9_-]{8,}\b"), "[REDACTED_KEY]"),
    (re.compile(r"\bxkeysib-[A-Za-z0-9_-]{8,}\b"), "[REDACTED_KEY]"),
    (re.compile(r"\bAGE-SECRET-KEY-[A-Z0-9]{10,}\b"), "[REDACTED_KEY]"),
    (re.compile(r"(__Secure-familychat=)([^;\s]+)", re.IGNORECASE), r"\1[REDACTED]"),
    (re.compile(r"([\"']?(?:password|passwd|senha|token|secret|api_key|apikey|invite|recovery_code)[\"']?\s*[:=]\s*[\"']?)([^\"'\s,&;}\]]+)", re.IGNORECASE), r"\1[REDACTED]"),
)

def redact_sensitive(text):
    if not isinstance(text, str):
        text = str(text)
    for pattern, repl in _REDACT_PATTERNS:
        text = pattern.sub(repl, text)
    return text

class RedactingFilter(logging.Filter):
    def filter(self, record):
        try:
            formatted = record.getMessage()
        except Exception:
            formatted = str(record.msg)
        record.msg = redact_sensitive(formatted)
        record.args = None
        return True

def configure_logging():
    root = logging.getLogger()
    if not any(isinstance(f, RedactingFilter) for f in root.filters):
        root.addFilter(RedactingFilter())
    for handler in root.handlers:
        if not any(isinstance(f, RedactingFilter) for f in handler.filters):
            handler.addFilter(RedactingFilter())
    return logging.getLogger("familychat")

LOGGER = configure_logging()

def is_production():
    env = (os.environ.get("FAMILYCHAT_ENV") or os.environ.get("ENV") or "").strip().lower()
    return env in ("prod", "production")

def allowed_cors_origins():
    origins = set(DEFAULT_ALLOWED_ORIGINS)
    extra = os.environ.get("FAMILYCHAT_ALLOWED_ORIGINS", "")
    for item in extra.split(","):
        cleaned = item.strip().rstrip("/")
        if not cleaned or cleaned == "*":
            continue
        parsed = urlsplit(cleaned)
        if parsed.scheme in ("http", "https") and parsed.netloc and not parsed.path and not parsed.query and not parsed.fragment:
            if parsed.scheme == "https" or not is_production():
                origins.add(cleaned)
    return origins

def is_allowed_origin(origin):
    if not isinstance(origin, str):
        return False
    cleaned = origin.strip().rstrip("/")
    if not cleaned or cleaned == "*" or CONTROL_CHAR_RE.search(cleaned):
        return False
    if cleaned in allowed_cors_origins():
        return True
    if not is_production() and LOCALHOST_ORIGIN_RE.fullmatch(cleaned):
        return True
    return False

def is_sensitive_path(raw_path):
    if not isinstance(raw_path, str):
        return False
    decoded = unquote(unquote(raw_path)).replace("\\", "/")
    if decoded.startswith("/.well-known/"):
        return False
    segments = [seg for seg in decoded.split("/") if seg]
    for seg in segments:
        low = seg.lower()
        if low == ".env" or low.startswith(".env."):
            return True
        if low == ".git":
            return True
        if low.startswith("secrets."):
            return True
        if low.startswith("dockerfile"):
            return True
        if low.startswith("docker-compose") and (low.endswith(".yml") or low.endswith(".yaml")):
            return True
        if any(low.endswith(ext) for ext in SENSITIVE_EXTENSIONS):
            return True
    return False

def safe_redirect_target(raw, default="/app/"):
    if not isinstance(raw, str) or not raw:
        return default
    if any(ch in raw for ch in ("\r", "\n", "\x00", "\\")):
        return default
    if not raw.startswith("/") or raw.startswith("//"):
        return default
    parsed = urlsplit(raw)
    if parsed.scheme or parsed.netloc:
        return default
    return raw

def validate_jpeg(raw, max_dim=IMAGE_MAX_DIM, max_pixels=IMAGE_MAX_PIXELS):
    if not (isinstance(raw, (bytes, bytearray)) and len(raw) >= 4 and raw.startswith(b"\xff\xd8\xff") and raw.endswith(b"\xff\xd9")):
        return False
    i = 2
    n = len(raw)
    sof_markers = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}
    standalone = {0x01, 0xD0, 0xD1, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9}
    while i + 1 < n:
        if raw[i] != 0xFF:
            break
        while i < n and raw[i] == 0xFF:
            i += 1
        if i >= n:
            break
        marker = raw[i]
        i += 1
        if marker in standalone:
            if marker == 0xD9:
                break
            continue
        if marker == 0xDA:
            break
        if i + 2 > n:
            break
        seg_len = int.from_bytes(raw[i:i+2], "big")
        if seg_len < 2 or i + seg_len > n:
            break
        if marker in sof_markers:
            if seg_len < 7:
                return False
            height = int.from_bytes(raw[i+3:i+5], "big")
            width = int.from_bytes(raw[i+5:i+7], "big")
            if width <= 0 or height <= 0 or width > max_dim or height > max_dim or (width * height) > max_pixels:
                return False
        i += seg_len
    return True
AVATAR_PATH = re.compile(r"^/v1/avatar/([1-9][0-9]*)\Z")
TYPING_LOCK = threading.Lock()
TYPING = {}
REACTION_EMOJIS = ("👍", "❤️", "😂", "😮", "😢", "🙏")
REACTION_ORDER = {e: i for i, e in enumerate(REACTION_EMOJIS)}
DELETED_BODY = "Mensagem apagada"
WEB = Path(__file__).resolve().parent / "web"
WEB_FILES = {"/": ("index.html", "text/html; charset=utf-8"),
             "/app/": ("app.html", "text/html; charset=utf-8"),
             "/app/manifest.webmanifest": ("manifest.webmanifest", "application/manifest+json"),
             "/app/sw.js": ("sw.js", "text/javascript; charset=utf-8"),
             "/app/e2ee.js": ("e2ee.js", "text/javascript; charset=utf-8"),
             "/app/app.js": ("app.js", "text/javascript; charset=utf-8"),
             "/app/style.css": ("style.css", "text/css; charset=utf-8"),
             **{f"/app/icon-{n}.png": (f"icon-{n}.png", "image/png") for n in (180,192,512)}}
LIMITS = {}
LOCK = threading.Lock()
WAKE = threading.Condition()
PUSH_QUEUE = queue.Queue(maxsize=500)
EMAIL = re.compile(r"[^\s@]+@[^\s@]+\.[^\s@]+\Z")
SCHEMA = """
CREATE TABLE IF NOT EXISTS accounts(id INTEGER PRIMARY KEY, email TEXT UNIQUE NOT NULL, name TEXT NOT NULL, password TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS invites(email TEXT PRIMARY KEY, digest TEXT NOT NULL, expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS invite_details(email TEXT PRIMARY KEY REFERENCES invites(email) ON DELETE CASCADE, name TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS administrators(uid INTEGER PRIMARY KEY REFERENCES accounts(id));
CREATE TABLE IF NOT EXISTS admin_bootstrap(email TEXT PRIMARY KEY REFERENCES invites(email) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS disabled_accounts(uid INTEGER PRIMARY KEY REFERENCES accounts(id));
CREATE TABLE IF NOT EXISTS recovery_codes(uid INTEGER PRIMARY KEY REFERENCES accounts(id), digest TEXT NOT NULL, expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS sessions(digest TEXT PRIMARY KEY, uid INTEGER NOT NULL REFERENCES accounts(id), expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS messages(id INTEGER PRIMARY KEY AUTOINCREMENT, sender INTEGER NOT NULL REFERENCES accounts(id), target INTEGER NOT NULL, body TEXT NOT NULL, important INTEGER NOT NULL, reply INTEGER REFERENCES messages(id), created INTEGER NOT NULL, client_id TEXT NOT NULL, UNIQUE(sender,client_id));
CREATE TABLE IF NOT EXISTS receipts(mid INTEGER REFERENCES messages(id), uid INTEGER REFERENCES accounts(id), delivered INTEGER NOT NULL DEFAULT 0, seen INTEGER NOT NULL DEFAULT 0, replied INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mid,uid));
CREATE TABLE IF NOT EXISTS attachments(mid INTEGER PRIMARY KEY REFERENCES messages(id), kind TEXT NOT NULL CHECK(kind IN ('image','audio')), content BLOB NOT NULL);
CREATE TABLE IF NOT EXISTS push_keys(id INTEGER PRIMARY KEY CHECK(id=1), pem TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS push_subscriptions(endpoint TEXT PRIMARY KEY, session TEXT NOT NULL REFERENCES sessions(digest) ON DELETE CASCADE, p256dh TEXT NOT NULL, auth TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS reactions(mid INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE, uid INTEGER NOT NULL REFERENCES accounts(id), emoji TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(mid, uid));
CREATE TABLE IF NOT EXISTS deleted_messages(mid INTEGER PRIMARY KEY REFERENCES messages(id), deleted_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS edited_messages(mid INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE, edited_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS forwarded_messages(mid INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE, source_mid INTEGER REFERENCES messages(id) ON DELETE SET NULL);
CREATE TABLE IF NOT EXISTS pinned_messages(chat_a INTEGER NOT NULL, chat_b INTEGER NOT NULL, mid INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE, pinned_by INTEGER NOT NULL REFERENCES accounts(id), pinned_at INTEGER NOT NULL, PRIMARY KEY(chat_a, chat_b));
CREATE TABLE IF NOT EXISTS avatars(uid INTEGER PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE, content BLOB NOT NULL, updated INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS rate_limits(id INTEGER PRIMARY KEY AUTOINCREMENT, bucket TEXT NOT NULL, ts INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS rate_limits_bucket_ts ON rate_limits(bucket, ts);
CREATE TABLE IF NOT EXISTS session_meta(sid INTEGER PRIMARY KEY AUTOINCREMENT, digest TEXT UNIQUE NOT NULL REFERENCES sessions(digest) ON DELETE CASCADE, label TEXT NOT NULL, created INTEGER NOT NULL, last_seen INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS vault_meta(id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL, key_id TEXT NOT NULL, canary TEXT NOT NULL, created INTEGER NOT NULL, migrated_at INTEGER);
CREATE TABLE IF NOT EXISTS device_keys(session TEXT PRIMARY KEY REFERENCES sessions(digest) ON DELETE CASCADE, uid INTEGER NOT NULL REFERENCES accounts(id), kid TEXT NOT NULL, pub_spki TEXT NOT NULL, created INTEGER NOT NULL, updated INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS e2ee_messages(mid INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE, version INTEGER NOT NULL, epk TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS e2ee_envelopes(mid INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE, session TEXT NOT NULL REFERENCES sessions(digest) ON DELETE CASCADE, kid TEXT NOT NULL, wrapped TEXT NOT NULL, PRIMARY KEY(mid, session));
CREATE INDEX IF NOT EXISTS device_keys_uid ON device_keys(uid);
CREATE INDEX IF NOT EXISTS e2ee_env_session ON e2ee_envelopes(session, mid);
CREATE INDEX IF NOT EXISTS push_session ON push_subscriptions(session);
CREATE INDEX IF NOT EXISTS message_target ON messages(target,id);
CREATE INDEX IF NOT EXISTS receipt_user ON receipts(uid,mid);
CREATE INDEX IF NOT EXISTS reaction_mid ON reactions(mid);
CREATE INDEX IF NOT EXISTS pinned_mid ON pinned_messages(mid);
"""
def valid_push_endpoint(endpoint):
    if not isinstance(endpoint,str) or len(endpoint)>2048 or any(ord(x)<33 for x in endpoint): return False
    try:
        u=urlsplit(endpoint)
        host=u.hostname or ""
        return (u.scheme=="https" and u.port in (None,443) and not u.username and not u.password
                and not u.fragment and bool(u.path.strip("/"))
                and (host.endswith(".push.apple.com") or host=="push.apple.com" or host=="fcm.googleapis.com" or host=="updates.push.services.mozilla.com"))
    except ValueError: return False

def push_key(c):
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives import serialization
    row=c.execute("SELECT pem FROM push_keys WHERE id=1").fetchone()
    if row:
        pem=dec_text(row["pem"],"push_keys","pem","1")
        key=serialization.load_pem_private_key(pem.encode(),password=None)
    else:
        key=ec.generate_private_key(ec.SECP256R1())
        pem=key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption()).decode()
        c.execute("INSERT INTO push_keys VALUES(1,?)",(enc_text(pem,"push_keys","pem","1"),))
    pub=key.public_key().public_bytes(serialization.Encoding.X962,serialization.PublicFormat.UncompressedPoint)
    return base64.urlsafe_b64encode(pub).decode().rstrip("=")

def normalize_reaction(emoji):
    s=emoji.strip()
    return "❤️" if s=="\u2764" else s

def reactions_for_messages(c,mids,uid):
    if not mids: return {}
    placeholders=",".join("?" for _ in mids)
    rows=c.execute(f"""SELECT r.mid,r.uid,r.emoji,a.name FROM reactions r
        JOIN accounts a ON a.id=r.uid WHERE r.mid IN ({placeholders})
        ORDER BY r.mid,r.created ASC,r.uid ASC""",tuple(mids)).fetchall()
    grouped=defaultdict(lambda:defaultdict(lambda:{"names":[],"mine":False}))
    for r in rows:
        bucket=grouped[r["mid"]][r["emoji"]]
        bucket["names"].append(r["name"])
        if r["uid"]==uid: bucket["mine"]=True
    out={}
    for mid,by_emoji in grouped.items():
        items=[{"emoji":e,"count":len(v["names"]),"mine":v["mine"],"names":v["names"]} for e,v in by_emoji.items()]
        items.sort(key=lambda x:(-x["count"],REACTION_ORDER.get(x["emoji"],99)))
        out[mid]=items
    return out

def unread_count(c,uid):
    return c.execute("SELECT COUNT(*) FROM receipts r WHERE r.uid=? AND r.seen=0 AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=r.mid)",(uid,)).fetchone()[0]

def push_worker():
    from pywebpush import webpush, WebPushException
    import requests
    class NoRedirect(requests.Session):
        def request(self,*args,**kwargs):
            kwargs["allow_redirects"]=False
            kwargs.setdefault("timeout",8)
            return super().request(*args,**kwargs)
    while True:
        mid=PUSH_QUEUE.get()
        try:
            with db() as c:
                key=c.execute("SELECT pem FROM push_keys WHERE id=1").fetchone()
                rows=c.execute("""SELECT p.*,m.important,s.uid FROM push_subscriptions p
                    JOIN sessions s ON s.digest=p.session JOIN receipts r ON r.uid=s.uid
                    JOIN messages m ON m.id=r.mid WHERE r.mid=? AND s.expires>? AND r.seen=0
                    AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=r.mid)
                    AND s.uid NOT IN (SELECT uid FROM disabled_accounts)""",(mid,now())).fetchall()
            if not key: continue
            # pywebpush expects a base64url DER key or a PEM filename.
            from cryptography.hazmat.primitives import serialization
            pem=dec_text(key["pem"],"push_keys","pem","1")
            private=serialization.load_pem_private_key(pem.encode(),password=None)
            encoded=base64.urlsafe_b64encode(private.private_bytes(serialization.Encoding.DER,serialization.PrivateFormat.PKCS8,serialization.NoEncryption())).decode()
            for r in rows:
                if not valid_push_endpoint(r["endpoint"]): continue
                with db() as c:
                    active=c.execute("SELECT 1 FROM push_subscriptions p JOIN sessions s ON s.digest=p.session JOIN receipts r ON r.uid=s.uid WHERE p.endpoint=? AND p.session=? AND s.expires>? AND r.mid=? AND r.seen=0 AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=r.mid) AND s.uid NOT IN (SELECT uid FROM disabled_accounts)",(r["endpoint"],r["session"],now(),mid)).fetchone()
                    count=unread_count(c,r["uid"]) if active else 0
                if not active: continue
                try:
                    rid=digest(r["endpoint"])
                    p256dh=dec_text(r["p256dh"],"push_subscriptions","p256dh",rid)
                    auth=dec_text(r["auth"],"push_subscriptions","auth",rid)
                    with NoRedirect() as transport:
                        webpush(subscription_info={"endpoint":r["endpoint"],"keys":{"p256dh":p256dh,"auth":auth}},
                            data=json.dumps({"important":bool(r["important"]),"unread":count,"mid":mid,"uid":r["uid"]}),vapid_private_key=encoded,
                            vapid_claims={"sub":"https://familychat.dataevo.com.br/"},ttl=300,timeout=8,requests_session=transport)
                except WebPushException as e:
                    if e.response is not None and e.response.status_code in (404,410):
                        with db() as c: c.execute("DELETE FROM push_subscriptions WHERE endpoint=? AND session=?",(r["endpoint"],r["session"]))
                    else: print("FamilyChat: push recusado pelo provedor",flush=True)
                except Exception: print("FamilyChat: falha de transporte push",flush=True)
        except Exception: print("FamilyChat: falha na fila push",flush=True)
        finally: PUSH_QUEUE.task_done()

def now(): return int(time.time())
@lru_cache(maxsize=4)
def apk_digest(path,size,mtime_ns):
    h=hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda:f.read(65536),b""):
            h.update(chunk)
    return h.hexdigest()
def version_info():
    result={"version":VERSION,"version_code":VERSION_CODE,"apk_available":False,"min_android":8}
    if APK.is_file():
        stat=APK.stat()
        result.update(apk_available=True,apk_sha256=apk_digest(APK,stat.st_size,stat.st_mtime_ns),apk_size=stat.st_size)
    return result
def digest(value): return hashlib.sha256(value.encode()).hexdigest()
def password_hash(value, salt=None):
    salt = salt or secrets.token_hex(16)
    return salt + ":" + hashlib.scrypt(value.encode(), salt=bytes.fromhex(salt), n=16384, r=8, p=1, dklen=32).hex()
@contextmanager
def db():
    DB.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    conn = sqlite3.connect(DB, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.create_function("casefold",1,lambda v: v.casefold() if isinstance(v,str) else v, deterministic=True)
    conn.execute("PRAGMA foreign_keys=ON")
    try:
        with conn: yield conn
    finally: conn.close()
def close_vault():
    global VAULT
    if VAULT is not None:
        VAULT.close()
        VAULT = None
def enc_text(value, table, column, record_id):
    if VAULT is None:
        return value
    return VAULT.encrypt_text(value, table, column, str(record_id))
def dec_text(value, table, column, record_id):
    if value is None:
        return None
    if vault_mod.is_encrypted_text(value):
        if VAULT is None:
            raise vault_mod.VaultUnavailableError("Cofre indisponível para dado cifrado.")
        return VAULT.decrypt_text(value, table, column, str(record_id))
    return value
def enc_blob(data, table, column, record_id):
    if VAULT is None:
        return bytes(data)
    return VAULT.encrypt_blob(data, table, column, str(record_id))
def dec_blob(data, table, column, record_id):
    if data is None:
        return None
    if vault_mod.is_encrypted_blob(data):
        if VAULT is None:
            raise vault_mod.VaultUnavailableError("Cofre indisponível para dado cifrado.")
        return VAULT.decrypt_blob(data, table, column, str(record_id))
    return bytes(data)
def _has_encrypted_records(c):
    if c.execute("SELECT 1 FROM messages WHERE substr(body,1,4)='fc1:' AND length(body)>=42 LIMIT 1").fetchone():
        return True
    if c.execute("SELECT 1 FROM push_keys WHERE substr(pem,1,4)='fc1:' AND length(pem)>=42 LIMIT 1").fetchone():
        return True
    if c.execute("SELECT 1 FROM push_subscriptions WHERE (substr(p256dh,1,4)='fc1:' AND length(p256dh)>=42) OR (substr(auth,1,4)='fc1:' AND length(auth)>=42) LIMIT 1").fetchone():
        return True
    if c.execute("SELECT 1 FROM attachments WHERE substr(content,1,4)=X'46433100' AND length(content)>=32 LIMIT 1").fetchone():
        return True
    if c.execute("SELECT 1 FROM avatars WHERE substr(content,1,4)=X'46433100' AND length(content)>=32 LIMIT 1").fetchone():
        return True
    return False
def init():
    global VAULT
    if not hasattr(hashlib, 'scrypt'):
        raise RuntimeError('Python com suporte a hashlib.scrypt obrigatório')
    close_vault()
    vault_mod.assert_no_env_secret()
    os.umask(0o077)
    key_path = vault_mod.resolve_master_key_path()
    loaded_vault = None
    try:
        loaded_vault = vault_mod.Vault.from_file(key_path)
    except vault_mod.VaultKeyMissingError:
        loaded_vault = None
    require_vault = os.environ.get("FAMILYCHAT_REQUIRE_VAULT") == "1" or is_production()
    if require_vault and loaded_vault is None:
        raise vault_mod.VaultKeyMissingError("Ambiente exige arquivo de chave mestra do cofre.")
    try:
        with db() as c:
            c.execute("PRAGMA journal_mode=WAL")
            c.executescript(SCHEMA)
            meta = c.execute("SELECT version,key_id,canary,created,migrated_at FROM vault_meta WHERE id=1").fetchone()
            if loaded_vault is None:
                if meta is not None or _has_encrypted_records(c):
                    raise vault_mod.VaultKeyMissingError("Banco contém dados cifrados, mas a chave mestra está ausente.")
                VAULT = None
                return
            if meta is not None:
                if not hmac.compare_digest(meta["key_id"], loaded_vault.key_id):
                    raise vault_mod.VaultKeyMismatchError("Chave mestra não corresponde ao cofre do banco.")
                try:
                    canary_plain = loaded_vault.decrypt_text(meta["canary"], "vault_meta", "canary", "1")
                except vault_mod.VaultDecryptError as exc:
                    raise vault_mod.VaultKeyMismatchError("Canário do cofre inválido para a chave informada.") from exc
                if canary_plain != vault_mod.CANARY_PLAINTEXT:
                    raise vault_mod.VaultKeyMismatchError("Canário do cofre divergente.")
            else:
                canary_ct = loaded_vault.encrypt_text(vault_mod.CANARY_PLAINTEXT, "vault_meta", "canary", "1")
                c.execute("INSERT INTO vault_meta(id,version,key_id,canary,created,migrated_at) VALUES(1,1,?,?,?,NULL)", (loaded_vault.key_id, canary_ct, now()))
            VAULT = loaded_vault
    except Exception:
        if loaded_vault is not None and VAULT is not loaded_vault:
            loaded_vault.close()
        raise
def allow(key, maximum, window):
    t=time.monotonic()
    with LOCK:
        if len(LIMITS)>4096:
            for k,v in list(LIMITS.items()):
                if not v or t-v[-1]>3600: LIMITS.pop(k,None)
            if len(LIMITS)>4096 and key not in LIMITS: return False
        old=[v for v in LIMITS.get(key,[]) if t-v<window]
        if len(old)>=maximum: return False
        LIMITS[key]=old+[t]
        return True
def allow_persistent(key, maximum, window):
    if ":" in key:
        prefix, raw = key.split(":", 1)
        bucket = prefix + ":" + digest(raw)
    else:
        bucket = key + ":" + digest(key)
    ts_now = now()
    cutoff = ts_now - window
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        c.execute("DELETE FROM rate_limits WHERE bucket=? AND ts<=?", (bucket, cutoff))
        count = c.execute("SELECT COUNT(*) FROM rate_limits WHERE bucket=?", (bucket,)).fetchone()[0]
        if count >= maximum:
            return False
        c.execute("INSERT INTO rate_limits(bucket,ts) VALUES(?,?)", (bucket, ts_now))
        if ts_now % 31 == 0:
            c.execute("DELETE FROM rate_limits WHERE ts<=?", (ts_now - 86400,))
    return True
def normalize_device_label(raw, is_web, user_agent):
    if isinstance(raw, str):
        cleaned = re.sub(r"[\x00-\x1f\x7f]", " ", raw)
        cleaned = " ".join(cleaned.split())[:64].strip()
        if cleaned:
            return cleaned
    if is_web:
        ua = (user_agent or "").lower()
        if "iphone" in ua: return "iPhone / Web"
        if "ipad" in ua: return "iPad / Web"
        if "android" in ua: return "Android / Web"
        if "macintosh" in ua or "mac os x" in ua: return "Mac / Web"
        if "windows" in ua: return "Windows / Web"
        if "linux" in ua: return "Linux / Web"
        return "Navegador Web"
    return "Android"
def email(value):
    if not isinstance(value,str): raise Problem(400,"E-mail inválido")
    value=value.strip().lower()
    if len(value)>254 or not EMAIL.fullmatch(value): raise Problem(400,"E-mail inválido")
    return value
def issue(c,uid,label="Android"):
    token=secrets.token_urlsafe(32)
    td=digest(token)
    ts=now()
    c.execute("DELETE FROM sessions WHERE expires<?",(ts,))
    c.execute("INSERT INTO sessions VALUES(?,?,?)",(td,uid,ts+30*86400))
    c.execute("INSERT INTO session_meta(digest,label,created,last_seen) VALUES(?,?,?,?)",(td,label,ts,ts))
    c.execute("DELETE FROM sessions WHERE uid=? AND digest NOT IN (SELECT digest FROM sessions WHERE uid=? ORDER BY expires DESC,rowid DESC LIMIT 10)",(uid,uid))
    return {"token":token,"uid":uid}
def touch_session(c,token_digest,default_label):
    ts=now()
    row=c.execute("SELECT last_seen FROM session_meta WHERE digest=?",(token_digest,)).fetchone()
    if row is None:
        srow=c.execute("SELECT expires FROM sessions WHERE digest=?",(token_digest,)).fetchone()
        if srow is not None:
            created=max(0,int(srow["expires"])-30*86400)
            c.execute("INSERT OR IGNORE INTO session_meta(digest,label,created,last_seen) VALUES(?,?,?,?)",(token_digest,default_label,created,ts))
    elif ts-int(row["last_seen"])>=300:
        c.execute("UPDATE session_meta SET last_seen=? WHERE digest=?",(ts,token_digest))
def recovery_code(c,uid):
    code=secrets.token_urlsafe(24)
    c.execute("INSERT INTO recovery_codes VALUES(?,?,?) ON CONFLICT(uid) DO UPDATE SET digest=excluded.digest,expires=excluded.expires",(uid,digest(code),now()+3600))
    return code
def is_admin(c,uid):
    return c.execute("SELECT 1 FROM administrators WHERE uid=?",(uid,)).fetchone() is not None
def make_invite(c,mail,name="",admin=False):
    require(c.execute("SELECT 1 FROM accounts WHERE email=?",(mail,)).fetchone() is None,409,"Conta já cadastrada")
    require(admin or c.execute("SELECT 1 FROM admin_bootstrap WHERE email=?",(mail,)).fetchone() is None,409,"Convite reservado ao administrador")
    code=secrets.token_urlsafe(24)
    expires=now()+3*86400
    c.execute("INSERT INTO invites(email,digest,expires) VALUES(?,?,?) ON CONFLICT(email) DO UPDATE SET digest=excluded.digest,expires=excluded.expires",(mail,digest(code),expires))
    c.execute("INSERT INTO invite_details(email,name) VALUES(?,?) ON CONFLICT(email) DO UPDATE SET name=excluded.name",(mail,name))
    if admin:
        c.execute("INSERT OR IGNORE INTO admin_bootstrap(email) VALUES(?)",(mail,))
    return {"email":mail,"name":name,"code":code,"expires":expires}
class Problem(Exception):
    def __init__(self,status,message): self.status=status; self.message=message
def require(ok,status=400,message="Dados inválidos"):
    if not ok: raise Problem(status,message)
def integer(value, minimum=0):
    require(type(value) is int and value>=minimum and value<2**63)
    return value
def chat_key(uid,target):
    return (0,0) if target==0 else (min(uid,target),max(uid,target))
def _purge_typing_locked(now_mono):
    for k,(_,exp) in list(TYPING.items()):
        if exp<=now_mono: TYPING.pop(k,None)
def set_typing(uid,target,state):
    ca,cb=chat_key(uid,target)
    key=(ca,cb,uid)
    t=time.monotonic()
    with TYPING_LOCK:
        _purge_typing_locked(t)
        if state=="idle":
            TYPING.pop(key,None)
            return
        if len(TYPING)>=1024 and key not in TYPING:
            oldest=min(TYPING.items(),key=lambda kv:kv[1][1])[0]
            TYPING.pop(oldest,None)
        TYPING[key]=(state,t+TYPING_TTL_SECONDS)
def clear_typing_user(uid):
    with TYPING_LOCK:
        for k in [k for k in TYPING if k[2]==uid]:
            TYPING.pop(k,None)
def clear_typing_chat(uid,target):
    ca,cb=chat_key(uid,target)
    with TYPING_LOCK:
        TYPING.pop((ca,cb,uid),None)
def typing_for_chat(c,uid,target):
    ca,cb=chat_key(uid,target)
    t=time.monotonic()
    with TYPING_LOCK:
        _purge_typing_locked(t)
        active={u:st for (a,b,u),(st,exp) in TYPING.items() if a==ca and b==cb and u!=uid and exp>t}
    if not active: return []
    placeholders=",".join("?" for _ in active)
    rows=c.execute(f"SELECT id,name FROM accounts WHERE id IN ({placeholders}) AND id NOT IN (SELECT uid FROM disabled_accounts)",tuple(active.keys())).fetchall()
    out=[{"uid":r["id"],"name":r["name"],"state":active[r["id"]]} for r in rows]
    out.sort(key=lambda x:(x["name"].casefold(),x["uid"]))
    return out
def avatar_updated_for(c,target_uid):
    row=c.execute("SELECT updated FROM avatars WHERE uid=?",(target_uid,)).fetchone()
    return int(row["updated"]) if row is not None else 0
def validate_spki_b64url(spki_b64):
    require(isinstance(spki_b64,str) and E2EE_SPKI_RE.fullmatch(spki_b64) is not None,400,"Chave pública E2EE inválida")
    try:
        der=base64.urlsafe_b64decode(spki_b64+"==")
    except (ValueError,binascii.Error):
        raise Problem(400,"Chave pública E2EE inválida")
    require(len(der)==91 and der[:26]==E2EE_P256_SPKI_PREFIX and der[26]==0x04,400,"Chave pública E2EE inválida")
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives import serialization
    try:
        pub=serialization.load_der_public_key(der)
    except Exception:
        raise Problem(400,"Chave pública E2EE inválida")
    require(isinstance(pub,ec.EllipticCurvePublicKey) and isinstance(pub.curve,ec.SECP256R1),400,"Chave pública E2EE inválida")
    return der,hashlib.sha256(der).hexdigest()[:32]
def ensure_session_meta(c,token_digest,default_label):
    row=c.execute("SELECT sid FROM session_meta WHERE digest=?",(token_digest,)).fetchone()
    if row is not None:
        return int(row["sid"])
    ts=now()
    srow=c.execute("SELECT expires FROM sessions WHERE digest=?",(token_digest,)).fetchone()
    created=max(0,int(srow["expires"])-30*86400) if srow is not None else ts
    c.execute("INSERT OR IGNORE INTO session_meta(digest,label,created,last_seen) VALUES(?,?,?,?)",(token_digest,default_label,created,ts))
    row=c.execute("SELECT sid FROM session_meta WHERE digest=?",(token_digest,)).fetchone()
    return int(row["sid"])
def parse_e2ee_payload(c,e2ee_obj,allowed_uids):
    require(isinstance(e2ee_obj,dict),400,"Envelope E2EE inválido")
    ver=e2ee_obj.get("v")
    require(type(ver) is int and ver==1,400,"Versão E2EE não suportada")
    epk=e2ee_obj.get("epk")
    validate_spki_b64url(epk)
    envelopes=e2ee_obj.get("envelopes")
    require(isinstance(envelopes,dict) and 1<=len(envelopes)<=E2EE_MAX_ENVELOPES,400,"Envelopes E2EE inválidos")
    parsed_sids=[]
    for sid_key,env in envelopes.items():
        require(isinstance(sid_key,str) and sid_key.isdigit() and int(sid_key)>=1,400,"Sessão de envelope E2EE inválida")
        require(isinstance(env,dict),400,"Envelope E2EE inválido")
        kid=env.get("kid")
        w=env.get("w")
        require(isinstance(kid,str) and E2EE_KID_RE.fullmatch(kid) is not None,400,"Identificador de chave E2EE inválido")
        require(isinstance(w,str) and E2EE_WRAP_RE.fullmatch(w) is not None,400,"Chave cifrada E2EE inválida")
        try:
            raw_w=base64.urlsafe_b64decode(w)
        except (ValueError,binascii.Error):
            raise Problem(400,"Chave cifrada E2EE inválida")
        require(len(raw_w)==60,400,"Chave cifrada E2EE inválida")
        parsed_sids.append((int(sid_key),kid,w))
    sid_list=[s for s,_,_ in parsed_sids]
    placeholders=",".join("?" for _ in sid_list)
    active_rows=c.execute(
        f"SELECT sm.sid,sm.digest,s.uid FROM session_meta sm JOIN sessions s ON s.digest=sm.digest WHERE sm.sid IN ({placeholders}) AND s.expires>?",
        (*sid_list,now()),
    ).fetchall()
    allowed_set=set(allowed_uids)
    sid_to_digest={}
    for r in active_rows:
        require(int(r["uid"]) in allowed_set,400,"Envelope E2EE destinado a sessão fora da conversa")
        sid_to_digest[int(r["sid"])]=r["digest"]
    resolved=[]
    for sid_int,kid,w in parsed_sids:
        sd=sid_to_digest.get(sid_int)
        if sd is not None:
            resolved.append((sd,kid,w))
    require(bool(resolved),400,"Nenhum dispositivo ativo nos envelopes E2EE")
    return ver,epk,resolved
def save_e2ee_message(c,mid,ver,epk,resolved_envelopes):
    c.execute("DELETE FROM e2ee_envelopes WHERE mid=?",(mid,))
    c.execute("INSERT INTO e2ee_messages(mid,version,epk) VALUES(?,?,?) ON CONFLICT(mid) DO UPDATE SET version=excluded.version,epk=excluded.epk",(mid,ver,epk))
    c.executemany("INSERT INTO e2ee_envelopes(mid,session,kid,wrapped) VALUES(?,?,?,?)",[(mid,sd,kid,w) for sd,kid,w in resolved_envelopes])
def e2ee_for_messages(c,mids,session_digest):
    uniq=list(dict.fromkeys(m for m in mids if m is not None))
    if not uniq: return {}
    placeholders=",".join("?" for _ in uniq)
    meta_rows=c.execute(f"SELECT mid,version,epk FROM e2ee_messages WHERE mid IN ({placeholders})",tuple(uniq)).fetchall()
    if not meta_rows: return {}
    env_map={}
    if session_digest:
        env_rows=c.execute(f"SELECT mid,kid,wrapped FROM e2ee_envelopes WHERE session=? AND mid IN ({placeholders})",(session_digest,*uniq)).fetchall()
        env_map={r["mid"]:r for r in env_rows}
    out={}
    for r in meta_rows:
        mid=r["mid"]
        env=env_map.get(mid)
        if env is not None:
            out[mid]={"v":r["version"],"epk":r["epk"],"kid":env["kid"],"w":env["wrapped"]}
        else:
            out[mid]={"v":r["version"],"missing_key":True}
    return out
def pinned_for_chat(c,uid,target,session_digest=None):
    ca,cb=chat_key(uid,target)
    row=c.execute("""SELECT pm.mid AS id,m.sender,m.target,m.client_id,a.name AS sender_name,m.body,
        (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind,
        em.edited_at,pm.pinned_by,pb.name AS pinned_by_name,pm.pinned_at
        FROM pinned_messages pm
        JOIN messages m ON m.id=pm.mid
        JOIN accounts a ON a.id=m.sender
        JOIN accounts pb ON pb.id=pm.pinned_by
        LEFT JOIN edited_messages em ON em.mid=m.id
        WHERE pm.chat_a=? AND pm.chat_b=?
        AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=pm.mid)
        AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))""",(ca,cb,uid,uid)).fetchone()
    if row is None: return None
    d=dict(row)
    d["body"]=dec_text(d["body"],"messages","body",d["id"])
    e2ee_info=e2ee_for_messages(c,[d["id"]],session_digest).get(d["id"])
    if e2ee_info is not None:
        d["e2ee"]=e2ee_info
        d["preview"]="🔒 Mensagem criptografada"
        return d
    kind=d["media_kind"]
    body=d["body"]
    if kind=="image":
        cap="" if (not body or body.strip() in ("","📷 Imagem","mídia")) else body.strip()
        preview=("📷 "+cap[:158]) if cap else "📷 Imagem"
    elif kind=="audio":
        preview="🎤 Mensagem de voz"
    else:
        preview=body[:160]
    d["preview"]=preview
    return d
def _hydrate_message_rows(c,rows,uid,session_digest=None):
    items=[dict(r) for r in rows]
    mids=[item["id"] for item in items]
    rx=reactions_for_messages(c,mids,uid)
    reply_ids=[item["_reply_id"] for item in items if item.get("_reply_id") is not None]
    e2ee_map=e2ee_for_messages(c,mids+reply_ids,session_digest)
    for item in items:
        item["body"]=dec_text(item["body"],"messages","body",item["id"])
        e2ee_info=e2ee_map.get(item["id"])
        if e2ee_info is not None:
            item["e2ee"]=e2ee_info
        rid=item.pop("_reply_id",None)
        rbody_raw=item.pop("_reply_body",None)
        rdel=bool(item.pop("_reply_deleted",0))
        rkind=item.pop("_reply_media_kind",None)
        rtarget=item.pop("_reply_target",None)
        rclient_id=item.pop("_reply_client_id",None)
        if rid is None:
            item["reply_preview"]=None
        elif rdel:
            item["reply_preview"]=DELETED_BODY
        else:
            rbody=dec_text(rbody_raw,"messages","body",rid)
            re2ee=e2ee_map.get(rid)
            if re2ee is not None:
                item["reply_preview"]=rbody
                item["reply_e2ee"]={"id":rid,"sender":item["reply_sender"],"target":rtarget,"client_id":rclient_id,"media_kind":rkind,"e2ee":re2ee}
            elif rkind=="image" and rbody!="📷 Imagem":
                item["reply_preview"]="📷 "+rbody[:158]
            else:
                item["reply_preview"]=rbody[:160]
        item["deleted"]=bool(item["deleted"])
        item["edited_at"]=None if item["deleted"] else item["edited_at"]
        item["forwarded"]=False if item["deleted"] else bool(item["forwarded"])
        item["reply_from_group"]=bool(item["reply_from_group"])
        item["reactions"]=rx.get(item["id"],[])
    return items
_MSG_SELECT_SQL="""SELECT m.*,a.name AS sender_name,
      (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind,
      EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted,
      em.edited_at AS edited_at,
      EXISTS(SELECT 1 FROM forwarded_messages fm WHERE fm.mid=m.id) AS forwarded,
      (SELECT COUNT(*) FROM receipts WHERE mid=m.id) AS recipients,
      (SELECT COUNT(*) FROM receipts WHERE mid=m.id AND delivered>0) AS delivered,
      (SELECT COUNT(*) FROM receipts WHERE mid=m.id AND seen>0) AS seen,
      (SELECT COUNT(*) FROM receipts WHERE mid=m.id AND replied>0) AS replied,
      COALESCE(r.replied,0) AS my_replied,
      p.sender AS reply_sender,
      pa_acc.name AS reply_sender_name,
      (p.id IS NOT NULL AND p.target=0 AND m.target!=0) AS reply_from_group,
      p.id AS _reply_id,
      p.body AS _reply_body,
      p.target AS _reply_target,
      p.client_id AS _reply_client_id,
      EXISTS(SELECT 1 FROM deleted_messages pd WHERE pd.mid=p.id) AS _reply_deleted,
      (SELECT kind FROM attachments pa WHERE pa.mid=p.id) AS _reply_media_kind
      FROM messages m JOIN accounts a ON a.id=m.sender LEFT JOIN receipts r ON r.mid=m.id AND r.uid=?
      LEFT JOIN edited_messages em ON em.mid=m.id
      LEFT JOIN messages p ON p.id=m.reply AND (p.sender=? OR EXISTS(SELECT 1 FROM receipts pr WHERE pr.mid=p.id AND pr.uid=?))
      LEFT JOIN accounts pa_acc ON pa_acc.id=p.sender"""
def search_message_rows(c,uid,target,query,session_digest=None):
    needle=query.casefold()
    if target==0:
        join_sql="LEFT JOIN receipts r ON r.mid=m.id AND r.uid=?"
        where="m.target=0 AND (m.sender=? OR r.uid=?)"
        base_args=(uid,uid,uid)
    else:
        join_sql=""
        where="((m.sender=? AND m.target=?) OR (m.sender=? AND m.target=?))"
        base_args=(uid,target,target,uid)
    matched_ids=[]
    last_id=None
    scanned=0
    deadline=time.monotonic()+SEARCH_TIME_BUDGET_SECONDS
    while len(matched_ids)<SEARCH_MAX_MATCHES and scanned<SEARCH_MAX_SCANNED and time.monotonic()<deadline:
        cursor_sql=" AND m.id < ?" if last_id is not None else ""
        args=(*base_args,last_id,SEARCH_BATCH_SIZE) if last_id is not None else (*base_args,SEARCH_BATCH_SIZE)
        batch=c.execute(
            f"""SELECT m.id,m.body FROM messages m {join_sql}
                WHERE ({where}) AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id){cursor_sql}
                ORDER BY m.id DESC LIMIT ?""",
            args,
        ).fetchall()
        if not batch:
            break
        for row in batch:
            last_id=row["id"]
            scanned+=1
            plain=dec_text(row["body"],"messages","body",row["id"])
            if plain.startswith(E2EE_PREFIX):
                continue
            if needle in plain.casefold():
                matched_ids.append(row["id"])
                if len(matched_ids)>=SEARCH_MAX_MATCHES:
                    break
            if scanned>=SEARCH_MAX_SCANNED or time.monotonic()>=deadline:
                break
        if len(batch)<SEARCH_BATCH_SIZE:
            break
    if not matched_ids:
        return []
    placeholders=",".join("?" for _ in matched_ids)
    rows=c.execute(
        f"{_MSG_SELECT_SQL} WHERE m.id IN ({placeholders}) ORDER BY m.id ASC",
        (uid,uid,uid,*matched_ids),
    ).fetchall()
    return _hydrate_message_rows(c,rows,uid,session_digest)
def message_rows(c,uid,target,query=None,anchor=None,newer=False,before=None,limit=None,session_digest=None):
    if query is not None:
        return search_message_rows(c,uid,target,query,session_digest=session_digest)
    if target==0:
        where="m.target=0 AND (m.sender=? OR r.uid=?)"
        args=(uid,uid)
    else:
        where="((m.sender=? AND m.target=?) OR (m.sender=? AND m.target=?))"
        args=(uid,target,target,uid)
    if anchor is not None:
        where=f"({where}) AND m.id {'>' if newer else '<='} ?"
        args=(*args,anchor)
    if before is not None:
        where=f"({where}) AND m.id < ?"
        args=(*args,before)
    order="ASC" if newer else "DESC"
    if limit is None: limit=50 if (anchor is not None or before is not None) else 100
    rows=c.execute(f"{_MSG_SELECT_SQL} WHERE {where} ORDER BY m.id {order} LIMIT {limit}",(uid,uid,uid,*args)).fetchall()
    return _hydrate_message_rows(c,rows if newer else list(reversed(rows)),uid,session_digest)
def message_page(c,uid,target,anchor=None,before=None,page_size=100,session_digest=None):
    raw=message_rows(c,uid,target,anchor=anchor,before=before,limit=page_size+1,session_digest=session_digest)
    has_more=len(raw)>page_size
    if has_more: raw=raw[-page_size:]
    return raw,has_more
def conversations(c,uid,session_digest=None):
    contacts=[{"id":0,"name":"Família","avatar_updated":0}]+[dict(r) for r in c.execute("SELECT a.id,a.name,COALESCE(av.updated,0) AS avatar_updated FROM accounts a LEFT JOIN avatars av ON av.uid=a.id WHERE a.id!=? AND a.id NOT IN (SELECT uid FROM disabled_accounts) ORDER BY a.name",(uid,))]
    last_ids=[]
    for contact in contacts:
        target=contact["id"]
        if target==0:
            where="m.target=0 AND (m.sender=? OR r.uid=?)"
            args=(uid,uid)
        else:
            where="((m.sender=? AND m.target=?) OR (m.sender=? AND m.target=?))"
            args=(uid,target,target,uid)
        row=c.execute(f"""SELECT m.id,m.body,m.created,m.sender,m.target,m.client_id,a.name AS sender_name,
            (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind,
            EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted
            FROM messages m JOIN accounts a ON a.id=m.sender
            LEFT JOIN receipts r ON r.mid=m.id AND r.uid=?
            WHERE {where} ORDER BY m.id DESC LIMIT 1""",(uid,*args)).fetchone()
        unread=c.execute(f"""SELECT COUNT(*) FROM messages m JOIN receipts r ON r.mid=m.id AND r.uid=?
            WHERE ({where}) AND r.seen=0 AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id)""",(uid,*args)).fetchone()[0]
        last=dict(row) if row else None
        if last is not None:
            last["body"]=dec_text(last["body"],"messages","body",last["id"])
            last["deleted"]=bool(last["deleted"])
            last_ids.append(last["id"])
        contact.update({"last":last,"unread":unread})
    e2ee_map=e2ee_for_messages(c,last_ids,session_digest)
    for contact in contacts:
        last=contact["last"]
        if last is not None and last["id"] in e2ee_map:
            last["e2ee"]=e2ee_map[last["id"]]
    return sorted(contacts,key=lambda x:(-(x["last"]["id"] if x["last"] else 0),x["id"]!=0,x["name"].lower()))
class Handler(BaseHTTPRequestHandler):
    protocol_version="HTTP/1.0"
    server_version="FamilyChat"
    sys_version=""
    def version_string(self): return "FamilyChat"
    def log_message(self,*args): pass  # Never log paths, bodies, emails or tokens.
    def setup(self):
        super().setup()
        self.connection.settimeout(35)
    def is_https_request(self):
        if os.environ.get("FAMILYCHAT_HSTS") == "1":
            return True
        peer = (self.client_address[0] if self.client_address else "") or ""
        try:
            peer_addr = ipaddress.ip_address(peer)
        except ValueError:
            return False
        if peer_addr.is_loopback or peer_addr.is_private:
            proto = (self.headers.get("X-Forwarded-Proto") or "").split(",")[0].strip().lower()
            if proto == "https":
                return True
        return False
    def send_cors_headers(self):
        self.send_header("Vary","Origin")
        origin=self.headers.get("Origin") if self.headers else None
        if origin and is_allowed_origin(origin):
            self.send_header("Access-Control-Allow-Origin",origin.strip().rstrip("/"))
            self.send_header("Access-Control-Allow-Credentials","true")
    def send_security_headers(self,csp=None):
        self.send_header("X-Content-Type-Options","nosniff")
        self.send_header("X-Frame-Options","DENY")
        self.send_header("Referrer-Policy","no-referrer")
        self.send_header("Cross-Origin-Opener-Policy","same-origin")
        self.send_header("Cross-Origin-Resource-Policy","same-origin")
        self.send_header("Permissions-Policy","camera=(self), microphone=(self), geolocation=(), payment=(), usb=()")
        self.send_header("Content-Security-Policy",csp or "default-src 'none'; frame-ancestors 'none'; base-uri 'none'")
        if self.is_https_request():
            self.send_header("Strict-Transport-Security","max-age=31536000; includeSubDomains")
        self.send_cors_headers()
    def send_error(self,code,message=None,explain=None):
        safe_messages={
            400:"Requisição inválida",
            401:"Entre novamente",
            403:"Acesso negado",
            404:"Recurso não encontrado",
            405:"Método não permitido",
            413:"Conteúdo muito grande",
            414:"Endereço muito longo",
            429:"Muitas solicitações",
            431:"Cabeçalhos muito grandes",
            500:"Serviço indisponível",
            501:"Método não suportado",
        }
        err_text=safe_messages.get(code,"Erro na requisição" if 400<=code<500 else "Serviço indisponível")
        accept=(self.headers.get("Accept","") if self.headers else "").lower()
        req_path=urlsplit(getattr(self,"path","") or "").path
        wants_html=("text/html" in accept and "application/json" not in accept and not req_path.startswith("/v1/"))
        try:
            if wants_html:
                body=f"<!doctype html><html lang='pt-BR'><head><meta charset='utf-8'><title>FamilyChat</title></head><body><h1>{int(code)}</h1><p>{err_text}</p></body></html>".encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type","text/html; charset=utf-8")
                self.send_header("Content-Length",str(len(body)))
                self.send_header("Cache-Control","no-store")
                self.send_security_headers()
                self.end_headers()
                if getattr(self,"command","")!="HEAD":
                    self.wfile.write(body)
            else:
                self.send_json(code,{"error":err_text})
        except (BrokenPipeError,ConnectionResetError,TimeoutError):
            pass
    def client_ip(self):
        peer = (self.client_address[0] if self.client_address else "") or ""
        try:
            peer_addr = ipaddress.ip_address(peer)
        except ValueError:
            return peer or "unknown"
        if peer_addr.is_loopback or peer_addr.is_private:
            xff = self.headers.get("X-Forwarded-For", "")
            if xff:
                for part in reversed(xff.split(",")):
                    candidate = part.strip()
                    if not candidate:
                        continue
                    try:
                        return str(ipaddress.ip_address(candidate))
                    except ValueError:
                        continue
            xri = (self.headers.get("X-Real-IP") or "").strip()
            if xri:
                try:
                    return str(ipaddress.ip_address(xri))
                except ValueError:
                    pass
        return str(peer_addr)
    def send_json(self,status,payload):
        content=json.dumps(payload,ensure_ascii=False,separators=(",",":")).encode()
        self.send_response(status)
        self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Content-Length",str(len(content)))
        self.send_header("Cache-Control","no-store")
        self.send_security_headers()
        if getattr(self,"web_cookie",None) is not None:
            self.send_header("Set-Cookie",self.web_cookie)
        self.end_headers()
        self.wfile.write(content)
    def send_binary(self,status,mime,content):
        self.send_response(status)
        self.send_header("Content-Type",mime)
        self.send_header("Content-Length",str(len(content)))
        self.send_header("Cache-Control","private, no-store")
        self.send_security_headers()
        self.end_headers()
        self.wfile.write(content)
    def download(self):
        require(APK.is_file(),404,"Aplicativo ainda indisponível")
        with APK.open("rb") as f:
            self.send_response(200)
            self.send_header("Content-Type","application/vnd.android.package-archive")
            self.send_header("Content-Disposition",f'attachment; filename="FamilyChat-{VERSION}.apk"')
            self.send_header("Content-Length",str(os.fstat(f.fileno()).st_size))
            self.send_security_headers()
            self.send_header("Cache-Control","no-store")
            self.end_headers()
            while True:
                chunk=f.read(65536)
                if not chunk: break
                self.wfile.write(chunk)
    def web_file(self,path):
        name,mime=WEB_FILES[path]
        content=(WEB/name).read_bytes()
        self.send_response(200)
        self.send_header("Content-Type",mime)
        self.send_header("Content-Length",str(len(content)))
        self.send_security_headers("default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob:; media-src 'self' blob:; connect-src 'self'; worker-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        self.send_header("Cache-Control","no-store")
        self.end_headers()
        self.wfile.write(content)
    def body(self,limit=16384):
        require(self.headers.get("Content-Type","").split(";")[0].strip().lower()=="application/json",415,"Formato inválido")
        try: size=int(self.headers.get("Content-Length","0"))
        except ValueError: raise Problem(400,"Dados inválidos")
        require(0<size<=limit,413,"Mensagem muito grande")
        try:
            value=json.loads(self.rfile.read(size).decode("utf-8"))
            # Reject invalid Unicode, including escaped unpaired surrogates.
            json.dumps(value,ensure_ascii=False).encode("utf-8")
        except (ValueError,UnicodeError): raise Problem(400,"JSON inválido")
        require(isinstance(value,dict))
        return value
    def auth_token(self):
        value=self.headers.get("Authorization","")
        if not value and self.headers.get("X-FamilyChat-Web")=="1":
            try:
                cookie=SimpleCookie(self.headers.get("Cookie",""))
                if "__Secure-familychat" in cookie: value="Bearer "+cookie["__Secure-familychat"].value
            except CookieError: pass
        require(value.startswith("Bearer ") and len(value)<100,401,"Entre novamente")
        return value[7:]
    def auth(self,c):
        row=c.execute("SELECT uid FROM sessions WHERE digest=? AND expires>? AND uid NOT IN (SELECT uid FROM disabled_accounts)",(digest(self.auth_token()),now())).fetchone()
        require(row is not None,401,"Entre novamente")
        expected=self.headers.get("X-FamilyChat-Uid")
        if expected is not None: require(expected==str(row["uid"]),401,"Sessão alterada. Entre novamente.")
        return row["uid"]
    def do_GET(self): self.handle_api("GET")
    def do_POST(self): self.handle_api("POST")
    def do_OPTIONS(self):
        path=urlsplit(self.path).path
        if is_sensitive_path(path):
            return self.send_json(403,{"error":"Acesso negado"})
        origin=self.headers.get("Origin")
        if origin and is_allowed_origin(origin):
            self.send_response(204)
            self.send_security_headers()
            self.send_header("Access-Control-Allow-Methods","GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers","Authorization, Content-Type, X-FamilyChat-Web, X-FamilyChat-Uid")
            self.send_header("Access-Control-Max-Age","600")
            self.send_header("Content-Length","0")
            self.end_headers()
            return
        self.send_json(403,{"error":"Origem não permitida"})
    def do_PUT(self): self.send_error(405)
    def do_DELETE(self): self.send_error(405)
    def do_PATCH(self): self.send_error(405)
    def do_HEAD(self): self.send_error(405)
    def do_TRACE(self): self.send_error(405)
    def handle_api(self,method):
        try:
            path=urlsplit(self.path).path
            if is_sensitive_path(path):
                return self.send_json(403,{"error":"Acesso negado"})
            if path in WEB_FILES and method=="GET": return self.web_file(path)
            if path=="/app" and method=="GET":
                self.send_response(302); self.send_header("Location",safe_redirect_target("/app/")); self.send_security_headers(); self.end_headers(); return
            if self.headers.get("X-FamilyChat-Web")=="1":
                require(self.headers.get("Sec-Fetch-Site") in (None,"same-origin","none"),403,"Origem inválida")
            if path=="/download/familychat.apk" and method=="GET": return self.download()
            if path=="/v1/version" and method=="GET":
                return self.send_json(200,version_info())
            if path=="/health" and method=="GET":
                with db() as c: c.execute("SELECT 1")
                return self.send_json(200,{"status":"ok","version":VERSION})
            if path=="/v1/recover" and method=="POST":
                data=self.body()
                mail=email(data.get("email"))
                require(allow_persistent("recover-global",30,60) and allow_persistent("recover:"+mail,5,900) and allow_persistent("recover-ip:"+self.client_ip(),15,900),429,"Aguarde antes de tentar novamente")
                code,pw=data.get("code"),data.get("password")
                require(isinstance(code,str) and 1<=len(code)<=128 and isinstance(pw,str) and 6<=len(pw)<=128)
                with db() as c:
                    c.execute("BEGIN IMMEDIATE")
                    row=c.execute("SELECT a.id,r.digest FROM accounts a JOIN recovery_codes r ON r.uid=a.id WHERE a.email=? AND r.expires>? AND a.id NOT IN (SELECT uid FROM disabled_accounts)",(mail,now())).fetchone()
                    require(row is not None and hmac.compare_digest(row["digest"],digest(code.strip())),403,"Código inválido ou expirado")
                    c.execute("UPDATE accounts SET password=? WHERE id=?",(password_hash(pw),row["id"]))
                    c.execute("DELETE FROM sessions WHERE uid=?",(row["id"],))
                    c.execute("DELETE FROM recovery_codes WHERE uid=?",(row["id"],))
                return self.send_json(200,{"ok":True})
            if path in ("/v1/register","/v1/login") and method=="POST":
                data=self.body()
                mail=email(data.get("email"))
                require(allow_persistent("auth-global",60,60) and allow_persistent("auth:"+mail,8,900) and allow_persistent("auth-ip:"+self.client_ip(),25,900),429,"Aguarde antes de tentar novamente")
                pw=data.get("password")
                require(isinstance(pw,str) and 1<=len(pw)<=128)
                device_label=normalize_device_label(data.get("device"),self.headers.get("X-FamilyChat-Web")=="1",self.headers.get("User-Agent",""))
                if path.endswith("register"):
                    require(len(pw)>=6,400,"Use pelo menos 6 caracteres")
                    name=data.get("name")
                    code=data.get("invite")
                    require(isinstance(name,str) and 1<=len(name.strip())<=50 and not CONTROL_CHAR_RE.search(name) and isinstance(code,str) and len(code)<=128)
                    hashed=password_hash(pw)
                    with db() as c:
                        c.execute("BEGIN IMMEDIATE")
                        row=c.execute("SELECT digest FROM invites WHERE email=? AND expires>?",(mail,now())).fetchone()
                        require(row is not None and hmac.compare_digest(row["digest"],digest(code.strip())),403,"Convite inválido ou expirado")
                        require(c.execute("SELECT id FROM accounts WHERE email=?",(mail,)).fetchone() is None,409,"Conta já cadastrada")
                        uid=c.execute("INSERT INTO accounts(email,name,password) VALUES(?,?,?)",(mail,name.strip(),hashed)).lastrowid
                        if c.execute("SELECT 1 FROM admin_bootstrap WHERE email=?",(mail,)).fetchone():
                            c.execute("INSERT INTO administrators(uid) VALUES(?)",(uid,))
                        c.execute("DELETE FROM invites WHERE email=?",(mail,))
                        result=issue(c,uid,device_label)
                else:
                    with db() as c:
                        c.execute("BEGIN IMMEDIATE")
                        row=c.execute("SELECT id,password FROM accounts WHERE email=? AND id NOT IN (SELECT uid FROM disabled_accounts)",(mail,)).fetchone()
                        stored=row["password"] if row else "0"*32+":"+"0"*64
                        actual=password_hash(pw,stored.split(":")[0])
                        require(row is not None and hmac.compare_digest(stored,actual),401,"E-mail ou senha inválidos")
                        result=issue(c,row["id"],device_label)
                if self.headers.get("X-FamilyChat-Web")=="1":
                    self.web_cookie="__Secure-familychat="+result.pop("token")+"; Path=/v1; Secure; HttpOnly; SameSite=Strict; Max-Age=2592000"
                return self.send_json(200,result)
            with db() as c:
                uid=self.auth(c)
                if path!="/v1/events":
                    touch_session(c,digest(self.auth_token()),normalize_device_label(None,self.headers.get("X-FamilyChat-Web")=="1",self.headers.get("User-Agent","")))
            require(allow("api:"+str(uid),240,60),429,"Muitas solicitações")
            m_avatar=AVATAR_PATH.fullmatch(path) if method=="GET" else None
            if m_avatar is not None:
                target_uid=integer(int(m_avatar.group(1)),1)
                with db() as c:
                    self.auth(c)
                    row=c.execute("""SELECT av.content FROM avatars av
                        JOIN accounts a ON a.id=av.uid
                        WHERE av.uid=? AND av.uid NOT IN (SELECT uid FROM disabled_accounts)""",(target_uid,)).fetchone()
                require(row is not None,404,"Avatar indisponível")
                return self.send_binary(200,"image/jpeg",dec_blob(row["content"],"avatars","content",target_uid))
            if path=="/v1/events" and method=="GET":
                # Deliver only events for this user; bounded long polling, no background tracking.
                query=parse_qs(urlsplit(self.path).query)
                try: after=int(query.get("after",["0"])[0])
                except ValueError: raise Problem(400,"Cursor inválido")
                require(0<=after<2**63)
                cur_digest=digest(self.auth_token())
                deadline=time.monotonic()+22
                while True:
                    with db() as c:
                        self.auth(c)
                        rows=c.execute("""SELECT m.id,m.sender,m.target,m.body,m.important,m.client_id,a.name AS sender_name,
                            (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind
                            FROM receipts r JOIN messages m ON m.id=r.mid JOIN accounts a ON a.id=m.sender
                            WHERE r.uid=? AND m.id>? AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) ORDER BY m.id LIMIT 50""",(uid,after)).fetchall()
                        if rows or time.monotonic()>=deadline:
                            e2ee_map=e2ee_for_messages(c,[r["id"] for r in rows],cur_digest)
                            events=[]
                            for r in rows:
                                d=dict(r)
                                d["body"]=dec_text(d["body"],"messages","body",d["id"])
                                if d["id"] in e2ee_map:
                                    d["e2ee"]=e2ee_map[d["id"]]
                                events.append(d)
                            return self.send_json(200,{"events":events})
                    with WAKE: WAKE.wait(timeout=min(1,max(0,deadline-time.monotonic())))
            data=self.body(1900000 if path in ("/v1/send","/v1/forward") else 300000 if path=="/v1/avatar" else 98304 if path=="/v1/edit" else 16384) if method=="POST" else {}
            cur_digest=digest(self.auth_token())
            default_lbl=normalize_device_label(None,self.headers.get("X-FamilyChat-Web")=="1",self.headers.get("User-Agent",""))
            notify_new_mid=None
            clear_typing_target=None
            clear_typing_uid=None
            with db() as c:
                self.auth(c)
                if path=="/v1/me" and method=="GET":
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    me_row=c.execute("SELECT name FROM accounts WHERE id=?",(uid,)).fetchone()
                    sid=ensure_session_meta(c,cur_digest,default_lbl)
                    dk=c.execute("SELECT kid FROM device_keys WHERE session=?",(cur_digest,)).fetchone()
                    result={"admin":is_admin(c,uid),"uid":uid,"name":me_row["name"] if me_row else "","avatar_updated":avatar_updated_for(c,uid),"encryption_at_rest":bool(VAULT is not None),"sid":sid,"e2ee_supported":True,"has_device_key":dk is not None,"kid":dk["kid"] if dk is not None else None}
                elif path=="/v1/keys/publish" and method=="POST":
                    require(allow("keys-publish:"+str(uid),30,60),429,"Muitas solicitações")
                    pub_spki=data.get("pub_spki")
                    _,kid=validate_spki_b64url(pub_spki)
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    sid=ensure_session_meta(c,cur_digest,default_lbl)
                    ts=now()
                    c.execute("""INSERT INTO device_keys(session,uid,kid,pub_spki,created,updated) VALUES(?,?,?,?,?,?)
                        ON CONFLICT(session) DO UPDATE SET uid=excluded.uid,kid=excluded.kid,pub_spki=excluded.pub_spki,updated=excluded.updated""",
                        (cur_digest,uid,kid,pub_spki,ts,ts))
                    result={"ok":True,"sid":sid,"kid":kid}
                elif path=="/v1/keys" and method=="GET":
                    query=parse_qs(urlsplit(self.path).query)
                    raw_target=query.get("target",[None])[0]
                    require(raw_target is not None and raw_target.isdigit(),400,"Conversa inválida")
                    target=integer(int(raw_target),0)
                    require(target!=uid,400,"Conversa inválida")
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    ts=now()
                    c.execute("DELETE FROM sessions WHERE expires<=?",(ts,))
                    if target==0:
                        participants=[dict(r) for r in c.execute("SELECT id,name FROM accounts WHERE id NOT IN (SELECT uid FROM disabled_accounts) ORDER BY id").fetchall()]
                    else:
                        peer=c.execute("SELECT id,name FROM accounts WHERE id=? AND id NOT IN (SELECT uid FROM disabled_accounts)",(target,)).fetchone()
                        require(peer is not None,404,"Contato não encontrado")
                        me_acc=c.execute("SELECT id,name FROM accounts WHERE id=?",(uid,)).fetchone()
                        participants=[dict(me_acc),dict(peer)] if me_acc else [dict(peer)]
                    p_ids=[p["id"] for p in participants]
                    placeholders=",".join("?" for _ in p_ids)
                    c.execute(f"""INSERT OR IGNORE INTO session_meta(digest,label,created,last_seen)
                        SELECT s.digest,'Sessão anterior',MAX(0,s.expires-2592000),?
                        FROM sessions s LEFT JOIN session_meta sm ON sm.digest=s.digest
                        WHERE s.uid IN ({placeholders}) AND s.expires>? AND sm.digest IS NULL""",(ts,*p_ids,ts))
                    dev_rows=c.execute(f"""SELECT sm.sid,dk.uid,dk.kid,dk.pub_spki,sm.label
                        FROM device_keys dk
                        JOIN sessions s ON s.digest=dk.session
                        JOIN session_meta sm ON sm.digest=dk.session
                        WHERE dk.uid IN ({placeholders}) AND s.expires>?
                        ORDER BY dk.uid ASC,sm.sid ASC""",(*p_ids,ts)).fetchall()
                    devices=[{"sid":int(r["sid"]),"uid":int(r["uid"]),"kid":r["kid"],"pub_spki":r["pub_spki"],"label":r["label"]} for r in dev_rows]
                    uids_with_keys={d["uid"] for d in devices}
                    unencrypted=[{"uid":p["id"],"name":p["name"]} for p in participants if p["id"] not in uids_with_keys]
                    result={"target":target,"devices":devices,"participants_total":len(participants),"participants_with_keys":len(uids_with_keys),"unencrypted_members":unencrypted}
                elif path=="/v1/avatar" and method=="POST":
                    require(allow("avatar:"+str(uid),20,3600),429,"Aguarde antes de alterar a foto novamente")
                    raw_b64=data.get("data")
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    if raw_b64 is None or raw_b64=="":
                        c.execute("DELETE FROM avatars WHERE uid=?",(uid,))
                        result={"ok":True,"avatar_updated":0}
                    else:
                        require(isinstance(raw_b64,str),400,"Foto de perfil inválida")
                        try: raw=base64.b64decode(raw_b64,validate=True)
                        except (ValueError,binascii.Error): raise Problem(400,"Foto de perfil inválida")
                        require(len(raw)>0,400,"Foto de perfil inválida")
                        require(len(raw)<=AVATAR_MAX_BYTES,413,"Foto de perfil excede 192 KB")
                        require(validate_jpeg(raw,max_dim=AVATAR_MAX_DIM),400,"Formato de imagem inválido")
                        prev_row=c.execute("SELECT updated FROM avatars WHERE uid=?",(uid,)).fetchone()
                        prev=prev_row["updated"] if prev_row is not None else None
                        ts=max(now(),(prev+1) if prev is not None else 0)
                        c.execute("INSERT INTO avatars(uid,content,updated) VALUES(?,?,?) ON CONFLICT(uid) DO UPDATE SET content=excluded.content,updated=excluded.updated",(uid,enc_blob(raw,"avatars","content",uid),ts))
                        result={"ok":True,"avatar_updated":ts}
                elif path=="/v1/typing" and method=="POST":
                    require(allow("typing:"+str(uid),120,60),429,"Muitas solicitações")
                    target=integer(data.get("target"))
                    state=data.get("state")
                    require(target!=uid and state in ("typing","recording","idle"),400,"Dados inválidos")
                    if target>0:
                        require(c.execute("SELECT 1 FROM accounts WHERE id=? AND id NOT IN (SELECT uid FROM disabled_accounts)",(target,)).fetchone() is not None,404,"Contato não encontrado")
                    set_typing(uid,target,state)
                    result={"ok":True}
                elif path=="/v1/unread" and method=="GET":
                    result={"unread":unread_count(c,uid)}
                elif path=="/v1/push/key" and method=="GET":
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    result={"key":push_key(c)}
                elif path=="/v1/push/subscribe" and method=="POST":
                    require(self.headers.get("X-FamilyChat-Web")=="1",403,"Disponível para o aplicativo web")
                    endpoint=data.get("endpoint"); keys=data.get("keys")
                    require(valid_push_endpoint(endpoint) and isinstance(keys,dict),400,"Assinatura inválida")
                    def valid_key(value,size):
                        if not isinstance(value,str) or not re.fullmatch(r"[A-Za-z0-9_-]+={0,2}",value): return False
                        try: return len(base64.urlsafe_b64decode(value+"="*(-len(value)%4)))==size
                        except (ValueError,binascii.Error): return False
                    require(valid_key(keys.get("p256dh"),65) and valid_key(keys.get("auth"),16),400,"Chaves inválidas")
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    session=digest(self.auth_token())
                    rid=digest(endpoint)
                    enc_p256dh=enc_text(keys["p256dh"],"push_subscriptions","p256dh",rid)
                    enc_auth=enc_text(keys["auth"],"push_subscriptions","auth",rid)
                    c.execute("DELETE FROM push_subscriptions WHERE session=? AND endpoint!=?",(session,endpoint))
                    c.execute("INSERT INTO push_subscriptions VALUES(?,?,?,?) ON CONFLICT(endpoint) DO UPDATE SET session=excluded.session,p256dh=excluded.p256dh,auth=excluded.auth",(endpoint,session,enc_p256dh,enc_auth))
                    result={"ok":True}
                elif path=="/v1/push/unsubscribe" and method=="POST":
                    ep=data.get("endpoint")
                    require(isinstance(ep,str) and 1<=len(ep)<=2048,400,"Assinatura inválida")
                    c.execute("DELETE FROM push_subscriptions WHERE endpoint=? AND session=?",(ep,digest(self.auth_token())))
                    result={"ok":True}
                elif path=="/v1/sessions" and method=="GET":
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    ts=now()
                    c.execute("DELETE FROM sessions WHERE uid=? AND expires<=?",(uid,ts))
                    c.execute("""INSERT OR IGNORE INTO session_meta(digest,label,created,last_seen)
                        SELECT s.digest,CASE WHEN s.digest=? THEN ? ELSE 'Sessão anterior' END,MAX(0,s.expires-2592000),?
                        FROM sessions s LEFT JOIN session_meta sm ON sm.digest=s.digest
                        WHERE s.uid=? AND sm.digest IS NULL""",(cur_digest,default_lbl,ts,uid))
                    rows=c.execute("""SELECT sm.sid AS id,sm.label,sm.created,sm.last_seen,s.expires,(s.digest=?) AS current,
                        dk.kid AS kid
                        FROM sessions s JOIN session_meta sm ON sm.digest=s.digest
                        LEFT JOIN device_keys dk ON dk.session=s.digest
                        WHERE s.uid=? ORDER BY (s.digest=?) DESC,sm.last_seen DESC,sm.sid DESC""",(cur_digest,uid,cur_digest)).fetchall()
                    result={"sessions":[{**dict(r),"current":bool(r["current"]),"has_e2ee":bool(r["kid"])} for r in rows]}
                elif path=="/v1/sessions/revoke" and method=="POST":
                    require(allow("sessions-revoke:"+str(uid),30,60),429,"Muitas solicitações")
                    sid=integer(data.get("id"),1)
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    cur_digest=digest(self.auth_token())
                    row=c.execute("""SELECT s.digest FROM sessions s JOIN session_meta sm ON sm.digest=s.digest
                        WHERE sm.sid=? AND s.uid=? AND s.expires>?""",(sid,uid,now())).fetchone()
                    require(row is not None,404,"Sessão não encontrada")
                    require(not hmac.compare_digest(row["digest"],cur_digest),400,"Use Sair da conta para encerrar este aparelho")
                    c.execute("DELETE FROM push_subscriptions WHERE session=?",(row["digest"],))
                    c.execute("DELETE FROM sessions WHERE digest=? AND uid=?",(row["digest"],uid))
                    result={"ok":True}
                elif path=="/v1/sessions/revoke-others" and method=="POST":
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    c.execute("DELETE FROM sessions WHERE uid=? AND digest!=?",(uid,digest(self.auth_token())))
                    result={"ok":True}
                elif path=="/v1/password" and method=="POST":
                    old,new=data.get("current"),data.get("password")
                    require(isinstance(old,str) and 1<=len(old)<=128 and isinstance(new,str) and 6<=len(new)<=128)
                    require(allow_persistent("password:"+str(uid),5,900),429,"Aguarde antes de tentar novamente")
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    stored=c.execute("SELECT password FROM accounts WHERE id=?",(uid,)).fetchone()[0]
                    require(hmac.compare_digest(stored,password_hash(old,stored.split(":")[0])),403,"Senha atual incorreta")
                    c.execute("UPDATE accounts SET password=? WHERE id=?",(password_hash(new),uid))
                    c.execute("DELETE FROM sessions WHERE uid=? AND digest!=?",(uid,digest(self.auth_token())))
                    c.execute("DELETE FROM recovery_codes WHERE uid=?",(uid,))
                    result={"ok":True}
                elif path.startswith("/v1/admin/"):
                    self.auth(c)
                    require(is_admin(c,uid),403,"Acesso exclusivo do administrador")
                    if path=="/v1/admin/invite" and method=="POST":
                        require(allow_persistent("invite:"+str(uid),20,3600),429,"Aguarde antes de criar novos convites")
                    elif path=="/v1/admin/recovery" and method=="POST":
                        require(allow_persistent("recovery-issue:"+str(uid),10,3600),429,"Aguarde antes de gerar outro código")
                    if method=="POST": c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    require(is_admin(c,uid),403,"Acesso exclusivo do administrador")
                    if path=="/v1/admin/family" and method=="GET":
                        result={"members":[dict(r) for r in c.execute("""SELECT a.id,a.name,a.email,
                            EXISTS(SELECT 1 FROM administrators WHERE uid=a.id) AS admin,
                            EXISTS(SELECT 1 FROM disabled_accounts WHERE uid=a.id) AS disabled
                            FROM accounts a ORDER BY admin DESC,a.name""")],
                            "invites":[dict(r) for r in c.execute("""SELECT i.email,i.expires,COALESCE(d.name,'') AS name
                            FROM invites i LEFT JOIN invite_details d ON d.email=i.email
                            WHERE i.email NOT IN (SELECT email FROM admin_bootstrap) ORDER BY i.expires DESC""")]}
                    elif path=="/v1/admin/invite" and method=="POST":
                        mail=email(data.get("email"))
                        name=data.get("name")
                        require(isinstance(name,str) and 1<=len(name.strip())<=50 and not CONTROL_CHAR_RE.search(name),400,"Informe o nome")
                        result=make_invite(c,mail,name.strip())
                    elif path=="/v1/admin/cancel" and method=="POST":
                        mail=email(data.get("email"))
                        require(c.execute("SELECT 1 FROM admin_bootstrap WHERE email=?",(mail,)).fetchone() is None,403)
                        c.execute("DELETE FROM invites WHERE email=?",(mail,))
                        result={"ok":True}
                    elif path=="/v1/admin/recovery" and method=="POST":
                        member=integer(data.get("id"),1)
                        require(not is_admin(c,member),403,"Recuperação do administrador exige o operador")
                        require(c.execute("SELECT 1 FROM accounts WHERE id=? AND id NOT IN (SELECT uid FROM disabled_accounts)",(member,)).fetchone() is not None,404)
                        result={"code":recovery_code(c,member),"expires":now()+3600}
                    elif path=="/v1/admin/member" and method=="POST":
                        member=integer(data.get("id"),1)
                        disabled=data.get("disabled")
                        require(type(disabled) is bool)
                        require(member!=uid and not is_admin(c,member),403,"Não é possível bloquear um administrador")
                        require(c.execute("SELECT 1 FROM accounts WHERE id=?",(member,)).fetchone() is not None,404)
                        if disabled:
                            c.execute("INSERT OR IGNORE INTO disabled_accounts VALUES(?)",(member,))
                            c.execute("DELETE FROM sessions WHERE uid=?",(member,))
                            c.execute("DELETE FROM recovery_codes WHERE uid=?",(member,))
                            clear_typing_uid=member
                        else: c.execute("DELETE FROM disabled_accounts WHERE uid=?",(member,))
                        result={"ok":True}
                    else: raise Problem(404,"Rota não encontrada")
                elif path=="/v1/people" and method=="GET":
                    result={"people":[dict(r) for r in c.execute("SELECT a.id,a.name,COALESCE(av.updated,0) AS avatar_updated FROM accounts a LEFT JOIN avatars av ON av.uid=a.id WHERE a.id!=? AND a.id NOT IN (SELECT uid FROM disabled_accounts) ORDER BY a.name",(uid,))]}
                elif path=="/v1/conversations" and method=="GET":
                    result={"conversations":conversations(c,uid,session_digest=cur_digest),"unread":unread_count(c,uid)}
                elif path=="/v1/pending-replies" and method=="GET":
                    rows=c.execute("""SELECT m.id,m.sender,m.target,m.body,m.important,m.client_id,a.name AS sender_name,
                        (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind
                        FROM receipts r JOIN messages m ON m.id=r.mid JOIN accounts a ON a.id=m.sender
                        WHERE r.uid=? AND r.replied=0 AND m.important=1 AND m.created>=?
                        AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id)
                        AND m.sender NOT IN (SELECT uid FROM disabled_accounts)
                        ORDER BY m.id DESC LIMIT 50""",(uid,now()-86400)).fetchall()
                    e2ee_map=e2ee_for_messages(c,[r["id"] for r in rows],cur_digest)
                    pending=[]
                    for r in rows:
                        d=dict(r)
                        d["body"]=dec_text(d["body"],"messages","body",d["id"])
                        if d["id"] in e2ee_map:
                            d["e2ee"]=e2ee_map[d["id"]]
                        pending.append(d)
                    result={"pending":pending}
                elif path=="/v1/reply-requests" and method=="GET":
                    # A sender sees their own requests and recipient receipts; a recipient
                    # sees only their own receipt, never another member's private status.
                    query="""SELECT m.id,m.sender,m.target,m.body,m.created,m.client_id,
                        (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind,
                        a.name AS sender_name,r.uid AS recipient_id,b.name AS recipient_name,
                        r.delivered,r.seen,r.replied,
                        EXISTS(SELECT 1 FROM disabled_accounts d WHERE d.uid=r.uid) AS disabled
                        FROM messages m JOIN receipts r ON r.mid=m.id
                        JOIN accounts a ON a.id=m.sender JOIN accounts b ON b.id=r.uid
                        WHERE m.important=1 AND {}=? AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id)
                        ORDER BY (r.replied>0),m.id DESC,r.uid LIMIT 100"""
                    sent_rows=c.execute(query.format("m.sender"),(uid,)).fetchall()
                    recv_rows=c.execute(query.format("r.uid"),(uid,)).fetchall()
                    e2ee_map=e2ee_for_messages(c,[r["id"] for r in sent_rows]+[r["id"] for r in recv_rows],cur_digest)
                    sent=[]
                    for r in sent_rows:
                        d=dict(r)
                        d["body"]=dec_text(d["body"],"messages","body",d["id"])
                        if d["id"] in e2ee_map:
                            d["e2ee"]=e2ee_map[d["id"]]
                        sent.append(d)
                    received=[]
                    for r in recv_rows:
                        d=dict(r)
                        d["body"]=dec_text(d["body"],"messages","body",d["id"])
                        if d["id"] in e2ee_map:
                            d["e2ee"]=e2ee_map[d["id"]]
                        received.append(d)
                    result={"sent":sent,"received":received}
                elif path=="/v1/media" and method=="POST":
                    mid=integer(data.get("id"),1)
                    row=c.execute("""SELECT a.kind,a.content,m.sender,m.target,m.client_id FROM attachments a JOIN messages m ON m.id=a.mid
                        WHERE a.mid=? AND NOT EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id)
                        AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts WHERE mid=m.id AND uid=?))""",(mid,uid,uid)).fetchone()
                    require(row is not None,404,"Mídia indisponível")
                    raw=dec_blob(row["content"],"attachments","content",mid)
                    e2ee_info=e2ee_for_messages(c,[mid],cur_digest).get(mid)
                    result={"kind":row["kind"],"data":base64.b64encode(raw).decode("ascii"),"sender":row["sender"],"target":row["target"],"client_id":row["client_id"]}
                    if e2ee_info is not None:
                        result["e2ee"]=e2ee_info
                elif path=="/v1/search" and method=="POST":
                    require(allow("search:"+str(uid),30,60),429,"Muitas buscas")
                    target=integer(data.get("target"))
                    query=data.get("query")
                    require(target!=uid and isinstance(query,str) and 1<=len(query.strip())<=120)
                    result={"messages":search_message_rows(c,uid,target,query.strip(),session_digest=cur_digest)}
                elif path=="/v1/history" and method=="POST":
                    target=integer(data.get("target"))
                    require(target!=uid)
                    if target: require(c.execute("SELECT id FROM accounts WHERE id=?",(target,)).fetchone() is not None,404,"Contato não encontrado")
                    anchor=data.get("anchor")
                    before=data.get("before")
                    require(not (anchor is not None and before is not None),400,"Parâmetros inválidos")
                    chat_typing=typing_for_chat(c,uid,target)
                    chat_avatar=0 if target==0 else avatar_updated_for(c,target)
                    if before is not None:
                        before=integer(before,1)
                        msgs,has_more=message_page(c,uid,target,before=before,page_size=50,session_digest=cur_digest)
                        result={"messages":msgs,"has_more":has_more,"pinned":pinned_for_chat(c,uid,target,session_digest=cur_digest),"typing":chat_typing,"avatar_updated":chat_avatar}
                    elif anchor is None:
                        msgs,has_more=message_page(c,uid,target,page_size=100,session_digest=cur_digest)
                        result={"messages":msgs,"has_more":has_more,"pinned":pinned_for_chat(c,uid,target,session_digest=cur_digest),"typing":chat_typing,"avatar_updated":chat_avatar}
                    else:
                        anchor=integer(anchor,1)
                        older,has_more=message_page(c,uid,target,anchor=anchor,page_size=50,session_digest=cur_digest)
                        require(older and older[-1]["id"]==anchor,404,"Mensagem indisponível nesta conversa")
                        result={"messages":older+message_rows(c,uid,target,anchor=anchor,newer=True,limit=50,session_digest=cur_digest),"has_more":has_more,"pinned":pinned_for_chat(c,uid,target,session_digest=cur_digest),"typing":chat_typing,"avatar_updated":chat_avatar}
                elif path=="/v1/react" and method=="POST":
                    require(allow("react:"+str(uid),120,60),429,"Muitas solicitações")
                    mid=integer(data.get("id"),1)
                    emoji=data.get("emoji")
                    require(emoji is None or isinstance(emoji,str),400,"Reação inválida")
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    msg=c.execute("""SELECT m.id,EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted
                        FROM messages m WHERE m.id=? AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))""",(mid,uid,uid)).fetchone()
                    require(msg is not None,404,"Mensagem indisponível")
                    require(not msg["deleted"],409,"Mensagem apagada")
                    cleaned="" if emoji is None else normalize_reaction(emoji)
                    if not cleaned:
                        c.execute("DELETE FROM reactions WHERE mid=? AND uid=?",(mid,uid))
                    else:
                        require(cleaned in REACTION_ORDER,400,"Reação inválida")
                        existing=c.execute("SELECT emoji FROM reactions WHERE mid=? AND uid=?",(mid,uid)).fetchone()
                        if existing is not None and existing["emoji"]==cleaned:
                            c.execute("DELETE FROM reactions WHERE mid=? AND uid=?",(mid,uid))
                        else:
                            c.execute("INSERT INTO reactions(mid,uid,emoji,created) VALUES(?,?,?,?) ON CONFLICT(mid,uid) DO UPDATE SET emoji=excluded.emoji,created=excluded.created",(mid,uid,cleaned,now()))
                    result={"ok":True,"id":mid,"reactions":reactions_for_messages(c,[mid],uid).get(mid,[])}
                elif path=="/v1/delete" and method=="POST":
                    require(allow("delete:"+str(uid),40,60),429,"Muitas solicitações")
                    mid=integer(data.get("id"),1)
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    msg=c.execute("""SELECT m.id,m.sender,EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted
                        FROM messages m WHERE m.id=? AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))""",(mid,uid,uid)).fetchone()
                    require(msg is not None,404,"Mensagem não encontrada")
                    require(msg["sender"]==uid,403,"Você só pode apagar suas próprias mensagens")
                    if not msg["deleted"]:
                        ts=now()
                        c.execute("INSERT INTO deleted_messages(mid,deleted_at) VALUES(?,?)",(mid,ts))
                        c.execute("UPDATE messages SET body=?,important=0 WHERE id=?",(enc_text(DELETED_BODY,"messages","body",mid),mid))
                        c.execute("UPDATE receipts SET delivered=MAX(delivered,?),seen=MAX(seen,?) WHERE mid=?",(ts,ts,mid))
                        c.execute("DELETE FROM attachments WHERE mid=?",(mid,))
                        c.execute("DELETE FROM reactions WHERE mid=?",(mid,))
                        c.execute("DELETE FROM edited_messages WHERE mid=?",(mid,))
                        c.execute("DELETE FROM pinned_messages WHERE mid=?",(mid,))
                        c.execute("DELETE FROM e2ee_envelopes WHERE mid=?",(mid,))
                        c.execute("DELETE FROM e2ee_messages WHERE mid=?",(mid,))
                    result={"ok":True,"id":mid,"deleted":True}
                elif path=="/v1/edit" and method=="POST":
                    require(allow("edit:"+str(uid),40,60),429,"Muitas solicitações")
                    mid=integer(data.get("id"),1)
                    body=data.get("body")
                    e2ee_raw=data.get("e2ee")
                    require(isinstance(body,str),400,"Dados inválidos")
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    msg=c.execute("""SELECT m.id,m.sender,m.target,m.body,m.created,
                        (SELECT kind FROM attachments WHERE mid=m.id) AS media_kind,
                        EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted,
                        EXISTS(SELECT 1 FROM e2ee_messages em2 WHERE em2.mid=m.id) AS is_e2ee,
                        em.edited_at
                        FROM messages m LEFT JOIN edited_messages em ON em.mid=m.id
                        WHERE m.id=? AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))""",(mid,uid,uid)).fetchone()
                    require(msg is not None,404,"Mensagem não encontrada")
                    require(msg["sender"]==uid,403,"Você só pode editar suas próprias mensagens")
                    require(not msg["deleted"],409,"Mensagem apagada")
                    require(msg["media_kind"]!="audio",400,"Mensagens de voz não podem ser editadas")
                    ts=now()
                    require(ts-msg["created"]<=EDIT_WINDOW_SECONDS,409,"Prazo de 15 minutos para edição expirado")
                    old_body=dec_text(msg["body"],"messages","body",mid)
                    is_e2ee_msg=bool(msg["is_e2ee"]) or old_body.startswith(E2EE_PREFIX)
                    if is_e2ee_msg:
                        require(e2ee_raw is not None,400,"Mensagem criptografada exige novo envelope E2EE")
                        require(len(body)<=E2EE_BODY_MAX_CHARS and E2EE_BODY_RE.fullmatch(body) is not None,400,"Corpo E2EE inválido")
                        if msg["target"]==0:
                            allowed_uids={r[0] for r in c.execute("SELECT id FROM accounts WHERE id NOT IN (SELECT uid FROM disabled_accounts)")}
                        else:
                            allowed_uids={uid,msg["target"]}
                        e2ee_ver,e2ee_epk,e2ee_envs=parse_e2ee_payload(c,e2ee_raw,allowed_uids)
                        new_body=body
                        c.execute("UPDATE messages SET body=? WHERE id=?",(enc_text(new_body,"messages","body",mid),mid))
                        save_e2ee_message(c,mid,e2ee_ver,e2ee_epk,e2ee_envs)
                        c.execute("INSERT INTO edited_messages(mid,edited_at) VALUES(?,?) ON CONFLICT(mid) DO UPDATE SET edited_at=excluded.edited_at",(mid,ts))
                        edited_at=ts
                        e2ee_out=e2ee_for_messages(c,[mid],cur_digest).get(mid)
                        result={"ok":True,"id":mid,"body":new_body,"edited_at":edited_at,"e2ee":e2ee_out}
                    else:
                        require(e2ee_raw is None and not body.startswith(E2EE_PREFIX),400,"Envelope E2EE inválido")
                        cleaned=body.strip()
                        require(len(cleaned)<=4000,400,"Limite de 4000 caracteres")
                        if msg["media_kind"] is None:
                            require(len(cleaned)>=1,400,"A mensagem não pode ficar vazia")
                            new_body=cleaned
                        else:
                            new_body=cleaned or "📷 Imagem"
                        if new_body!=old_body:
                            c.execute("UPDATE messages SET body=? WHERE id=?",(enc_text(new_body,"messages","body",mid),mid))
                            c.execute("INSERT INTO edited_messages(mid,edited_at) VALUES(?,?) ON CONFLICT(mid) DO UPDATE SET edited_at=excluded.edited_at",(mid,ts))
                            edited_at=ts
                        else:
                            edited_at=msg["edited_at"]
                        result={"ok":True,"id":mid,"body":new_body,"edited_at":edited_at}
                elif path=="/v1/forward" and method=="POST":
                    require(allow("send:"+str(uid),40,60),429,"Muitas mensagens")
                    source_id=integer(data.get("source_id"),1)
                    target=integer(data.get("target"))
                    client=data.get("client_id")
                    e2ee_raw=data.get("e2ee")
                    require(target!=uid and isinstance(client,str) and 8<=len(client)<=64 and not any(ord(ch)<33 or ord(ch)==127 for ch in client))
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    previous=c.execute("""SELECT m.id,m.target,m.important,m.reply,fm.source_mid
                        FROM messages m LEFT JOIN forwarded_messages fm ON fm.mid=m.id
                        WHERE m.sender=? AND m.client_id=?""",(uid,client)).fetchone()
                    if previous is not None:
                        require(previous["source_mid"] is not None and previous["source_mid"]==source_id and previous["target"]==target and previous["reply"] is None and previous["important"]==0,409,"Identificador de envio já utilizado")
                        return self.send_json(200,{"id":previous["id"]})
                    src=c.execute("""SELECT m.id,m.body,a.kind,a.content,
                        EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted,
                        EXISTS(SELECT 1 FROM e2ee_messages em2 WHERE em2.mid=m.id) AS is_e2ee
                        FROM messages m LEFT JOIN attachments a ON a.mid=m.id
                        WHERE m.id=? AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))""",(source_id,uid,uid)).fetchone()
                    require(src is not None,404,"Mensagem indisponível")
                    require(not src["deleted"],409,"Mensagem apagada")
                    recipients=[r[0] for r in c.execute("SELECT id FROM accounts WHERE id!=? AND (?=0 OR id=?) AND id NOT IN (SELECT uid FROM disabled_accounts)",(uid,target,target))]
                    require(bool(recipients),404,"Nenhum destinatário")
                    src_body=dec_text(src["body"],"messages","body",source_id)
                    src_is_e2ee=bool(src["is_e2ee"]) or src_body.startswith(E2EE_PREFIX)
                    if src_is_e2ee and e2ee_raw is None:
                        raise Problem(400,"Mensagem criptografada exige novo envelope E2EE para encaminhamento")
                    if e2ee_raw is not None:
                        fwd_body=data.get("body")
                        require(isinstance(fwd_body,str) and len(fwd_body)<=E2EE_BODY_MAX_CHARS and E2EE_BODY_RE.fullmatch(fwd_body) is not None,400,"Corpo E2EE inválido")
                        e2ee_ver,e2ee_epk,e2ee_envs=parse_e2ee_payload(c,e2ee_raw,{uid,*recipients})
                        fwd_content=None
                        if src["kind"] is not None:
                            require(isinstance(data.get("media"),str),400,"Mídia E2EE obrigatória para encaminhamento")
                            try: fwd_content=base64.b64decode(data["media"],validate=True)
                            except (ValueError,binascii.Error): raise Problem(400,"Mídia inválida")
                            require(E2EE_MEDIA_MIN_BYTES<=len(fwd_content)<=E2EE_MEDIA_MAX_BYTES and fwd_content.startswith(E2EE_MEDIA_MAGIC),400,"Formato de mídia E2EE inválido")
                        new_mid=c.execute("INSERT INTO messages(sender,target,body,important,reply,created,client_id) VALUES(?,?,?,0,NULL,?,?)",(uid,target,"",now(),client)).lastrowid
                        c.execute("UPDATE messages SET body=? WHERE id=?",(enc_text(fwd_body,"messages","body",new_mid),new_mid))
                        save_e2ee_message(c,new_mid,e2ee_ver,e2ee_epk,e2ee_envs)
                        if src["kind"] is not None:
                            enc_content=enc_blob(fwd_content,"attachments","content",new_mid)
                            used=c.execute("SELECT COALESCE(SUM(length(content)),0) FROM attachments").fetchone()[0]
                            require(used+len(enc_content)<=128*1048576,413,"Armazenamento de mídias cheio")
                            c.execute("INSERT INTO attachments VALUES(?,?,?)",(new_mid,src["kind"],enc_content))
                    else:
                        src_content=dec_blob(src["content"],"attachments","content",source_id) if src["kind"] is not None else None
                        new_mid=c.execute("INSERT INTO messages(sender,target,body,important,reply,created,client_id) VALUES(?,?,?,0,NULL,?,?)",(uid,target,"",now(),client)).lastrowid
                        c.execute("UPDATE messages SET body=? WHERE id=?",(enc_text(src_body,"messages","body",new_mid),new_mid))
                        if src["kind"] is not None:
                            enc_content=enc_blob(src_content,"attachments","content",new_mid)
                            used=c.execute("SELECT COALESCE(SUM(length(content)),0) FROM attachments").fetchone()[0]
                            require(used+len(enc_content)<=128*1048576,413,"Armazenamento de mídias cheio")
                            c.execute("INSERT INTO attachments VALUES(?,?,?)",(new_mid,src["kind"],enc_content))
                    c.executemany("INSERT INTO receipts(mid,uid) VALUES(?,?)",[(new_mid,r) for r in recipients])
                    c.execute("INSERT INTO forwarded_messages(mid,source_mid) VALUES(?,?)",(new_mid,source_id))
                    result={"id":new_mid}
                    notify_new_mid=new_mid
                elif path=="/v1/pin" and method=="POST":
                    require(allow("pin:"+str(uid),40,60),429,"Muitas solicitações")
                    mid=integer(data.get("id"),1)
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    msg=c.execute("""SELECT m.id,m.sender,m.target,EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted
                        FROM messages m WHERE m.id=? AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))""",(mid,uid,uid)).fetchone()
                    require(msg is not None,404,"Mensagem indisponível")
                    require(not msg["deleted"],409,"Mensagem apagada")
                    if msg["target"]==0:
                        ca,cb,caller_target=0,0,0
                    else:
                        ca,cb=min(msg["sender"],msg["target"]),max(msg["sender"],msg["target"])
                        caller_target=msg["target"] if msg["sender"]==uid else msg["sender"]
                    c.execute("INSERT INTO pinned_messages(chat_a,chat_b,mid,pinned_by,pinned_at) VALUES(?,?,?,?,?) ON CONFLICT(chat_a,chat_b) DO UPDATE SET mid=excluded.mid,pinned_by=excluded.pinned_by,pinned_at=excluded.pinned_at",(ca,cb,mid,uid,now()))
                    result={"ok":True,"pinned":pinned_for_chat(c,uid,caller_target,session_digest=cur_digest)}
                elif path=="/v1/unpin" and method=="POST":
                    require(allow("pin:"+str(uid),40,60),429,"Muitas solicitações")
                    target=integer(data.get("target"))
                    require(target!=uid)
                    expected_mid=data.get("id")
                    if expected_mid is not None: expected_mid=integer(expected_mid,1)
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    if target:
                        require(c.execute("SELECT id FROM accounts WHERE id=?",(target,)).fetchone() is not None,404,"Contato não encontrado")
                    ca,cb=chat_key(uid,target)
                    pm=c.execute("""SELECT pm.mid,
                        EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=pm.mid) AS deleted,
                        EXISTS(SELECT 1 FROM messages m WHERE m.id=pm.mid AND (m.sender=? OR EXISTS(SELECT 1 FROM receipts r WHERE r.mid=m.id AND r.uid=?))) AS accessible
                        FROM pinned_messages pm WHERE pm.chat_a=? AND pm.chat_b=?""",(uid,uid,ca,cb)).fetchone()
                    if pm is None:
                        result={"ok":True,"pinned":None}
                    else:
                        require(not pm["deleted"] and pm["accessible"],404,"Nenhuma mensagem fixada")
                        if expected_mid is not None and pm["mid"]!=expected_mid:
                            result={"ok":True,"pinned":pinned_for_chat(c,uid,target,session_digest=cur_digest)}
                        else:
                            c.execute("DELETE FROM pinned_messages WHERE chat_a=? AND chat_b=?",(ca,cb))
                            result={"ok":True,"pinned":None}
                elif path=="/v1/ack" and method=="POST":
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    ids=data.get("ids")
                    require(isinstance(ids,list) and len(ids)<=100)
                    seen=data.get("seen",False)
                    require(type(seen) is bool)
                    for mid in ids:
                        integer(mid,1)
                        if seen: c.execute("UPDATE receipts SET delivered=MAX(delivered,?),seen=MAX(seen,?) WHERE uid=? AND mid=?",(now(),now(),uid,mid))
                        else: c.execute("UPDATE receipts SET delivered=MAX(delivered,?) WHERE uid=? AND mid=?",(now(),uid,mid))
                    result={"ok":True,"unread":unread_count(c,uid)}
                elif path=="/v1/send" and method=="POST":
                    require(allow("send:"+str(uid),40,60),429,"Muitas mensagens")
                    target=integer(data.get("target"))
                    body=data.get("body")
                    important=data.get("important",False)
                    client=data.get("client_id")
                    reply=data.get("reply")
                    quick=data.get("quick_reply",False)
                    e2ee_raw=data.get("e2ee")
                    require(type(quick) is bool)
                    kind=data.get("media_kind")
                    attachment=None
                    is_e2ee=e2ee_raw is not None
                    if is_e2ee:
                        require(isinstance(body,str) and len(body)<=E2EE_BODY_MAX_CHARS and E2EE_BODY_RE.fullmatch(body) is not None,400,"Corpo E2EE inválido")
                        if kind is not None:
                            require(kind in ("image","audio") and isinstance(data.get("media"),str))
                            try: attachment=base64.b64decode(data["media"],validate=True)
                            except (ValueError,binascii.Error): raise Problem(400,"Mídia inválida")
                            require(E2EE_MEDIA_MIN_BYTES<=len(attachment)<=E2EE_MEDIA_MAX_BYTES,413 if len(attachment)>E2EE_MEDIA_MAX_BYTES else 400,"Mídia E2EE inválida")
                            require(attachment.startswith(E2EE_MEDIA_MAGIC),400,"Formato de mídia E2EE inválido")
                        body_to_store=body
                    else:
                        require(not (isinstance(body,str) and body.startswith(E2EE_PREFIX)),400,"Corpo E2EE requer envelope válido")
                        if kind is not None:
                            require(kind in ("image","audio") and isinstance(data.get("media"),str))
                            try: attachment=base64.b64decode(data["media"],validate=True)
                            except (ValueError,binascii.Error): raise Problem(400,"Mídia inválida")
                            require(0<len(attachment)<=1048576,413,"Mídia excede 1 MB")
                            require((kind=="image" and validate_jpeg(attachment)) or (kind=="audio" and len(attachment)>12 and attachment[4:8]==b"ftyp"),400,"Formato de mídia inválido")
                            if kind=="image":
                                if "caption" in data:
                                    caption=data["caption"]
                                    require(isinstance(caption,str) and len(caption.strip())<=4000,400,"Legenda inválida")
                                    body=caption.strip() or "📷 Imagem"
                                else:
                                    if body is None or (isinstance(body,str) and body.strip() in ("","mídia","📷 Imagem")):
                                        body="📷 Imagem"
                                    else:
                                        require(isinstance(body,str) and len(body.strip())<=4000,400,"Legenda inválida")
                                        body=body.strip()
                            else:
                                if "caption" in data and data["caption"] is not None:
                                    require(isinstance(data["caption"],str) and not data["caption"].strip(),400,"Áudio não aceita legenda")
                                body="🎤 Mensagem de voz"
                        require(isinstance(body,str) and 1<=len(body.strip())<=4000)
                        require(not body.strip().startswith(E2EE_PREFIX),400,"Corpo E2EE requer envelope válido")
                        body_to_store=body.strip()
                    require(target!=uid and type(important) is bool and isinstance(client,str) and 8<=len(client)<=64 and not any(ord(ch)<33 or ord(ch)==127 for ch in client))
                    if reply is not None: integer(reply,1)
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    previous=c.execute("""SELECT m.id,m.target,m.body,m.important,m.reply,a.kind,a.content,
                        EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted,
                        EXISTS(SELECT 1 FROM forwarded_messages fm WHERE fm.mid=m.id) AS is_forwarded
                        FROM messages m LEFT JOIN attachments a ON a.mid=m.id WHERE m.sender=? AND m.client_id=?""",(uid,client)).fetchone()
                    if previous is not None:
                        require(not previous["is_forwarded"],409,"Identificador de envio já utilizado")
                        if previous["deleted"]:
                            require((previous["target"],previous["reply"])==(target,reply),409,"Identificador de envio já utilizado")
                            return self.send_json(200,{"id":previous["id"]})
                        prev_body=dec_text(previous["body"],"messages","body",previous["id"])
                        prev_content=dec_blob(previous["content"],"attachments","content",previous["id"]) if previous["content"] is not None else None
                        require((previous["target"],prev_body,previous["important"],previous["reply"],previous["kind"],prev_content)==
                                (target,body_to_store,int(important),reply,kind,attachment),409,"Identificador de envio já utilizado")
                        return self.send_json(200,{"id":previous["id"]})
                    recipients=[r[0] for r in c.execute("SELECT id FROM accounts WHERE id!=? AND (?=0 OR id=?) AND id NOT IN (SELECT uid FROM disabled_accounts)",(uid,target,target))]
                    require(bool(recipients),404,"Nenhum destinatário")
                    e2ee_parsed=parse_e2ee_payload(c,e2ee_raw,{uid,*recipients}) if is_e2ee else None
                    parent=None
                    same_chat=False
                    if reply is not None:
                        parent=c.execute("""SELECT m.sender,m.target,m.important,r.uid AS receipt_uid,r.replied,
                            EXISTS(SELECT 1 FROM deleted_messages dm WHERE dm.mid=m.id) AS deleted
                            FROM messages m LEFT JOIN receipts r ON r.mid=m.id AND r.uid=? WHERE m.id=?""",(uid,reply)).fetchone()
                        same_chat=(parent is not None and (
                            (target==0 and parent["target"]==0) or
                            (target!=0 and ((parent["sender"]==uid and parent["target"]==target) or (parent["sender"]==target and parent["target"]==uid)))
                        ))
                        private_from_group=(
                            parent is not None
                            and target!=0
                            and parent["target"]==0
                            and parent["sender"]==target
                            and parent["receipt_uid"] is not None
                        )
                        require(parent is not None and (parent["sender"]==uid or parent["receipt_uid"] is not None) and (same_chat or private_from_group),403,"Resposta inválida")
                        require(not parent["deleted"],409,"A mensagem citada foi apagada")
                    if quick:
                        require(same_chat and reply is not None and parent["sender"]!=uid and parent["receipt_uid"] is not None and parent["important"]==1 and not important and kind is None and (is_e2ee or body_to_store in ("Estou bem 👍","OK 👍","Já vou","Estou ocupado")),400,"Resposta rápida inválida")
                    if quick: require(parent["replied"]==0,409,"Este pedido já foi respondido")
                    mid=c.execute("INSERT INTO messages(sender,target,body,important,reply,created,client_id) VALUES(?,?,?,?,?,?,?)",(uid,target,"",int(important),reply,now(),client)).lastrowid
                    c.execute("UPDATE messages SET body=? WHERE id=?",(enc_text(body_to_store,"messages","body",mid),mid))
                    if e2ee_parsed is not None:
                        save_e2ee_message(c,mid,*e2ee_parsed)
                    if attachment is not None:
                        enc_content=enc_blob(attachment,"attachments","content",mid)
                        used=c.execute("SELECT COALESCE(SUM(length(content)),0) FROM attachments").fetchone()[0]
                        require(used+len(enc_content)<=128*1048576,413,"Armazenamento de mídias cheio")
                        c.execute("INSERT INTO attachments VALUES(?,?,?)",(mid,kind,enc_content))
                    c.executemany("INSERT INTO receipts(mid,uid) VALUES(?,?)",[(mid,r) for r in recipients])
                    if reply is not None and parent["sender"]!=uid: c.execute("UPDATE receipts SET replied=CASE WHEN replied=0 THEN ? ELSE replied END,seen=MAX(seen,?),delivered=MAX(delivered,?) WHERE uid=? AND mid=?",(now(),now(),now(),uid,reply))
                    result={"id":mid}
                    clear_typing_target=target
                elif path=="/v1/logout" and method=="POST":
                    c.execute("BEGIN IMMEDIATE")
                    self.auth(c)
                    c.execute("DELETE FROM sessions WHERE digest=?",(digest(self.auth_token()),))
                    if self.headers.get("X-FamilyChat-Web")=="1":
                        self.web_cookie="__Secure-familychat=; Path=/v1; Secure; HttpOnly; SameSite=Strict; Max-Age=0"
                    result={"ok":True}
                    clear_typing_uid=uid
                else: raise Problem(404,"Rota não encontrada")
            if clear_typing_target is not None:
                clear_typing_chat(uid,clear_typing_target)
            if clear_typing_uid is not None:
                clear_typing_user(clear_typing_uid)
            if path=="/v1/send" or notify_new_mid is not None:
                with WAKE: WAKE.notify_all()
                try: PUSH_QUEUE.put_nowait(notify_new_mid if notify_new_mid is not None else result["id"])
                except queue.Full: pass
            self.send_json(200,result)
        except Problem as e: self.send_json(e.status,{"error":e.message})
        except (BrokenPipeError,ConnectionResetError,TimeoutError): pass
        except Exception as exc:
            # Fail closed and never leak database details.
            LOGGER.error("Erro interno em %s: %s", method, redact_sensitive(type(exc).__name__))
            self.send_json(500,{"error":"Serviço indisponível"})
class Server(ThreadingHTTPServer):
    daemon_threads=True
    slots=threading.BoundedSemaphore(32)
    def process_request(self,request,address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try: super().process_request(request,address)
        except BaseException:
            self.slots.release()
            raise
    def process_request_thread(self,request,address):
        try: super().process_request_thread(request,address)
        finally: self.slots.release()
def backup_loop(directory):
    from backup import verified_backup
    while True:
        try:
            verified_backup(DB,directory)
            print("FamilyChat: backup verificado por restauração",flush=True)
            time.sleep(86400)
        except Exception:
            print("FamilyChat: falha na rotina de backup; tentar novamente em uma hora",flush=True)
            time.sleep(3600)

def migrate_encryption(batch_size=None):
    if VAULT is None:
        raise vault_mod.VaultKeyMissingError("Cofre inativo; configure a chave mestra antes de migrar.")
    from backup import check_database
    from contextlib import closing
    with closing(sqlite3.connect(DB, timeout=10)) as chk:
        chk.execute("PRAGMA foreign_keys=ON")
        check_database(chk)
    if batch_size is not None:
        clamped = max(10, min(2000, int(batch_size)))
        sizes = {
            "push_keys": 1,
            "push_subscriptions": clamped,
            "messages": clamped,
            "attachments": clamped,
            "avatars": clamped,
        }
    else:
        sizes = {
            "push_keys": 1,
            "push_subscriptions": 200,
            "messages": 200,
            "attachments": 10,
            "avatars": 25,
        }
    counts = {
        name: {"migrated": 0, "already_encrypted": 0}
        for name in ("push_keys", "push_subscriptions", "messages", "attachments", "avatars")
    }

    # 1. push_keys
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        rows = c.execute("SELECT id,pem FROM push_keys ORDER BY id ASC").fetchall()
        for r in rows:
            rid = str(r["id"])
            if vault_mod.is_encrypted_text(r["pem"]):
                VAULT.decrypt_text(r["pem"], "push_keys", "pem", rid)
                counts["push_keys"]["already_encrypted"] += 1
            else:
                enc = VAULT.encrypt_text(r["pem"], "push_keys", "pem", rid)
                c.execute("UPDATE push_keys SET pem=? WHERE id=?", (enc, r["id"]))
                counts["push_keys"]["migrated"] += 1

    # 2. push_subscriptions
    last_rowid = 0
    while True:
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            rows = c.execute(
                "SELECT rowid,endpoint,p256dh,auth FROM push_subscriptions WHERE rowid>? ORDER BY rowid ASC LIMIT ?",
                (last_rowid, sizes["push_subscriptions"]),
            ).fetchall()
            if not rows:
                break
            for r in rows:
                last_rowid = r["rowid"]
                rid = digest(r["endpoint"])
                p256dh_enc = vault_mod.is_encrypted_text(r["p256dh"])
                auth_enc = vault_mod.is_encrypted_text(r["auth"])
                if p256dh_enc:
                    VAULT.decrypt_text(r["p256dh"], "push_subscriptions", "p256dh", rid)
                    new_p256dh = r["p256dh"]
                else:
                    new_p256dh = VAULT.encrypt_text(r["p256dh"], "push_subscriptions", "p256dh", rid)
                if auth_enc:
                    VAULT.decrypt_text(r["auth"], "push_subscriptions", "auth", rid)
                    new_auth = r["auth"]
                else:
                    new_auth = VAULT.encrypt_text(r["auth"], "push_subscriptions", "auth", rid)
                if p256dh_enc and auth_enc:
                    counts["push_subscriptions"]["already_encrypted"] += 1
                else:
                    c.execute(
                        "UPDATE push_subscriptions SET p256dh=?,auth=? WHERE endpoint=?",
                        (new_p256dh, new_auth, r["endpoint"]),
                    )
                    counts["push_subscriptions"]["migrated"] += 1
            if len(rows) < sizes["push_subscriptions"]:
                break

    # 3. messages
    last_id = 0
    while True:
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            rows = c.execute(
                "SELECT id,body FROM messages WHERE id>? ORDER BY id ASC LIMIT ?",
                (last_id, sizes["messages"]),
            ).fetchall()
            if not rows:
                break
            for r in rows:
                last_id = r["id"]
                rid = str(r["id"])
                if vault_mod.is_encrypted_text(r["body"]):
                    VAULT.decrypt_text(r["body"], "messages", "body", rid)
                    counts["messages"]["already_encrypted"] += 1
                else:
                    enc = VAULT.encrypt_text(r["body"], "messages", "body", rid)
                    c.execute("UPDATE messages SET body=? WHERE id=?", (enc, r["id"]))
                    counts["messages"]["migrated"] += 1
            if len(rows) < sizes["messages"]:
                break

    # 4. attachments
    last_mid = 0
    while True:
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            rows = c.execute(
                "SELECT mid,content FROM attachments WHERE mid>? ORDER BY mid ASC LIMIT ?",
                (last_mid, sizes["attachments"]),
            ).fetchall()
            if not rows:
                break
            for r in rows:
                last_mid = r["mid"]
                rid = str(r["mid"])
                if vault_mod.is_encrypted_blob(r["content"]):
                    VAULT.decrypt_blob(r["content"], "attachments", "content", rid)
                    counts["attachments"]["already_encrypted"] += 1
                else:
                    enc = VAULT.encrypt_blob(r["content"], "attachments", "content", rid)
                    c.execute("UPDATE attachments SET content=? WHERE mid=?", (enc, r["mid"]))
                    counts["attachments"]["migrated"] += 1
            if len(rows) < sizes["attachments"]:
                break

    # 5. avatars
    last_uid = 0
    while True:
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            rows = c.execute(
                "SELECT uid,content FROM avatars WHERE uid>? ORDER BY uid ASC LIMIT ?",
                (last_uid, sizes["avatars"]),
            ).fetchall()
            if not rows:
                break
            for r in rows:
                last_uid = r["uid"]
                rid = str(r["uid"])
                if vault_mod.is_encrypted_blob(r["content"]):
                    VAULT.decrypt_blob(r["content"], "avatars", "content", rid)
                    counts["avatars"]["already_encrypted"] += 1
                else:
                    enc = VAULT.encrypt_blob(r["content"], "avatars", "content", rid)
                    c.execute("UPDATE avatars SET content=? WHERE uid=?", (enc, r["uid"]))
                    counts["avatars"]["migrated"] += 1
            if len(rows) < sizes["avatars"]:
                break

    ts = now()
    with db() as c:
        c.execute("BEGIN IMMEDIATE")
        c.execute("UPDATE vault_meta SET migrated_at=? WHERE id=1", (ts,))
    with closing(sqlite3.connect(DB, timeout=10)) as chk:
        chk.execute("PRAGMA foreign_keys=ON")
        check_database(chk)
    return {
        "vault_active": True,
        "key_id_prefix": VAULT.key_id_prefix,
        "migrated_at": ts,
        "tables": counts,
    }


def encryption_status():
    counts = {
        name: {"encrypted": 0, "plaintext": 0}
        for name in ("push_keys", "push_subscriptions", "messages", "attachments", "avatars")
    }
    meta = None
    with db() as c:
        if c.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='vault_meta'").fetchone():
            meta = c.execute("SELECT key_id,migrated_at FROM vault_meta WHERE id=1").fetchone()
        for r in c.execute("SELECT pem FROM push_keys"):
            k = "encrypted" if vault_mod.is_encrypted_text(r["pem"]) else "plaintext"
            counts["push_keys"][k] += 1
        for r in c.execute("SELECT p256dh,auth FROM push_subscriptions"):
            k = "encrypted" if (vault_mod.is_encrypted_text(r["p256dh"]) and vault_mod.is_encrypted_text(r["auth"])) else "plaintext"
            counts["push_subscriptions"][k] += 1
        for r in c.execute("SELECT body FROM messages"):
            k = "encrypted" if vault_mod.is_encrypted_text(r["body"]) else "plaintext"
            counts["messages"][k] += 1
        for r in c.execute("SELECT content FROM attachments"):
            k = "encrypted" if vault_mod.is_encrypted_blob(r["content"]) else "plaintext"
            counts["attachments"][k] += 1
        for r in c.execute("SELECT content FROM avatars"):
            k = "encrypted" if vault_mod.is_encrypted_blob(r["content"]) else "plaintext"
            counts["avatars"][k] += 1
    return {
        "vault_active": VAULT is not None,
        "key_id_prefix": VAULT.key_id_prefix if VAULT is not None else (meta["key_id"][:8] if meta else None),
        "migrated_at": meta["migrated_at"] if meta else None,
        "tables": counts,
    }


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("action",choices=["serve","invite","invite-admin","promote-admin","revoke","init","recovery","backup","migrate-encryption","encryption-status"])
    parser.add_argument("email",nargs="?")
    parser.add_argument("--backup-dir",type=Path,default=DB.parent/"backups")
    parser.add_argument("--batch-size",type=int,default=None)
    parser.add_argument("--port",type=int,default=7861)
    parser.add_argument("--host",default="127.0.0.1",choices=["127.0.0.1","0.0.0.0"])
    args=parser.parse_args()
    if args.action=="backup":
        from backup import verified_backup
        print(verified_backup(DB,args.backup_dir))
        return
    if args.action=="encryption-status":
        try:
            init()
        except vault_mod.VaultKeyMissingError:
            close_vault()
        print(json.dumps(encryption_status(),ensure_ascii=False))
        return
    init()
    if args.action=="serve":
        threading.Thread(target=backup_loop,args=(args.backup_dir,),daemon=True).start()
        threading.Thread(target=push_worker,daemon=True).start()
        Server((args.host,args.port),Handler).serve_forever()
    elif args.action=="migrate-encryption":
        print(json.dumps(migrate_encryption(batch_size=args.batch_size),ensure_ascii=False))
    elif args.action in ("invite","invite-admin"):
        mail=email(args.email)
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            if args.action=="invite-admin" and (c.execute("SELECT 1 FROM administrators").fetchone() or c.execute("SELECT 1 FROM admin_bootstrap WHERE email!=?",(mail,)).fetchone()):
                parser.error("Administrador já configurado")
            try: result=make_invite(c,mail,admin=args.action=="invite-admin")
            except Problem as e: parser.error(e.message)
        print(result["code"])
    elif args.action=="promote-admin":
        mail=email(args.email)
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            row=c.execute("SELECT id FROM accounts WHERE email=? AND id NOT IN (SELECT uid FROM disabled_accounts)",(mail,)).fetchone()
            if not row or c.execute("SELECT 1 FROM administrators").fetchone() or c.execute("SELECT 1 FROM admin_bootstrap").fetchone(): parser.error("Conta inexistente ou administrador já configurado")
            c.execute("INSERT INTO administrators VALUES(?)",(row["id"],))
    elif args.action=="recovery":
        mail=email(args.email)
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            row=c.execute("SELECT id FROM accounts WHERE email=? AND id NOT IN (SELECT uid FROM disabled_accounts)",(mail,)).fetchone()
            if not row: parser.error("Conta inexistente ou bloqueada")
            code=recovery_code(c,row["id"])
        print(code)
    elif args.action=="revoke":
        mail=email(args.email)
        with db() as c:
            c.execute("DELETE FROM sessions WHERE uid IN (SELECT id FROM accounts WHERE email=?)",(mail,))
            c.execute("DELETE FROM invites WHERE email=?",(mail,))
            c.execute("DELETE FROM recovery_codes WHERE uid IN (SELECT id FROM accounts WHERE email=?)",(mail,))
if __name__=="__main__": main()
