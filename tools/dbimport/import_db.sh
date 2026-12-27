#!/bin/bash
# Disposable offline DB import for milestone 4. Usage: import_db.sh [world|full]
# Runs INSIDE qdb (server already up, PATH/MYSQL_UNIX_PORT set).
set -u
SRC=/work/build/dbimport
LOG=/work/build/import
MODE=${1:-full}
ts(){ date -u +%H:%M:%S; }
log(){ echo "[$(ts)] $*"; }
MY="mariadb --no-defaults -uroot"
fail=0
for db in acore_auth acore_characters acore_playerbots acore_world; do
  $MY -e "CREATE DATABASE IF NOT EXISTS \`$db\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;" \
    || { log "FAIL create $db"; fail=1; }
done
log "databases ready (fail=$fail)"
count(){ $MY -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$1';"; }
import(){ # $1=file $2=db $3=rewrite-sed-or-empty
  local f=$1 db=$2 sed_expr=${3:-}
  [[ -r $f ]] || { log "MISSING $f"; return 1; }
  log "start $db <- $(basename "$f")"
  local t0=$SECONDS
  if [[ -n $sed_expr ]]; then
    sed "$sed_expr" "$f" | $MY --force --database="$db" 2>"$LOG/err_$db.log"
  else
    $MY --force --database="$db" < "$f" 2>"$LOG/err_$db.log"
  fi
  local rc=$?
  log "done $db rc=$rc elapsed=$((SECONDS-t0))s errlines=$(wc -l < "$LOG/err_$db.log") tables=$(count "$db")"
  sed -n 1,5p "$LOG/err_$db.log"
  [[ $rc -eq 0 ]]
}
import "$SRC/auth.sql" acore_auth || fail=1
import "$SRC/characters.sql" acore_characters || fail=1
[[ $MODE == world || $MODE == small ]] || import "$SRC/playerbots.sql" acore_playerbots || fail=1
if [[ $MODE == full ]]; then
  import "$SRC/world.sql" acore_world 's/utf8mb4_0900_ai_ci/utf8mb4_general_ci/g' || fail=1
  for u in sql/updates/world/2026_12_15_00_world_flight_to_sholazar.sql sql/updates/world/2026_12_15_01_world_souls_at_unrest.sql; do
    [[ -r $u ]] || { log "MISSING update $u"; fail=1; continue; }
    log "update $u"
    $MY --force --database=acore_world < "$u" 2>"$LOG/err_update.log"
    log "update rc=$? errlines=$(wc -l < "$LOG/err_update.log")"
    sed -n 1,3p "$LOG/err_update.log"
  done
fi
log "TABLE COUNTS: auth=$(count acore_auth) characters=$(count acore_characters) playerbots=$(count acore_playerbots) world=$(count acore_world)"
log "SUMMARY fail=$fail"
exit $fail
