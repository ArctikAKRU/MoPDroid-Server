#!/usr/bin/env bash
# Offline first-run database initialization for the LoA Pandaria playerbots server.
# Imports schemas that ship in this checkout:
#   sql/base/auth.sql -> acore_auth
#   sql/base/characters.sql -> acore_characters
#   modules/mod_playerbots/data/sql/characters/*.sql -> acore_characters
#   modules/mod_playerbots/data/sql/playerbots/base/*.sql -> acore_playerbots
# The world DB base schema is an external release artifact; pass --world-base PATH
# to import it into acore_world as well.
set -e -o pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
SOURCE_DIR="$REPO"
AUTH_DB=acore_auth
CHAR_DB=acore_characters
PB_DB=acore_playerbots
WORLD_DB=acore_world
WORLD_BASE=""
DRY=0
CLIENT=""
CONN=(-h 127.0.0.1 -P 3306 -u root)

usage() {
  cat <<USAGE
Usage: $0 [--dry-run] [--client PATH] [--source-dir PATH] [--world-base PATH] [--host H] [--port P] [--user U] [--password P] [--socket PATH]
  --dry-run     resolve and list the SQL files that would be imported, then exit
  --client      mysql/mariadb client binary (default: found on PATH)
  --source-dir  checkout/source root containing sql/ and modules/ (default: repo root)
  --world-base  external world base SQL file to import into $WORLD_DB
  --host/--port/--user/--password/--socket  connection parameters (default 127.0.0.1:3306 root)
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1; shift ;;
    --client) CLIENT="$2"; shift 2 ;;
    --source-dir) SOURCE_DIR="$2"; shift 2 ;;
    --world-base) WORLD_BASE="$2"; shift 2 ;;
    --host) CONN+=(-h "$2"); shift 2 ;;
    --port) CONN+=(-P "$2"); shift 2 ;;
    --user) CONN+=(-u "$2"); shift 2 ;;
    --password) CONN+=("-p$2"); shift 2 ;;
    --socket) CONN+=(--socket "$2"); shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
  esac
done

SQL_BASE="$SOURCE_DIR/sql/base"
PB_CHAR_SQL="$SOURCE_DIR/modules/mod_playerbots/data/sql/characters"
PB_SQL="$SOURCE_DIR/modules/mod_playerbots/data/sql/playerbots/base"

if [ -z "$CLIENT" ]; then
  for c in mariadb mysql; do
    if command -v "$c" >/dev/null 2>&1; then CLIENT=$(command -v "$c"); break; fi
  done
fi

files=()
char_files=()
pb_files=()
for f in "$SQL_BASE/auth.sql" "$SQL_BASE/characters.sql"; do
  [ -f "$f" ] || { echo "MISSING_BASE_SQL: $f" >&2; exit 3; }
  files+=("$f")
done
if [ -d "$PB_CHAR_SQL" ]; then
  while IFS= read -r f; do char_files+=("$f"); files+=("$f"); done < <(find "$PB_CHAR_SQL" -maxdepth 1 -name '*.sql' | LC_ALL=C sort)
else
  echo "MISSING_PLAYERBOTS_CHARACTERS_SQL_DIR: $PB_CHAR_SQL" >&2; exit 3
fi
if [ -d "$PB_SQL" ]; then
  while IFS= read -r f; do pb_files+=("$f"); files+=("$f"); done < <(find "$PB_SQL" -maxdepth 1 -name '*.sql' | LC_ALL=C sort)
else
  echo "MISSING_PLAYERBOTS_SQL_DIR: $PB_SQL" >&2; exit 3
fi
if [ -n "$WORLD_BASE" ]; then
  [ -f "$WORLD_BASE" ] || { echo "MISSING_WORLD_BASE: $WORLD_BASE" >&2; exit 3; }
  files+=("$WORLD_BASE")
fi

echo "repo=$SOURCE_DIR"
echo "files=${#files[@]}"
for f in "${files[@]}"; do
  printf '  %10d  %s\n' "$(wc -c < "$f")" "$f"
done

if [ "$DRY" -eq 1 ]; then
  echo "DRY_RUN_OK (no database touched)"
  exit 0
fi

if [ -z "$CLIENT" ]; then
  echo "NO_SQL_CLIENT: install a mysql/mariadb client or pass --client" >&2; exit 4
fi

run() { "$CLIENT" "${CONN[@]}" "$@"; }

run -e "CREATE DATABASE IF NOT EXISTS \`$AUTH_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
echo "AUTH_DB_OK"
run -e "CREATE DATABASE IF NOT EXISTS \`$CHAR_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
echo "CHAR_DB_OK"
run -e "CREATE DATABASE IF NOT EXISTS \`$PB_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
echo "PLAYERBOTS_DB_OK"

run "$AUTH_DB" < "$SQL_BASE/auth.sql" && echo "IMPORT_OK auth.sql"
run "$CHAR_DB" < "$SQL_BASE/characters.sql" && echo "IMPORT_OK characters.sql"
for f in "${char_files[@]}"; do
  run "$CHAR_DB" < "$f" && echo "IMPORT_OK $(basename "$f")"
done
for f in "${pb_files[@]}"; do
  run "$PB_DB" < "$f" && echo "IMPORT_OK $(basename "$f")"
done

schemas="'$AUTH_DB','$CHAR_DB','$PB_DB'"
if [ -n "$WORLD_BASE" ]; then
  run -e "CREATE DATABASE IF NOT EXISTS \`$WORLD_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
  echo "WORLD_DB_OK"
  run "$WORLD_DB" < "$WORLD_BASE" && echo "IMPORT_OK $(basename "$WORLD_BASE")"
  schemas="$schemas,'$WORLD_DB'"
fi

run -N -B -e "SELECT CONCAT('TABLES ', TABLE_SCHEMA, ' ', COUNT(*)) FROM information_schema.TABLES WHERE TABLE_SCHEMA IN ($schemas) GROUP BY TABLE_SCHEMA ORDER BY TABLE_SCHEMA;"
echo "OFFLINE_DB_INIT_DONE"
