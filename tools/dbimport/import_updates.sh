#!/bin/bash
# Resumable import of playerbots.sql + pending world updates into acore_world.
# Runs INSIDE qdb (server up, socket configured). Per-unit .done markers.
#
# Failure contract (cycle 260):
#  * mariadb --force returns rc=0 even when statements fail, so a unit is only
#    marked done when the client emitted no 'ERROR' lines on stderr.
#  * Markers are scoped per MariaDB instance (keyed on @@datadir) unless
#    IMPORT_STATE_DIR is set, so one instance's markers never suppress another's.
set -u
SRC=/work/build/dbimport
LOG=/work/build/import
BUDGET=${BUDGET:-240}
MY="mariadb --no-defaults -uroot"
ts(){ date -u +%H:%M:%S; }
log(){ echo "[$(ts)] $*"; }
mkdir -p "$LOG"
DATADIR=$($MY -N -B -e 'SELECT @@datadir' 2>/dev/null) || { log 'FAIL probe datadir'; exit 1; }
[[ -n $DATADIR ]] || { log 'FAIL empty datadir'; exit 1; }
KEY=$(printf '%s' "$DATADIR" | tr -c 'A-Za-z0-9._-' '_')
ST=${IMPORT_STATE_DIR:-$LOG/ustate/$KEY}
log "instance_key=$KEY state=$ST"
mkdir -p "$ST"
$MY -e "CREATE DATABASE IF NOT EXISTS \`acore_world\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;" || { log 'FAIL create db'; exit 1; }
count(){ $MY -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='acore_world';"; }
start=$SECONDS
run_unit(){ # $1=label $2=file $3=optional sed rewrite
  local label=$1 f=$2 rw=${3:-}
  [[ -r $f ]] || { log "MISSING $label ($f)"; return 1; }
  if [[ -f $ST/$label.done ]]; then log "skip $label (done)"; return 0; fi
  if (( SECONDS - start > BUDGET )); then log "BUDGET_REACHED after $((SECONDS-start))s before $label"; return 3; fi
  local t0=$SECONDS rc=0 err="$LOG/err_$label.log" nerr
  : > "$err"
  if [[ -n $rw ]]; then sed "$rw" "$f" | $MY --force --database=acore_world 2>"$err"; rc=${PIPESTATUS[1]}
  else $MY --force --database=acore_world < "$f" 2>"$err"; rc=$?; fi
  nerr=$(grep -c '^ERROR' "$err" || true)
  log "$label rc=$rc errors=${nerr:-0} elapsed=$((SECONDS-t0))s errlines=$(wc -l < "$err")"
  if [[ $rc -ne 0 || ${nerr:-0} -gt 0 ]]; then
    sed -n 1,5p "$err"
    log "$label FAILED no_marker_written"
    return 1
  fi
  touch "$ST/$label.done"
}
fail=0
run_unit playerbots "$SRC/playerbots.sql" || fail=$?
for u in 2026_12_15_00_world_flight_to_sholazar 2026_12_15_01_world_souls_at_unrest; do
  run_unit "$u" "sql/updates/world/$u.sql" || fail=$?
done
log "acore_world_tables=$(count) fail=$fail elapsed=$((SECONDS-start))s"
[[ $fail -eq 0 ]] || exit $fail
log "UPDATES_DONE units=$(ls "$ST"/*.done 2>/dev/null | wc -l)"
