"""Consistent SQLite snapshots and an isolated restore check."""
import os
import sqlite3
import tempfile
import time
from contextlib import closing
from pathlib import Path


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


def verified_backup(source, directory, retention=14):
    """Never replace the live database; publish only a successfully restored copy."""
    source, directory = Path(source), Path(directory)
    if not source.is_file():
        raise FileNotFoundError("Banco de origem inexistente")
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(directory, 0o700)
    with tempfile.TemporaryDirectory(prefix=".verify-", dir=directory) as work:
        snapshot, restored = Path(work)/"snapshot.sqlite3", Path(work)/"restored.sqlite3"
        with closing(sqlite3.connect(source.resolve().as_uri()+"?mode=ro", uri=True)) as live, closing(sqlite3.connect(snapshot)) as dest:
            live.backup(dest)
            expected = check_database(dest)
            dest.execute("PRAGMA journal_mode=DELETE")
        with closing(sqlite3.connect(snapshot.resolve().as_uri()+"?mode=ro", uri=True)) as src, closing(sqlite3.connect(restored)) as dst:
            src.backup(dst)
            if check_database(dst) != expected:
                raise RuntimeError("Restauração divergente")
        os.chmod(snapshot, 0o600)
        final=directory/("familychat-"+time.strftime("%Y%m%dT%H%M%SZ",time.gmtime())+"-"+str(time.time_ns())+".sqlite3")
        os.replace(snapshot, final)
    for old in sorted(directory.glob("familychat-*.sqlite3"), reverse=True)[retention:]:
        old.unlink()
    return final
