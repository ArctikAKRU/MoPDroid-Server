#!/usr/bin/env bash
# Acceptance test for tools/db-ensure-running.sh (advice 163).
# Runs inside a disposable qdb instance; all state lives under a fresh temporary dir.
set -u -o pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
S="$REPO/tools/db-ensure-running.sh"
PORT="${DB_TEST_PORT:-3399}"
TIMEOUT="${DB_TEST_TIMEOUT:-30}"
D=$(mktemp -d /tmp/dbstate.XXXXXX)
F=$(mktemp -d /tmp/dbstatef.XXXXXX)
T=$(mktemp -d /tmp/dbstatet.XXXXXX)
H=$(mktemp -d /tmp/dbstateh.XXXXXX)
G=$(mktemp -d /tmp/dbstateg.XXXXXX)
FPID=""
STUBPID=""
rc=0
fail() { echo "ASSERT_FAIL: $*"; rc=1; }
ok() { echo "ASSERT_OK: $*"; }
M() { mariadb --no-defaults --protocol=socket --socket="$D/mariadb.sock" -u root -N -B "$@"; }
cleanup() {
  local sd p
  for sd in "$D" "$F" "$T" "$H" "$G"; do
    if [ -n "$sd" ] && [ -S "$sd/mariadb.sock" ]; then
      mariadb-admin --no-defaults --protocol=socket --socket="$sd/mariadb.sock" -u root shutdown >/dev/null 2>&1 || true
    fi
  done
  sleep 1
  for sd in "$D" "$F" "$T" "$H" "$G"; do
    if [ -n "$sd" ] && [ -f "$sd/mariadb.pid" ]; then
      p=$(cat "$sd/mariadb.pid" 2>/dev/null || true)
      if [ -n "$p" ]; then kill "$p" >/dev/null 2>&1 || true; fi
    fi
  done
  if [ -n "$FPID" ]; then kill "$FPID" >/dev/null 2>&1 || true; fi
  if [ -n "${STUBPIDFILE:-}" ] && [ -f "$STUBPIDFILE" ]; then
    while read -r p; do
      if [ -n "$p" ]; then kill "$p" >/dev/null 2>&1 || true; fi
    done < "$STUBPIDFILE"
  fi
  sleep 1
  for sd in "$D" "$F" "$T" "$H" "$G"; do
    case "$sd" in /tmp/dbstate*) rm -rf "$sd" ;; esac
  done
}
trap cleanup EXIT

test -f "$S" || { echo "MISSING_HELPER: $S"; exit 2; }
echo "state_dir=$D"

echo "== step1 first ensure"
out1=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$out1"; fail "first ensure exited nonzero"; exit 1; }
if echo "$out1" | grep -q '^DB_STARTED'; then ok "first run started server"; else fail "first run output: $out1"; fi
v=$(M -e "SELECT 1" 2>/dev/null || true)
if [ "$v" = 1 ]; then ok "health query SELECT 1 = 1"; else fail "health query failed: '$v'"; fi
v=$(M -e "SELECT CONCAT_WS(',', @@max_connections, @@innodb_buffer_pool_size, @@key_buffer_size, @@performance_schema)" 2>/dev/null || true)
if [ "$v" = "64,134217728,8388608,OFF" ]; then ok "default bounded tuning applied"; else fail "default tuning wrong: '$v'"; fi
if [ -f "$D/mariadb.tuning" ] && grep -q '^max_connections=64$' "$D/mariadb.tuning" && grep -q '^innodb_buffer_pool_mb=128$' "$D/mariadb.tuning" && grep -q '^key_buffer_mb=8$' "$D/mariadb.tuning" && grep -q '^performance_schema=off$' "$D/mariadb.tuning"; then
  ok "tuning record written"
else
  fail "tuning record missing or wrong"
fi

echo "== step2 sentinel row"
if M -e "CREATE DATABASE IF NOT EXISTS sentinel; CREATE TABLE IF NOT EXISTS sentinel.t(id INT); INSERT INTO sentinel.t VALUES (42);"; then ok "sentinel schema created"; else fail "sentinel create failed"; fi
v=$(M -e "SELECT id FROM sentinel.t" 2>/dev/null || true)
if [ "$v" = 42 ]; then ok "sentinel row present"; else fail "sentinel row missing: '$v'"; fi

echo "== step3 idempotent re-run"
out3=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$out3"; fail "second ensure exited nonzero"; }
if echo "$out3" | grep -q '^DB_ALREADY_RUNNING'; then ok "second run detects running instance"; else fail "second run output: $out3"; fi
if echo "$out3" | grep -q 'INIT_DATADIR'; then fail "re-initialized datadir on second run"; else ok "no re-init on second run"; fi
v=$(M -e "SELECT id FROM sentinel.t" 2>/dev/null || true)
if [ "$v" = 42 ]; then ok "sentinel row survived second run"; else fail "sentinel row lost after rerun: '$v'"; fi

echo "== step4 abrupt kill"
pid=$(cat "$D/mariadb.pid" 2>/dev/null || true)
if [ -n "$pid" ]; then ok "pidfile present ($pid)"; else fail "no pidfile before kill"; fi
if [ -n "$pid" ]; then kill -9 "$pid" 2>/dev/null || true; fi
sleep 1
if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then fail "server still alive after SIGKILL"; else ok "server process gone after SIGKILL"; fi
out4=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$out4"; fail "ensure after kill exited nonzero"; }
if echo "$out4" | grep -Eq '^DB_(STARTED|RESTARTED)'; then ok "ensure recovered and restarted server after abrupt kill"; else fail "ensure after kill output: $out4"; fi
if echo "$out4" | grep -q 'INIT_DATADIR'; then fail "re-initialized datadir after abrupt kill"; else ok "datadir not re-initialized after kill"; fi
v=$(M -e "SELECT id FROM sentinel.t" 2>/dev/null || true)
if [ "$v" = 42 ]; then ok "sentinel row survived abrupt kill"; else fail "sentinel row lost after kill: '$v'"; fi

echo "== step2b first-run INIT_DATADIR assertion"
if echo "${out1:-}" | grep -q 'INIT_DATADIR'; then ok "first run reported INIT_DATADIR"; else fail "first run did not report INIT_DATADIR: ${out1:-}"; fi

echo "== step4b foreign pid in stale pidfile"
PORT2=$((PORT + 1))
sleep 300 &
FPID=$!
if kill -0 "$FPID" 2>/dev/null; then ok "foreign pid started ($FPID)"; else fail "foreign pid failed to start"; fi
echo "$FPID" > "$F/mariadb.pid"
outF=$(bash "$S" --state-dir "$F" --port "$PORT2" --timeout "$TIMEOUT" 2>&1) || { echo "$outF"; fail "ensure with foreign pid exited nonzero"; }
if echo "$outF" | grep -q 'STALE_PIDFILE_FOREIGN_PID'; then ok "foreign pid reported"; else fail "foreign pid not reported: $outF"; fi
if echo "$outF" | grep -q '^DB_STARTED'; then ok "helper started its own server despite foreign pid"; else fail "helper did not start with foreign pid: $outF"; fi
if kill -0 "$FPID" 2>/dev/null; then ok "foreign pid left alive"; else fail "foreign pid was killed"; fi
vF=$(mariadb --no-defaults --protocol=socket --socket="$F/mariadb.sock" -u root -N -B -e "SELECT 1" 2>/dev/null || true)
if [ "$vF" = 1 ]; then ok "helper server on foreign-pid state dir healthy"; else fail "helper server on foreign-pid state dir not healthy: '$vF'"; fi

echo "== step4c timeout with non-listening server stub"
STUB="$T/stub-server.sh"
STUBPIDFILE="$T/stub.pid"
cat > "$STUB" <<STUBEOF
#!/usr/bin/env bash
echo \$\$ >> "$STUBPIDFILE"
exec -a "\$0" sleep 60
STUBEOF
chmod +x "$STUB"
PORT3=$((PORT + 2))
rc5=0
outT=$(bash "$S" --state-dir "$T" --port "$PORT3" --timeout 3 --server "$STUB" 2>&1) || rc5=$?
if [ "$rc5" -eq 5 ]; then ok "timeout run exited 5"; else fail "timeout run exited $rc5 (expected 5): $outT"; fi
if echo "$outT" | grep -q 'DB_START_FAILED'; then ok "timeout run reported DB_START_FAILED"; else fail "timeout run output: $outT"; fi
sleep 1
if [ ! -s "$STUBPIDFILE" ]; then
  fail "timeout stub never ran (no PID recorded); cannot confirm orphan reaping"
else
  nrec=0; nalive=0
  while read -r sp; do
    if [ -n "$sp" ]; then
      nrec=$((nrec + 1))
      if kill -0 "$sp" 2>/dev/null; then nalive=$((nalive + 1)); kill "$sp" >/dev/null 2>&1 || true; fi
    fi
  done < "$STUBPIDFILE"
  if [ "$nrec" -ge 1 ]; then ok "timeout stub ran ($nrec recorded pid(s))"; else fail "timeout stub recorded no pid"; fi
  if [ "$nalive" -eq 0 ]; then ok "no stub server alive after timeout"; else fail "$nalive stub server process(es) still alive after timeout"; fi
fi

echo "== step4d engine version policy"
PROBE="$REPO/tools/db-engine-probe.sh"
if bash "$PROBE" --version "11.8.6-MariaDB-5ubuntu0.1" 2>&1 | grep -q '^DB_ENGINE_SUPPORTED'; then ok "target 11.8 classified supported"; else fail "11.8 not supported"; fi
outSub=$(bash "$PROBE" --version "10.11.6-MariaDB" 2>&1) && pSub=0 || pSub=$?
if [ "$pSub" -eq 0 ] && echo "$outSub" | grep -q '^DB_ENGINE_SUBSTITUTE'; then ok "other MariaDB classified substitute"; else fail "substitute classification: $outSub"; fi
for bad in "8.0.36" "10.3.39-MariaDB" "not-a-version"; do
  rcB=0
  outB=$(bash "$PROBE" --version "$bad" 2>&1) || rcB=$?
  if [ "$rcB" -eq 3 ] && echo "$outB" | grep -q '^DB_ENGINE_UNSUPPORTED'; then ok "unsupported version rejected: $bad"; else fail "version not rejected: $bad rc=$rcB out=$outB"; fi
done
if [ -f "$D/mariadb.version" ] && grep -q 'MariaDB' "$D/mariadb.version"; then ok "managed engine version recorded"; else fail "engine version file missing/invalid"; fi
if echo "$out4" | grep -q '^DB_ENGINE_SUPPORTED'; then ok "helper emitted supported engine classification"; else fail "helper did not emit engine classification: $out4"; fi

echo "== step4i engine version stamp gate"
rcV=0
outV=$(bash "$S" --state-dir "$T" --port "$PORT3" --timeout 3 2>&1) || rcV=$?
if [ "$rcV" -eq 6 ] && echo "$outV" | grep -q '^DB_VERSION_STAMP_MISSING'; then
  ok "missing version stamp refused for existing data"
else
  fail "missing version stamp not refused rc=$rcV out=$outV"
fi
printf 'not-a-version\n' > "$T/mariadb.version"
rcV=0
outV=$(bash "$S" --state-dir "$T" --port "$PORT3" --timeout 3 2>&1) || rcV=$?
if [ "$rcV" -eq 6 ] && echo "$outV" | grep -q '^DB_VERSION_STAMP_CORRUPT'; then
  ok "corrupt version stamp refused"
else
  fail "corrupt version stamp not refused rc=$rcV out=$outV"
fi
printf '10.3.39-MariaDB\n' > "$T/mariadb.version"
rcV=0
outV=$(bash "$S" --state-dir "$T" --port "$PORT3" --timeout 3 2>&1) || rcV=$?
if [ "$rcV" -eq 6 ] && echo "$outV" | grep -q '^DB_VERSION_STAMP_UNSUPPORTED'; then
  ok "unsupported recorded engine version refused"
else
  fail "unsupported recorded version not refused rc=$rcV out=$outV"
fi
printf '99.0.0-MariaDB\n' > "$T/mariadb.version"
rcV=0
outV=$(bash "$S" --state-dir "$T" --port "$PORT3" --timeout 3 2>&1) || rcV=$?
if [ "$rcV" -eq 6 ] && echo "$outV" | grep -q '^DB_ENGINE_DOWNGRADE'; then
  ok "engine downgrade refused"
else
  fail "engine downgrade not refused rc=$rcV out=$outV"
fi
printf '10.11.6-MariaDB\n' > "$T/mariadb.version"
rcV=0
outV=$(bash "$S" --state-dir "$T" --port "$PORT3" --timeout 3 2>&1) || rcV=$?
if [ "$rcV" -eq 6 ] && echo "$outV" | grep -q '^DB_ENGINE_UPGRADE_UNSUPPORTED'; then
  ok "unverified engine major upgrade refused"
else
  fail "engine major upgrade not refused rc=$rcV out=$outV"
fi
: > "$T/restore.journal"
rcJ=0
outJ=$(bash "$S" --state-dir "$T" --stop 2>&1) || rcJ=$?
if [ "$rcJ" -eq 5 ] && echo "$outJ" | grep -q '^DB_RECOVERY_JOURNAL_CORRUPT'; then
  ok "corrupt restore journal fails closed before action"
else
  fail "corrupt restore journal not refused rc=$rcJ out=$outJ"
fi
rm -f "$T/restore.journal"

echo "== step4e exclusive lock and stale lock reclaim"
( flock -n 9 || exit 9; exec sleep 30 ) 9>>"$D/.ensure.lock" &
HOLDER=$!
sleep 0.4
rcL=0
outL=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || rcL=$?
if [ "$rcL" -eq 7 ] && echo "$outL" | grep -q '^DB_LOCKED'; then ok "concurrent invocation rejected by exclusive lock"; else fail "lock did not block concurrent run rc=$rcL out=$outL"; fi
kill -9 "$HOLDER" 2>/dev/null || true
wait "$HOLDER" 2>/dev/null || true
sleep 0.2
outReclaim=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$outReclaim"; fail "lock not reclaimed after holder death"; }
if echo "$outReclaim" | grep -q '^DB_ALREADY_RUNNING'; then ok "stale lock reclaimed after holder death"; else fail "stale lock not reclaimed: $outReclaim"; fi

echo "== step4f graceful stop and repeat"
outStop=$(bash "$S" --state-dir "$D" --stop --stop-timeout 10 2>&1) || { echo "$outStop"; fail "stop exited nonzero"; }
if echo "$outStop" | grep -q '^DB_STOPPED'; then ok "managed server stopped gracefully"; else fail "stop output: $outStop"; fi
pidD=$(cat "$D/mariadb.pid" 2>/dev/null || true)
if [ -z "$pidD" ] && [ ! -e "$D/mariadb.sock" ]; then ok "pidfile and socket removed after stop"; else fail "stale pidfile/socket after stop"; fi
outStop2=$(bash "$S" --state-dir "$D" --stop --stop-timeout 10 2>&1) || { echo "$outStop2"; fail "repeat stop exited nonzero"; }
if echo "$outStop2" | grep -q '^DB_NOT_RUNNING'; then ok "repeat stop is idempotent"; else fail "repeat stop output: $outStop2"; fi
outRestart=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$outRestart"; fail "restart after stop failed"; }
if echo "$outRestart" | grep -Eq '^DB_(STARTED|RESTARTED)'; then ok "restart after graceful stop"; else fail "restart output: $outRestart"; fi
v=$(M -e "SELECT id FROM sentinel.t" 2>/dev/null || true)
if [ "$v" = 42 ]; then ok "sentinel row survived graceful stop/restart"; else fail "sentinel row lost after stop/restart: '$v'"; fi

echo "== step4h configurable tuning and mismatch refusal"
PORT5=$((PORT + 4))
G_ARGS=(
  --state-dir "$G" --port "$PORT5" --timeout "$TIMEOUT"
  --max-connections 12 --innodb-buffer-pool-mb 32 --key-buffer-mb 4
  --performance-schema on
)
MG() { mariadb --no-defaults --protocol=socket --socket="$G/mariadb.sock" -u root -N -B "$@"; }
outG=$(bash "$S" "${G_ARGS[@]}" 2>&1) || { echo "$outG"; fail "custom tuning start failed"; }
if echo "$outG" | grep -q '^DB_STARTED'; then ok "custom tuning server started"; else fail "custom tuning output: $outG"; fi
v=$(MG -e "SELECT CONCAT_WS(',', @@max_connections, @@innodb_buffer_pool_size, @@key_buffer_size, @@performance_schema)" 2>/dev/null || true)
if [ "$v" = "12,33554432,4194304,ON" ]; then ok "custom tuning variables applied"; else fail "custom tuning variables wrong: '$v'"; fi
if [ -f "$G/mariadb.tuning" ] && grep -q '^max_connections=12$' "$G/mariadb.tuning" && grep -q '^innodb_buffer_pool_mb=32$' "$G/mariadb.tuning" && grep -q '^key_buffer_mb=4$' "$G/mariadb.tuning" && grep -q '^performance_schema=on$' "$G/mariadb.tuning"; then
  ok "custom tuning record written"
else
  fail "custom tuning record missing or wrong"
fi
rcM=0
outM=$(bash "$S" --state-dir "$G" --port "$PORT5" --timeout "$TIMEOUT" 2>&1) || rcM=$?
if [ "$rcM" -eq 8 ] && echo "$outM" | grep -q '^DB_RUNNING_TUNING_MISMATCH'; then
  ok "running tuning mismatch refused"
else
  fail "running tuning mismatch not refused rc=$rcM out=$outM"
fi
outG2=$(bash "$S" "${G_ARGS[@]}" 2>&1) || { echo "$outG2"; fail "matching repeat start failed"; }
if echo "$outG2" | grep -q '^DB_ALREADY_RUNNING'; then ok "matching repeat start accepted"; else fail "matching repeat output: $outG2"; fi
outGS=$(bash "$S" --state-dir "$G" --stop --stop-timeout 10 2>&1) || { echo "$outGS"; fail "custom tuning stop failed"; }
if echo "$outGS" | grep -q '^DB_STOPPED'; then ok "custom tuning server stopped"; else fail "custom tuning stop output: $outGS"; fi

echo "== step4g argument validation and incomplete init guard"
rcA=0
outA=$(bash "$S" --state-dir 2>&1) || rcA=$?
if [ "$rcA" -eq 2 ] && echo "$outA" | grep -q '^MISSING_VALUE'; then ok "missing option value rejected"; else fail "missing value rc=$rcA out=$outA"; fi
rcT=0
outT=$(bash "$S" --state-dir "$H" --timeout 0 2>&1) || rcT=$?
if [ "$rcT" -eq 2 ] && echo "$outT" | grep -q '^INVALID_TIMEOUT'; then ok "zero timeout rejected"; else fail "zero timeout rc=$rcT out=$outT"; fi
for bad_tune in "--max-connections 0" "--innodb-buffer-pool-mb abc" "--key-buffer-mb 513" "--performance-schema maybe"; do
  rcV=0
  outV=$(bash "$S" --state-dir "$H" $bad_tune 2>&1) || rcV=$?
  if [ "$rcV" -eq 2 ] && echo "$outV" | grep -q '^INVALID_'; then ok "invalid tuning rejected: $bad_tune"; else fail "invalid tuning not rejected: $bad_tune rc=$rcV out=$outV"; fi
done
mkdir -p "$H/data/mysql"
printf 'partial\n' > "$H/data/partial-file"
PORT4=$((PORT + 3))
rcH=0
outH=$(bash "$S" --state-dir "$H" --port "$PORT4" --timeout "$TIMEOUT" 2>&1) || rcH=$?
if [ "$rcH" -eq 5 ] && echo "$outH" | grep -q '^DB_INIT_INCOMPLETE'; then ok "incomplete init refused"; else fail "incomplete init rc=$rcH out=$outH"; fi
if [ -f "$H/data/partial-file" ] && [ ! -e "$H/data/.loa-init-complete" ]; then ok "incomplete data dir left untouched"; else fail "incomplete data dir mutated"; fi
outH2=$(bash "$S" --state-dir "$H" --port "$PORT4" --timeout "$TIMEOUT" --reset-incomplete-init 2>&1) || { echo "$outH2"; fail "reset incomplete init failed"; }
if echo "$outH2" | grep -q '^RESET_INCOMPLETE_INIT' && echo "$outH2" | grep -q '^INIT_DATADIR' && echo "$outH2" | grep -Eq '^DB_(STARTED|RESTARTED)'; then ok "explicit reset reinitialized cleanly"; else fail "reset output: $outH2"; fi
if [ -f "$H/data/.loa-init-complete" ] && [ ! -e "$H/data/partial-file" ]; then ok "init completion marker present after reset"; else fail "init marker/partial state wrong"; fi
bash "$S" --state-dir "$H" --stop --stop-timeout 10 >/dev/null 2>&1 || true

echo "== step5 scope"
if [ -S "$D/mariadb.sock" ]; then ok "socket lives inside state dir"; else fail "socket not present in state dir"; fi
if [ -e /var/lib/mysql ]; then echo "INFO: host default datadir path exists (pre-existing, not touched by test)"; else ok "host default datadir path absent"; fi
ok "all state under $D"

echo "== step6 backup/restore and crash recovery"
BACKUP="$D/backups/full"
outB=$(bash "$S" --state-dir "$D" --backup "$BACKUP" --stop-timeout 10 2>&1) || { echo "$outB"; fail "backup failed"; }
if echo "$outB" | grep -q '^DB_BACKUP_COMPLETE' && echo "$outB" | grep -q '^DB_STOPPED'; then
  ok "running server cleanly stopped and backup completed"
else
  fail "backup output: $outB"
fi
if [ -f "$BACKUP/backup.complete" ] && [ -f "$BACKUP/backup.info" ] && [ -f "$BACKUP/manifest.sha256" ] && [ -f "$BACKUP/mariadb.version" ] && [ -f "$BACKUP/data/.loa-init-complete" ]; then
  ok "backup metadata, manifest, stamp, and data marker present"
else
  fail "backup structure incomplete"
fi
if grep -q '^format=loa-db-backup/v1$' "$BACKUP/backup.info" && grep -q '^engine_version=.*MariaDB' "$BACKUP/backup.info"; then
  ok "backup metadata format and engine version recorded"
else
  fail "backup metadata invalid: $(cat "$BACKUP/backup.info" 2>/dev/null || true)"
fi
if [ ! -f "$D/mariadb.pid" ] && [ ! -e "$D/mariadb.sock" ]; then
  ok "backup left server stopped with no pid/socket"
else
  fail "backup left stale pid/socket"
fi

outR0=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$outR0"; fail "start for mutation failed"; }
if echo "$outR0" | grep -Eq '^DB_(STARTED|RESTARTED)'; then ok "server restarted for post-backup mutation"; else fail "mutation start output: $outR0"; fi
if M -e "UPDATE sentinel.t SET id=99; CREATE TABLE sentinel.after_backup(id INT);" 2>/dev/null; then
  ok "post-backup mutation applied"
else
  fail "post-backup mutation failed"
fi
outS1=$(bash "$S" --state-dir "$D" --stop --stop-timeout 10 2>&1) || { echo "$outS1"; fail "stop before restore failed"; }
if echo "$outS1" | grep -q '^DB_STOPPED'; then ok "server stopped before restore"; else fail "stop before restore output: $outS1"; fi
outRS=$(bash "$S" --state-dir "$D" --restore "$BACKUP" 2>&1) || { echo "$outRS"; fail "restore failed"; }
if echo "$outRS" | grep -q '^DB_RESTORE_COMPLETE'; then ok "backup restored into state dir"; else fail "restore output: $outRS"; fi
outRA=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$outRA"; fail "start after restore failed"; }
if echo "$outRA" | grep -Eq '^DB_(STARTED|RESTARTED)'; then ok "server started after restore"; else fail "start after restore output: $outRA"; fi
v=$(M -e "SELECT id FROM sentinel.t" 2>/dev/null || true)
t=$(M -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='sentinel' AND TABLE_NAME='after_backup'" 2>/dev/null || true)
if [ "$v" = 42 ] && [ "$t" = 0 ]; then
  ok "restore recovered sentinel row and discarded post-backup table"
else
  fail "restore data mismatch id='$v' after_backup='$t'"
fi

rcR=0
outR=0
outR=$(bash "$S" --state-dir "$D" --restore "$BACKUP" 2>&1) || rcR=$?
if [ "$rcR" -eq 5 ] && echo "$outR" | grep -q '^DB_RESTORE_SERVER_RUNNING'; then
  ok "restore refuses while managed server is running"
else
  fail "restore-while-running not refused rc=$rcR out=$outR"
fi
outS2=$(bash "$S" --state-dir "$D" --stop --stop-timeout 10 2>&1) || { echo "$outS2"; fail "stop after restore-run check failed"; }
if echo "$outS2" | grep -q '^DB_STOPPED'; then ok "server stopped for restore fault tests"; else fail "stop fault-test output: $outS2"; fi

rm -f "$D/.loa-clean-stop"
rcU=0
outU=$(bash "$S" --state-dir "$D" --backup "$D/backups/unclean" --stop-timeout 10 2>&1) || rcU=$?
if [ "$rcU" -eq 9 ] && echo "$outU" | grep -q '^DB_BACKUP_UNCLEAN_SHUTDOWN' && [ ! -e "$D/backups/unclean" ]; then
  ok "backup refuses stopped data without verified clean shutdown"
else
  fail "unclean stopped backup not refused rc=$rcU out=$outU"
fi
bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" >/dev/null 2>&1 || true
outClean=$(bash "$S" --state-dir "$D" --stop --stop-timeout 10 2>&1) || { echo "$outClean"; fail "clean stop before backup tests failed"; }
if echo "$outClean" | grep -q '^DB_STOPPED' && [ -f "$D/.loa-clean-stop" ]; then
  ok "clean stop wrote marker"
else
  fail "clean stop marker wrong: $outClean"
fi

ln -s /etc/passwd "$D/data/unsafe-link"
rcUnsafe=0
outUnsafe=$(bash "$S" --state-dir "$D" --backup "$D/backups/unsafe" --stop-timeout 10 2>&1) || rcUnsafe=$?
if [ "$rcUnsafe" -eq 5 ] && echo "$outUnsafe" | grep -q '^DB_BACKUP_UNSAFE_ENTRY' && [ ! -e "$D/backups/unsafe" ]; then
  ok "backup refuses symlink entry"
else
  fail "symlink data not refused rc=$rcUnsafe out=$outUnsafe"
fi
rm -f "$D/data/unsafe-link"

INCOMPLETE="$D/backups/incomplete"
mkdir -p "$INCOMPLETE"
printf 'format=loa-db-backup/v1\n' > "$INCOMPLETE/backup.info"
rcI=0
outI=$(bash "$S" --state-dir "$D" --restore "$INCOMPLETE" 2>&1) || rcI=$?
if [ "$rcI" -eq 5 ] && echo "$outI" | grep -q '^DB_RESTORE_BACKUP_INCOMPLETE'; then
  ok "incomplete backup refused"
else
  fail "incomplete backup not refused rc=$rcI out=$outI"
fi

PARTIAL="$D/backups/partial"
FAKEBIN="$D/fakebin"
mkdir -p "$FAKEBIN"
cat > "$FAKEBIN/cp" <<FAKECP
#!/usr/bin/env bash
for last; do :; done
if [[ "\$last" == *"/partial.tmp/data" ]]; then
  mkdir -p "\$last"
  printf 'partial\n' > "\$last/partial"
  kill -9 "\$PPID" 2>/dev/null || true
  exit 1
fi
exec /bin/cp "\$@"
FAKECP
chmod +x "$FAKEBIN/cp"
rcP=0
outP=$(PATH="$FAKEBIN:$PATH" bash "$S" --state-dir "$D" --backup "$PARTIAL" --stop-timeout 10 2>&1) || rcP=$?
if [ "$rcP" -ne 0 ] && [ ! -e "$PARTIAL" ] && [ -d "$PARTIAL.tmp" ] && [ -f "$PARTIAL.tmp/data/partial" ]; then
  ok "SIGKILL during backup leaves only incomplete temp sibling"
else
  fail "partial backup state wrong rc=$rcP out=$outP"
fi
outP2=$(bash "$S" --state-dir "$D" --backup "$PARTIAL" --stop-timeout 10 2>&1) || { echo "$outP2"; fail "retry backup after partial failure failed"; }
if echo "$outP2" | grep -q '^DB_BACKUP_COMPLETE' && [ -f "$PARTIAL/backup.complete" ] && [ ! -e "$PARTIAL.tmp" ]; then
  ok "backup retry discarded stale temp sibling and completed"
else
  fail "backup retry output/state wrong: $outP2"
fi
if [ -f "$PARTIAL/manifest.sha256" ]; then
  ok "backup manifest covers data and stamp"
else
  fail "backup manifest missing"
fi
printf 'X' >> "$PARTIAL/data/ibdata1"
rcC=0
outC=$(bash "$S" --state-dir "$D" --restore "$PARTIAL" 2>&1) || rcC=$?
if [ "$rcC" -eq 5 ] && echo "$outC" | grep -q '^DB_RESTORE_BACKUP_CORRUPT'; then
  ok "restore refuses backup with modified data checksum"
else
  fail "corrupt backup not refused rc=$rcC out=$outC"
fi

outMut=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$outMut"; fail "start for restore crash test failed"; }
if M -e "UPDATE sentinel.t SET id=77;" 2>/dev/null; then ok "pre-restore mutation applied"; else fail "pre-restore mutation failed"; fi
outStopC=$(bash "$S" --state-dir "$D" --stop --stop-timeout 10 2>&1) || { echo "$outStopC"; fail "stop before restore crash test failed"; }
FAKESWAP="$D/fakeswap"
mkdir -p "$FAKESWAP"
cat > "$FAKESWAP/mv" <<FAKEMV
#!/usr/bin/env bash
if [ "\$1" = "$D/data.restore" ] && [ "\$2" = "$D/data" ]; then
  kill -9 "\$PPID" 2>/dev/null || true
  exit 1
fi
exec /bin/mv "\$@"
FAKEMV
chmod +x "$FAKESWAP/mv"
rcRC=0
PATH="$FAKESWAP:$PATH" bash "$S" --state-dir "$D" --restore "$BACKUP" >"$D/restore-crash.out" 2>&1 || rcRC=$?
if [ "$rcRC" -ne 0 ] && [ -f "$D/restore.journal" ] && [ ! -e "$D/data" ] && [ -d "$D/data.restore" ]; then
  ok "SIGKILL during restore swap leaves journal and staged data"
else
  fail "restore crash state wrong rc=$rcRC journal=$(ls -A "$D" 2>/dev/null | tr '\n' ' ')"
fi
outRec=$(bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" 2>&1) || { echo "$outRec"; fail "recovery start after restore crash failed"; }
if echo "$outRec" | grep -q 'RESTORE_RECOVERY_COMPLETED' && echo "$outRec" | grep -Eq '^DB_(STARTED|RESTARTED)'; then
  ok "restore journal recovered and server started"
else
  fail "restore recovery output: $outRec"
fi
v=$(M -e "SELECT id FROM sentinel.t" 2>/dev/null || true)
if [ "$v" = 42 ] && [ ! -e "$D/restore.journal" ] && [ ! -e "$D/data.pre-restore" ]; then
  ok "restore recovery completed backup data and cleaned journal"
else
  fail "restore recovery data/state wrong id='$v' journal=$(ls -A "$D" 2>/dev/null | tr '\n' ' ')"
fi
bash "$S" --state-dir "$D" --stop --stop-timeout 10 >/dev/null 2>&1 || true
# Re-start so the final scope check has the managed socket present.
bash "$S" --state-dir "$D" --port "$PORT" --timeout "$TIMEOUT" >/dev/null 2>&1 || true

if [ "$rc" -eq 0 ]; then echo "ACCEPTANCE_PASS"; else echo "ACCEPTANCE_FAIL"; fi
exit "$rc"
