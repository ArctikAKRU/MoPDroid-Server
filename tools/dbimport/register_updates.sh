#!/usr/bin/env bash
# Register already-applied world updates in acore_world.updates so the
# worldserver DBUpdater does not re-apply them.
# Hash contract: UpdateFetcher::ReadSQLUpdate streams the raw file bytes and
# UpdateFetcher hashes them with SHA1, so plain `sha1sum` output is correct.
# Usage: register_updates.sh [schema]   (default acore_world)
set -euo pipefail
SCHEMA="${1:-acore_world}"
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
FILES=(
  "sql/updates/world/2026_12_15_00_world_flight_to_sholazar.sql"
  "sql/updates/world/2026_12_15_01_world_souls_at_unrest.sql"
)
for f in "${FILES[@]}"; do
  if [ ! -f "$REPO/$f" ]; then
    echo "MISSING $f" >&2
    exit 1
  fi
done
SQLFILE="$(mktemp)"
for f in "${FILES[@]}"; do
  h=$(sha1sum "$REPO/$f" | awk '{print $1}')
  n=$(basename "$f")
  printf 'REPLACE INTO `updates` (name,hash,state,timestamp,speed) VALUES (%s,%s,%s,NOW(),0);\n' "'${n}'" "'${h}'" "'RELEASED'" >> "$SQLFILE"
done
cat "$SQLFILE"
mariadb -uroot "$SCHEMA" < "$SQLFILE"
rm -f "$SQLFILE"
echo "--- verify ---"
mariadb -uroot -N -B "$SCHEMA" -e "SELECT name,hash,state FROM updates WHERE name LIKE '2026_12_15%' ORDER BY name;"
