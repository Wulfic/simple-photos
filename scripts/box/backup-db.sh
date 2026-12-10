#!/usr/bin/env bash
# Keyed SQLCipher export of the live CT132 DB into /root/sp-deploy-backups/<NAME>-<utc ts>/,
# verified (quick_check, counts = live, SHA256SUMS). Run on the box via
# scripts/box/box.ps1 -Vars NAME=s26-foo[,ROLLBACK_TAG=rollback-<sha>].
# ROLLBACK_TAG also tags the running image so a code rollback is one `docker tag`.
# Refuses an existing destination; never deletes anything.
set -eu
: "${NAME:?NAME=<backup name> is required}"
case "$NAME" in *[!A-Za-z0-9._-]*) echo "bad NAME '$NAME'" >&2; exit 2;; esac
cd /opt/simple-photos
B=/root/sp-deploy-backups/$NAME-$(date -u +%Y%m%d-%H%M%S)
test ! -e "$B"
mkdir -p "$B"
echo "B=$B HEAD=$(git rev-parse --short HEAD)"
CFG=docker-instances/simple-photos/config.toml
JWT=$(grep -E '^\s*jwt_secret' "$CFG" | sed -E 's/^[^=]*=\s*"?([^"]*)"?\s*$/\1/')
test -n "$JWT"
KEY=$(printf '%s' "simple-photos-db-encryption:$JWT" | sha256sum | cut -d' ' -f1)
DB=docker-instances/simple-photos/data/db/simple-photos.db
# One read transaction ⇒ consistent snapshot of the live DB.
sqlcipher "$DB" <<SQL >/dev/null
PRAGMA key = '$KEY';
ATTACH DATABASE '$B/simple-photos.db' AS bk KEY '$KEY';
SELECT sqlcipher_export('bk');
DETACH DATABASE bk;
SQL
qc() { printf "PRAGMA key = '%s';\n%s\n" "$KEY" "$2" | sqlcipher "$1" | tail -1; }
echo "quick_check: $(qc "$B/simple-photos.db" 'PRAGMA quick_check;')"
for f in "$DB" "$B/simple-photos.db"; do
  echo "$f migr=$(qc "$f" 'SELECT MAX(version) FROM _sqlx_migrations;') photos=$(qc "$f" 'SELECT COUNT(*) FROM photos;') secure=$(qc "$f" 'SELECT COUNT(*) FROM encrypted_gallery_items;') blobs=$(qc "$f" 'SELECT COUNT(*) FROM blobs;')"
done
cp downloads/simple-photos.apk "$B/"
tar -C web -czf "$B/web-dist.tgz" dist
git rev-parse HEAD > "$B/GIT_HEAD"
(cd "$B" && sha256sum simple-photos.db simple-photos.apk web-dist.tgz GIT_HEAD > SHA256SUMS && sha256sum -c SHA256SUMS)
if [ -n "${ROLLBACK_TAG:-}" ]; then
  docker tag simple-photos-server:latest "simple-photos-server:$ROLLBACK_TAG"
  docker images "simple-photos-server:$ROLLBACK_TAG" --format '{{.Tag}} {{.ID}}'
fi
ls -la "$B"
