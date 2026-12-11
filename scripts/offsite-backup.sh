#!/bin/bash
# Pull a consistent snapshot from the authorized FamilyChat VPS, encrypt it
# immediately, and test a restore in memory before publishing the local copy.
set -euo pipefail
umask 077

if [[ $# != 5 ]]; then
    echo "Usage: offsite-backup.sh SSH_HOST SSH_KEY BACKUP_DIR AGE_IDENTITY AGE_BIN_DIR" >&2
    exit 2
fi
host=$1
ssh_key=$2
destination=$3
identity=$4
age_bin=$5
mkdir -p "$destination"
chmod 700 "$destination"
[[ -f "$identity" && -f "$ssh_key" ]]
recipient=$("$age_bin/age-keygen" -y "$identity")
temporary=$(mktemp "$destination/.pending.XXXXXX")
trap 'rm -f "$temporary"' EXIT

# The source helper creates a verified SQLite snapshot before streaming it.
# No unencrypted SQLite file is written to the backup destination.
/usr/bin/ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=20 \
    -o ServerAliveInterval=15 -o ServerAliveCountMax=3 -i "$ssh_key" "$host" \
    'docker exec familychat python -c '"'"'from backup import verified_backup; import sys; p=verified_backup("/data/chat.sqlite3","/data/offsite-staging",retention=2,encrypt=False); sys.stdout.buffer.write(p.read_bytes()); p.unlink(missing_ok=True)'"'"'' \
    | "$age_bin/age" -r "$recipient" > "$temporary"

# Verify decryption, SQLite integrity and an actual in-memory restore.
"$age_bin/age" -d -i "$identity" "$temporary" | python3 -c '
import sqlite3, sys
data = sys.stdin.buffer.read()
if not data.startswith(b"SQLite format 3\x00"):
    raise SystemExit("Invalid SQLite backup")
with sqlite3.connect(":memory:") as db, sqlite3.connect(":memory:") as restored:
    db.deserialize(data)
    if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
        raise SystemExit("Backup integrity failure")
    if db.execute("PRAGMA foreign_key_check").fetchone():
        raise SystemExit("Backup foreign key failure")
    db.backup(restored)
    if restored.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
        raise SystemExit("Restore integrity failure")
    if restored.execute("PRAGMA foreign_key_check").fetchone():
        raise SystemExit("Restore foreign key failure")
    for table in ("accounts", "messages", "receipts", "attachments", "sessions"):
        sql = "SELECT COUNT(*) FROM " + table
        if db.execute(sql).fetchone() != restored.execute(sql).fetchone():
            raise SystemExit("Restore count mismatch")
'

final="$destination/familychat-$(date -u +%Y%m%dT%H%M%SZ)-${temporary##*.}.sqlite3.age"
chmod 600 "$temporary"
mv "$temporary" "$final"
python3 - "$destination" <<'PY'
from pathlib import Path
import sys
files=sorted(Path(sys.argv[1]).glob("familychat-*.sqlite3.age"),reverse=True)
for path in files[30:]:
    path.unlink()
PY
echo "FamilyChat: encrypted offsite backup and isolated restore verified."
