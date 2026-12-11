"""Consistent SQLite snapshots and an isolated restore check."""
import os
import re
import sqlite3
import subprocess
import tempfile
import time
from contextlib import closing
from pathlib import Path

AGE_RECIPIENT_RE = re.compile(r"^age1[0-9a-z]{50,80}\Z")
DEFAULT_RECIPIENT_FILE = "/data/backup-recipient.pub"


def _validate_recipient(raw):
    text = (raw or "").strip()
    if "AGE-SECRET-KEY-" in text:
        raise RuntimeError("Chave privada age recusada; informe apenas chave pública age1...")
    if not AGE_RECIPIENT_RE.match(text):
        raise RuntimeError("Destinatário age inválido; esperado formato age1...")
    return text


def load_backup_recipient(path=None):
    target = Path(path) if path is not None else Path(
        os.environ.get("FAMILYCHAT_BACKUP_AGE_RECIPIENT_FILE", DEFAULT_RECIPIENT_FILE)
    )
    if not target.exists():
        return None
    raw = target.read_text(encoding="utf-8")
    lines = [
        line.strip()
        for line in raw.splitlines()
        if line.strip() and not line.strip().startswith("#")
    ]
    if "AGE-SECRET-KEY-" in raw:
        raise RuntimeError("Chave privada age recusada; informe apenas chave pública age1...")
    if len(lines) != 1:
        raise RuntimeError("Arquivo de destinatário age deve conter exatamente uma chave pública age1...")
    return _validate_recipient(lines[0])


def check_database(conn):
    if conn.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
        raise RuntimeError("Falha na integridade SQLite")
    if conn.execute("PRAGMA foreign_key_check").fetchone() is not None:
        raise RuntimeError("Falha nas referências SQLite")
    tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    if not {"accounts", "messages", "receipts", "attachments", "sessions"} <= tables:
        raise RuntimeError("Esquema incompleto")
    return tuple(conn.execute("SELECT COUNT(*) FROM " + name).fetchone()[0]
                 for name in ("accounts", "messages", "receipts", "attachments"))


def verified_backup(source, directory, retention=14, *, recipient=None, encrypt=None):
    """Never replace the live database; publish only a successfully restored copy."""
    source, directory = Path(source), Path(directory)
    if not source.is_file():
        raise FileNotFoundError("Banco de origem inexistente")
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(directory, 0o700)

    pub = None
    if encrypt is False:
        pub = None
    elif recipient is not None:
        pub = _validate_recipient(recipient)
    elif encrypt is True:
        pub = load_backup_recipient()
        if not pub:
            raise RuntimeError("Chave pública age ausente para backup cifrado")
    else:
        if directory.name != "offsite-staging":
            pub = load_backup_recipient()

    with tempfile.TemporaryDirectory(prefix=".verify-", dir=directory) as work:
        os.chmod(work, 0o700)
        snapshot, restored = Path(work) / "snapshot.sqlite3", Path(work) / "restored.sqlite3"
        with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro", uri=True)) as live, closing(sqlite3.connect(snapshot)) as dest:
            live.backup(dest)
            expected = check_database(dest)
            dest.execute("PRAGMA journal_mode=DELETE")
        with closing(sqlite3.connect(snapshot.resolve().as_uri() + "?mode=ro", uri=True)) as src, closing(sqlite3.connect(restored)) as dst:
            src.backup(dst)
            if check_database(dst) != expected:
                raise RuntimeError("Restauração divergente")
        os.chmod(snapshot, 0o600)
        stamp = "familychat-" + time.strftime("%Y%m%dT%H%M%SZ", time.gmtime()) + "-" + str(time.time_ns())
        if pub:
            encrypted = Path(work) / "snapshot.sqlite3.age"
            subprocess.run(["age", "-r", pub, "-o", str(encrypted), str(snapshot)], check=True)
            os.chmod(encrypted, 0o600)
            snapshot.unlink(missing_ok=True)
            final = directory / (stamp + ".sqlite3.age")
            os.replace(encrypted, final)
        else:
            final = directory / (stamp + ".sqlite3")
            os.replace(snapshot, final)
    existing = sorted(
        list(directory.glob("familychat-*.sqlite3")) + list(directory.glob("familychat-*.sqlite3.age")),
        key=lambda p: p.name,
        reverse=True,
    )
    for old in existing[retention:]:
        old.unlink()
    return final
