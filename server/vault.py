"""Isolated secret vault and authenticated encryption at rest for FamilyChat."""
import base64
import binascii
import os
import re
import stat
import threading
from pathlib import Path

DEFAULT_MASTER_KEY_FILE = "/run/secrets/familychat_master_key"
TEXT_PREFIX = "fc1:"
BLOB_MAGIC = b"FC1\x00"
SALT = b"familychat-vault-v1"
CANARY_PLAINTEXT = "familychat-vault-canary-v1"
HEX_KEY_RE = re.compile(r"^[0-9a-fA-F]{64}\Z")
TEXT_ENVELOPE_RE = re.compile(r"^fc1:[A-Za-z0-9_-]{38,}\Z")

DOMAINS = (
    "vault.canary",
    "messages.body",
    "attachments.content",
    "avatars.content",
    "push_keys.pem",
    "push_subscriptions.p256dh",
    "push_subscriptions.auth",
)

TABLE_COLUMN_DOMAINS = {
    ("vault_meta", "canary"): "vault.canary",
    ("messages", "body"): "messages.body",
    ("attachments", "content"): "attachments.content",
    ("avatars", "content"): "avatars.content",
    ("push_keys", "pem"): "push_keys.pem",
    ("push_subscriptions", "p256dh"): "push_subscriptions.p256dh",
    ("push_subscriptions", "auth"): "push_subscriptions.auth",
}


class VaultError(Exception):
    """Base error for FamilyChat vault operations."""


class VaultConfigError(VaultError):
    """Invalid vault configuration, file format, or unsafe permissions."""


class VaultKeyMissingError(VaultError):
    """Master key file is missing when required."""


class VaultKeyMismatchError(VaultError):
    """Master key does not match the database vault metadata/canary."""


class VaultDecryptError(VaultError):
    """Authenticated decryption failed (tampered data, wrong AAD, or wrong key)."""


class VaultUnavailableError(VaultError):
    """Vault is closed or required cryptographic backend is unavailable."""


def assert_no_env_secret():
    if "FAMILYCHAT_MASTER_KEY" in os.environ:
        raise VaultConfigError(
            "Segredo em FAMILYCHAT_MASTER_KEY não é permitido; use arquivo de chave isolado."
        )


def resolve_master_key_path(path=None):
    assert_no_env_secret()
    if path is not None:
        return Path(path)
    configured = os.environ.get("FAMILYCHAT_MASTER_KEY_FILE")
    if configured is not None and configured.strip():
        return Path(configured.strip())
    return Path(DEFAULT_MASTER_KEY_FILE)


def _zero_bytearray(buf):
    if isinstance(buf, bytearray):
        for i in range(len(buf)):
            buf[i] = 0


def _validate_master_key_bytes(raw):
    if not isinstance(raw, (bytes, bytearray)) or len(raw) != 32:
        raise VaultConfigError("Chave mestra deve ter exatamente 32 bytes.")
    if all(b == 0 for b in raw) or len(set(raw)) < 8:
        raise VaultConfigError("Chave mestra degenerada ou com entropia insuficiente.")


def load_master_key_file(path, *, strict_perms=True):
    assert_no_env_secret()
    target = Path(path)
    try:
        st = os.stat(target)
    except FileNotFoundError as exc:
        raise VaultKeyMissingError("Arquivo de chave mestra ausente.") from exc
    except OSError as exc:
        raise VaultConfigError("Não foi possível acessar o arquivo de chave mestra.") from exc

    if not stat.S_ISREG(st.st_mode):
        raise VaultConfigError("Caminho da chave mestra deve ser um arquivo regular.")
    if st.st_size <= 0 or st.st_size > 256:
        raise VaultConfigError("Tamanho inválido para o arquivo de chave mestra.")
    if strict_perms and (st.st_mode & 0o077) != 0:
        raise VaultConfigError("Permissões inseguras no arquivo de chave mestra (exigido 0400 ou 0600).")

    try:
        raw_text = target.read_bytes().decode("ascii").strip()
    except (OSError, UnicodeDecodeError) as exc:
        raise VaultConfigError("Conteúdo inválido no arquivo de chave mestra.") from exc

    if not HEX_KEY_RE.fullmatch(raw_text):
        raise VaultConfigError("Chave mestra deve conter exatamente 64 caracteres hexadecimais.")

    raw_bytes = bytearray(bytes.fromhex(raw_text))
    try:
        _validate_master_key_bytes(raw_bytes)
    except Exception:
        _zero_bytearray(raw_bytes)
        raise
    return raw_bytes


def is_encrypted_text(value):
    if not isinstance(value, str) or not TEXT_ENVELOPE_RE.fullmatch(value):
        return False
    encoded = value[len(TEXT_PREFIX):]
    pad = "=" * (-len(encoded) % 4)
    try:
        raw = base64.urlsafe_b64decode(encoded + pad)
    except (ValueError, binascii.Error):
        return False
    return len(raw) >= 28


def is_encrypted_blob(value):
    if not isinstance(value, (bytes, bytearray, memoryview)):
        return False
    if len(value) < 32:
        return False
    return bytes(value[:4]) == BLOB_MAGIC


def build_aad(table, column, record_id):
    return f"fc1|{table}|{column}|{record_id}".encode("utf-8")


def _domain_for(table, column, domain=None):
    resolved = domain if domain is not None else TABLE_COLUMN_DOMAINS.get((table, column))
    if resolved not in DOMAINS:
        raise VaultConfigError("Domínio criptográfico desconhecido.")
    return resolved


class Vault:
    """In-memory HKDF + AES-256-GCM vault with domain separation and AAD binding."""

    def __init__(self, master_key_bytes):
        try:
            from cryptography.hazmat.primitives import hashes
            from cryptography.hazmat.primitives.ciphers.aead import AESGCM
            from cryptography.hazmat.primitives.kdf.hkdf import HKDF
            from cryptography.exceptions import InvalidTag
        except ImportError as exc:
            raise VaultUnavailableError("Biblioteca cryptography indisponível.") from exc

        self._AESGCM = AESGCM
        self._InvalidTag = InvalidTag
        self._lock = threading.RLock()
        self._closed = False

        kek = bytearray(master_key_bytes)
        try:
            _validate_master_key_bytes(kek)
        except Exception:
            _zero_bytearray(kek)
            raise

        self._kek = kek
        key_id_raw = HKDF(
            algorithm=hashes.SHA256(),
            length=8,
            salt=SALT,
            info=b"fc1:key-id",
        ).derive(bytes(self._kek))
        self.key_id = key_id_raw.hex()
        self.key_id_prefix = self.key_id[:8]

        self._subkeys = {}
        for domain in DOMAINS:
            derived = HKDF(
                algorithm=hashes.SHA256(),
                length=32,
                salt=SALT,
                info=f"fc1:key:{domain}".encode("ascii"),
            ).derive(bytes(self._kek))
            self._subkeys[domain] = bytearray(derived)

    @classmethod
    def from_file(cls, path, *, strict_perms=True):
        raw = load_master_key_file(path, strict_perms=strict_perms)
        try:
            return cls(raw)
        finally:
            _zero_bytearray(raw)

    @classmethod
    def from_env(cls, *, strict_perms=True):
        target = resolve_master_key_path()
        return cls.from_file(target, strict_perms=strict_perms)

    def _get_cipher(self, domain):
        if self._closed:
            raise VaultUnavailableError("Cofre fechado.")
        subkey = self._subkeys.get(domain)
        if subkey is None:
            raise VaultConfigError("Domínio criptográfico desconhecido.")
        return self._AESGCM(bytes(subkey))

    def encrypt_text(self, plaintext, table, column, record_id, *, domain=None):
        if not isinstance(plaintext, str):
            raise VaultError("Valor textual inválido para cifragem.")
        dom = _domain_for(table, column, domain)
        aad = build_aad(table, column, record_id)
        nonce = os.urandom(12)
        with self._lock:
            cipher = self._get_cipher(dom)
            ct = cipher.encrypt(nonce, plaintext.encode("utf-8"), aad)
        encoded = base64.urlsafe_b64encode(nonce + ct).decode("ascii").rstrip("=")
        return TEXT_PREFIX + encoded

    def decrypt_text(self, value, table, column, record_id, *, domain=None):
        if not isinstance(value, str):
            raise VaultDecryptError("Falha ao decifrar dado textual.")
        if not is_encrypted_text(value):
            raise VaultDecryptError("Envelope textual inválido.")
        dom = _domain_for(table, column, domain)
        aad = build_aad(table, column, record_id)
        encoded = value[len(TEXT_PREFIX):]
        pad = "=" * (-len(encoded) % 4)
        try:
            raw = base64.urlsafe_b64decode(encoded + pad)
        except (ValueError, binascii.Error) as exc:
            raise VaultDecryptError("Falha ao decifrar dado textual.") from exc
        nonce, ct = raw[:12], raw[12:]
        try:
            with self._lock:
                cipher = self._get_cipher(dom)
                plain = cipher.decrypt(nonce, ct, aad)
            return plain.decode("utf-8")
        except (self._InvalidTag, UnicodeDecodeError, ValueError) as exc:
            raise VaultDecryptError("Falha na autenticação ao decifrar dado textual.") from exc

    def encrypt_blob(self, data, table, column, record_id, *, domain=None):
        if not isinstance(data, (bytes, bytearray, memoryview)):
            raise VaultError("Valor binário inválido para cifragem.")
        dom = _domain_for(table, column, domain)
        aad = build_aad(table, column, record_id)
        nonce = os.urandom(12)
        with self._lock:
            cipher = self._get_cipher(dom)
            ct = cipher.encrypt(nonce, bytes(data), aad)
        return BLOB_MAGIC + nonce + ct

    def decrypt_blob(self, data, table, column, record_id, *, domain=None):
        if not is_encrypted_blob(data):
            raise VaultDecryptError("Envelope binário inválido.")
        dom = _domain_for(table, column, domain)
        aad = build_aad(table, column, record_id)
        raw = bytes(data)
        nonce, ct = raw[4:16], raw[16:]
        try:
            with self._lock:
                cipher = self._get_cipher(dom)
                return cipher.decrypt(nonce, ct, aad)
        except (self._InvalidTag, ValueError) as exc:
            raise VaultDecryptError("Falha na autenticação ao decifrar dado binário.") from exc

    def close(self):
        with self._lock:
            if self._closed:
                return
            _zero_bytearray(self._kek)
            for buf in self._subkeys.values():
                _zero_bytearray(buf)
            self._subkeys.clear()
            self._closed = True

    def __repr__(self):
        state = "closed" if self._closed else "active"
        return f"<Vault {state} key_id={self.key_id_prefix}...>"

    __str__ = __repr__
