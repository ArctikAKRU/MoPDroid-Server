#!/usr/bin/env bash
# Idempotent "ensure running" helper for a private, disposable MariaDB instance.
# All state (data dir, socket, pid file, error log) lives under --state-dir.
# It never reads host configuration or touches any default/host database path.
set -e -o pipefail

STATE_DIR=""
PORT=3307
TIMEOUT=30
STOP_TIMEOUT=10
MAX_CONNECTIONS=64
INNODB_BUFFER_POOL_MB=128
KEY_BUFFER_MB=8
PERFORMANCE_SCHEMA=0
ACTION=start
RESET_INCOMPLETE=0
SERVER_BIN=""
CLIENT_BIN=""
ADMIN_BIN=""
INIT_BIN=""
ENGINE_PROBE=""
BACKUP_DIR=""
TEMP_BACKUP_DIR=""
TEMP_RESTORE_DIR=""

usage() {
  cat <<USAGE
Usage: db-ensure-running.sh --state-dir DIR [options]
  --state-dir DIR   private directory holding data/, socket, pid and error log (required)
  --stop            gracefully stop the managed server (servers-down-before-DB caller)
  --backup DIR      cleanly stop and atomically back up initialized state to new DIR
  --restore DIR     restore a verified backup into a stopped state directory
  --port N          TCP port on 127.0.0.1 (default: 3307)
  --timeout N       bounded readiness wait in seconds (default: 30)
  --stop-timeout N  seconds to wait for graceful stop before SIGKILL (default: 10)
  --max-connections N       bounded client connection limit, 1..512 (default: 64)
  --innodb-buffer-pool-mb N InnoDB buffer pool MiB, 16..2048 (default: 128)
  --key-buffer-mb N         MyISAM key buffer MiB, 1..512 (default: 8)
  --performance-schema on|off  enable/disable performance_schema (default: off)
  --reset-incomplete-init  remove a non-empty data dir lacking the init completion marker
  --server BIN      mariadbd binary (default: found on PATH)
  --client BIN      mariadb/mysql client binary (default: found on PATH)
  --admin BIN       mariadb-admin binary (default: found on PATH)
  --init-db BIN     mariadb-install-db binary (default: found on PATH)
  --engine-probe BIN  engine-version policy helper (default: sibling db-engine-probe.sh)
  -h, --help        show this help
USAGE
}

need_val() {
  [ "$#" -ge 2 ] || { echo "MISSING_VALUE: $1" >&2; exit 2; }
}
while [ $# -gt 0 ]; do
  case "$1" in
    --state-dir) need_val "$@"; STATE_DIR="$2"; shift 2 ;;
    --stop) ACTION=stop; shift ;;
    --backup) ACTION=backup; need_val "$@"; BACKUP_DIR="$2"; shift 2 ;;
    --restore) ACTION=restore; need_val "$@"; BACKUP_DIR="$2"; shift 2 ;;
    --reset-incomplete-init) RESET_INCOMPLETE=1; shift ;;
    --port) need_val "$@"; PORT="$2"; shift 2 ;;
    --timeout) need_val "$@"; TIMEOUT="$2"; shift 2 ;;
    --stop-timeout) need_val "$@"; STOP_TIMEOUT="$2"; shift 2 ;;
    --max-connections) need_val "$@"; MAX_CONNECTIONS="$2"; shift 2 ;;
    --innodb-buffer-pool-mb) need_val "$@"; INNODB_BUFFER_POOL_MB="$2"; shift 2 ;;
    --key-buffer-mb) need_val "$@"; KEY_BUFFER_MB="$2"; shift 2 ;;
    --performance-schema)
      need_val "$@"
      case "$2" in
        on|ON|1) PERFORMANCE_SCHEMA=1 ;;
        off|OFF|0) PERFORMANCE_SCHEMA=0 ;;
        *) echo "INVALID_PERFORMANCE_SCHEMA: $2" >&2; exit 2 ;;
      esac
      shift 2 ;;
    --server) need_val "$@"; SERVER_BIN="$2"; shift 2 ;;
    --client) need_val "$@"; CLIENT_BIN="$2"; shift 2 ;;
    --admin) need_val "$@"; ADMIN_BIN="$2"; shift 2 ;;
    --init-db) need_val "$@"; INIT_BIN="$2"; shift 2 ;;
    --engine-probe) need_val "$@"; ENGINE_PROBE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage; exit 2 ;;
  esac
done

if [ -z "$STATE_DIR" ]; then
  echo "STATE_DIR_REQUIRED: pass --state-dir <private disposable dir>" >&2
  exit 2
fi
case "$TIMEOUT" in ''|*[!0-9]*) echo "INVALID_TIMEOUT: $TIMEOUT" >&2; exit 2 ;; esac
case "$STOP_TIMEOUT" in ''|*[!0-9]*) echo "INVALID_STOP_TIMEOUT: $STOP_TIMEOUT" >&2; exit 2 ;; esac
[ "$TIMEOUT" -ge 1 ] || { echo "INVALID_TIMEOUT: $TIMEOUT" >&2; exit 2; }
[ "$STOP_TIMEOUT" -ge 1 ] || { echo "INVALID_STOP_TIMEOUT: $STOP_TIMEOUT" >&2; exit 2; }
case "$PORT" in ''|*[!0-9]*) echo "INVALID_PORT: $PORT" >&2; exit 2 ;; esac
{ [ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ]; } || { echo "INVALID_PORT: $PORT" >&2; exit 2; }
case "$MAX_CONNECTIONS" in ''|*[!0-9]*) echo "INVALID_MAX_CONNECTIONS: $MAX_CONNECTIONS" >&2; exit 2 ;; esac
{ [ "$MAX_CONNECTIONS" -ge 1 ] && [ "$MAX_CONNECTIONS" -le 512 ]; } || { echo "INVALID_MAX_CONNECTIONS: $MAX_CONNECTIONS" >&2; exit 2; }
case "$INNODB_BUFFER_POOL_MB" in ''|*[!0-9]*) echo "INVALID_INNODB_BUFFER_POOL_MB: $INNODB_BUFFER_POOL_MB" >&2; exit 2 ;; esac
{ [ "$INNODB_BUFFER_POOL_MB" -ge 16 ] && [ "$INNODB_BUFFER_POOL_MB" -le 2048 ]; } || { echo "INVALID_INNODB_BUFFER_POOL_MB: $INNODB_BUFFER_POOL_MB" >&2; exit 2; }
case "$KEY_BUFFER_MB" in ''|*[!0-9]*) echo "INVALID_KEY_BUFFER_MB: $KEY_BUFFER_MB" >&2; exit 2 ;; esac
{ [ "$KEY_BUFFER_MB" -ge 1 ] && [ "$KEY_BUFFER_MB" -le 512 ]; } || { echo "INVALID_KEY_BUFFER_MB: $KEY_BUFFER_MB" >&2; exit 2; }

find_bin() { command -v "$1" 2>/dev/null || true; }
[ -n "$SERVER_BIN" ] || SERVER_BIN=$(find_bin mariadbd)
[ -n "$CLIENT_BIN" ] || CLIENT_BIN=$(find_bin mariadb)
[ -z "$CLIENT_BIN" ] && CLIENT_BIN=$(find_bin mysql)
[ -n "$ADMIN_BIN" ] || ADMIN_BIN=$(find_bin mariadb-admin)
[ -n "$INIT_BIN" ] || INIT_BIN=$(find_bin mariadb-install-db)

if [ -z "$SERVER_BIN" ] || [ ! -x "$SERVER_BIN" ]; then
  echo "NO_DB_SERVER: mariadbd/mysqld not found; install a MariaDB server or pass --server" >&2
  exit 4
fi
if [ -z "$CLIENT_BIN" ] || [ ! -x "$CLIENT_BIN" ]; then
  echo "NO_SQL_CLIENT: mariadb/mysql client not found; install a client or pass --client" >&2
  exit 4
fi
if [ -z "$INIT_BIN" ] || [ ! -x "$INIT_BIN" ]; then
  echo "NO_INIT_DB_TOOL: mariadb-install-db not found; pass --init-db" >&2
  exit 4
fi

mkdir -p "$STATE_DIR"
STATE_DIR=$(cd "$STATE_DIR" && pwd -P)
DATA_DIR="$STATE_DIR/data"
SOCKET="$STATE_DIR/mariadb.sock"
PIDFILE="$STATE_DIR/mariadb.pid"
ERRLOG="$STATE_DIR/mariadb.err"
VERSIONFILE="$STATE_DIR/mariadb.version"
TUNINGFILE="$STATE_DIR/mariadb.tuning"
CLEAN_STOP_FILE="$STATE_DIR/.loa-clean-stop"
INIT_MARKER=".loa-init-complete"
JUST_INITIALIZED=0
TEMP_INIT_DIR=""
SRV_PID=""
START_COMPLETE=0
LOCKFILE="$STATE_DIR/.ensure.lock"
[ ${#SOCKET} -lt 100 ] || { echo "SOCKET_PATH_TOO_LONG: use a shorter --state-dir path" >&2; exit 2; }

if [ -z "$ENGINE_PROBE" ]; then
  ENGINE_PROBE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/db-engine-probe.sh"
fi

if ! command -v flock >/dev/null 2>&1; then
  echo "LOCK_UNAVAILABLE: flock is required" >&2
  exit 4
fi
exec 9>>"$LOCKFILE"
if ! flock -n 9; then
  echo "DB_LOCKED: another ensure/stop operation is active for this state directory" >&2
  exit 7
fi

healthy() {
  "$CLIENT_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root -N -B -e "SELECT 1" >/dev/null 2>&1
}

write_tuning_record() {
  local perf_state="off"
  [ "$PERFORMANCE_SCHEMA" -eq 1 ] && perf_state="on"
  local tmp="$TUNINGFILE.tmp.$$"
  printf 'max_connections=%s\ninnodb_buffer_pool_mb=%s\nkey_buffer_mb=%s\nperformance_schema=%s\n' \
    "$MAX_CONNECTIONS" "$INNODB_BUFFER_POOL_MB" "$KEY_BUFFER_MB" "$perf_state" > "$tmp"
  mv -f "$tmp" "$TUNINGFILE"
}

running_tuning_matches() {
  local expected actual perf_state="OFF"
  [ "$PERFORMANCE_SCHEMA" -eq 1 ] && perf_state="ON"
  expected="$MAX_CONNECTIONS,$((INNODB_BUFFER_POOL_MB * 1024 * 1024)),$((KEY_BUFFER_MB * 1024 * 1024)),$perf_state"
  actual=$("$CLIENT_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root -N -B \
    -e "SELECT CONCAT_WS(',', @@max_connections, @@innodb_buffer_pool_size, @@key_buffer_size, @@performance_schema)" 2>/dev/null) || return 1
  [ "$actual" = "$expected" ]
}

# A live process, including EPERM-owned processes and not-yet-reaped zombies.
pid_alive() {
  local pid="$1"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null && return 0
  [ -d "/proc/$pid" ] && return 0
  return 1
}

# Running (not zombie) process.
pid_running() {
  local pid="$1"
  pid_alive "$pid" || return 1
  if [ -r "/proc/$pid/stat" ]; then
    local data rest state
    data=$(cat "/proc/$pid/stat" 2>/dev/null || true)
    rest=${data##*) }
    state=${rest%% *}
    [ "$state" != "Z" ] || return 1
  fi
  return 0
}

proc_cmdline_args() {
  local pid="$1" arg
  PROC_ARGS=()
  [ -r "/proc/$pid/cmdline" ] || return 1
  while IFS= read -r -d '' arg; do
    PROC_ARGS+=("$arg")
  done < "/proc/$pid/cmdline" 2>/dev/null || true
  [ "${#PROC_ARGS[@]}" -gt 0 ]
}

# Confirm a live pid belongs to this instance's server (guards against PID reuse).
pid_is_our_server() {
  local pid="$1" exe
  [ -n "$pid" ] || return 1
  pid_running "$pid" || return 1
  exe=$(basename "$SERVER_BIN")
  if [ -r "/proc/$pid/cmdline" ]; then
    proc_cmdline_args "$pid" || return 1
    [ "$(basename "${PROC_ARGS[0]}")" = "$exe" ] || return 1
    local arg
    for arg in "${PROC_ARGS[@]:1}"; do
      [ "$arg" = "--datadir=$DATA_DIR" ] && return 0
    done
    return 1
  fi
  local args
  args=$(ps -p "$pid" -o args= 2>/dev/null || true)
  case "$args" in
    *"$(basename "$SERVER_BIN")"*"--datadir=$DATA_DIR"*) return 0 ;;
  esac
  return 1
}

find_datadir_pids() {
  local exe d pid arg found
  exe=$(basename "$SERVER_BIN")
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    pid_running "$pid" || continue
    proc_cmdline_args "$pid" || continue
    [ "$(basename "${PROC_ARGS[0]}")" = "$exe" ] || continue
    found=0
    for arg in "${PROC_ARGS[@]:1}"; do
      if [ "$arg" = "--datadir=$DATA_DIR" ]; then found=1; break; fi
    done
    [ "$found" -eq 1 ] && printf '%s\n' "$pid"
  done
}

# Terminate a server we launched and wait until it is gone before returning.
# Escalates from SIGTERM to SIGKILL after the configured stop timeout.
stop_attempt() {
  local pid="$1"
  local timeout="${2:-$STOP_TIMEOUT}"
  [ -n "$pid" ] || return 0
  pid_running "$pid" || { wait "$pid" 2>/dev/null || true; return 0; }
  kill "$pid" 2>/dev/null || true
  local deadline=$(( $(date +%s) + timeout ))
  while pid_running "$pid" && [ "$(date +%s)" -lt "$deadline" ]; do
    sleep 0.2
  done
  if pid_running "$pid"; then
    echo "STOP_ESCALATE_SIGKILL pid=$pid" >&2
    kill -9 "$pid" 2>/dev/null || true
  fi
  deadline=$(( $(date +%s) + 5 ))
  while pid_running "$pid" && [ "$(date +%s)" -lt "$deadline" ]; do
    sleep 0.1
  done
  wait "$pid" 2>/dev/null || true
  ! pid_running "$pid"
}

write_clean_stop_marker() {
  local tmp="$CLEAN_STOP_FILE.tmp.$$"
  printf 'clean\n' > "$tmp" || return 1
  chmod 600 "$tmp" 2>/dev/null || true
  mv -f "$tmp" "$CLEAN_STOP_FILE"
}

clear_clean_stop_marker() {
  rm -f "$CLEAN_STOP_FILE"
}

cleanup_on_exit() {
  if [ -n "$TEMP_INIT_DIR" ] && [ -d "$TEMP_INIT_DIR" ]; then
    rm -rf "$TEMP_INIT_DIR"
  fi
  if [ -n "$TEMP_BACKUP_DIR" ] && [ -d "$TEMP_BACKUP_DIR" ]; then
    rm -rf "$TEMP_BACKUP_DIR"
  fi
  if [ -n "$TEMP_RESTORE_DIR" ] && [ -d "$TEMP_RESTORE_DIR" ]; then
    rm -rf "$TEMP_RESTORE_DIR"
  fi
  if [ "$START_COMPLETE" -ne 1 ] && [ -n "$SRV_PID" ] && pid_running "$SRV_PID"; then
    stop_attempt "$SRV_PID" "$STOP_TIMEOUT" >/dev/null 2>&1 || true
  fi
}
trap cleanup_on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

version_tuple() {
  local major minor patch extra numeric="${1%%-*}"
  IFS=. read -r major minor patch extra <<< "$numeric"
  [ -n "${major:-}" ] && [ -n "${minor:-}" ] && [ -n "${patch:-}" ] || return 1
  case "${major}:${minor}:${patch}" in
    *[!0-9:]*) return 1 ;;
  esac
  [ -z "${extra:-}" ] || return 1
  printf '%s %s %s\n' "$major" "$minor" "$patch"
}

compare_versions() {
  local a1 a2 a3 b1 b2 b3 ta tb
  ta=$(version_tuple "$1") || return 1
  tb=$(version_tuple "$2") || return 1
  read -r a1 a2 a3 <<< "$ta"
  read -r b1 b2 b3 <<< "$tb"
  if [ "$a1" -ne "$b1" ]; then
    if [ "$a1" -lt "$b1" ]; then echo older; else echo newer; fi
    return 0
  fi
  if [ "$a2" -ne "$b2" ]; then
    if [ "$a2" -lt "$b2" ]; then echo older; else echo newer; fi
    return 0
  fi
  if [ "$a3" -ne "$b3" ]; then
    if [ "$a3" -lt "$b3" ]; then echo older; else echo newer; fi
    return 0
  fi
  echo same
}

validate_stamp_path() {
  local stamp_file="$1" raw probe_out prc=0
  STAMP_VERSION=""
  if [ ! -f "$stamp_file" ] || [ -L "$stamp_file" ]; then
    echo "DB_VERSION_STAMP_MISSING: $stamp_file required for existing data; restore it or reset explicitly" >&2
    return 6
  fi
  raw=$(cat "$stamp_file" 2>/dev/null) || {
    echo "DB_VERSION_STAMP_CORRUPT: unreadable engine version stamp (see $stamp_file)" >&2
    return 6
  }
  case "$raw" in
    *$'\n'*|*$'\r'*|'')
      echo "DB_VERSION_STAMP_CORRUPT: invalid engine version stamp (see $stamp_file)" >&2
      return 6
      ;;
  esac
  if ! [[ "$raw" =~ ^[0-9]+\.[0-9]+\.[0-9]+-MariaDB[^[:cntrl:]]*$ ]]; then
    echo "DB_VERSION_STAMP_CORRUPT: invalid engine version stamp (see $stamp_file)" >&2
    return 6
  fi
  set +e
  probe_out=$(bash "$ENGINE_PROBE" --version "$raw" 2>&1)
  prc=$?
  set -e
  if [ "$prc" -eq 3 ]; then
    echo "DB_VERSION_STAMP_UNSUPPORTED: recorded engine version is outside policy (see $stamp_file)" >&2
    return 6
  fi
  if [ "$prc" -ne 0 ]; then
    echo "DB_VERSION_STAMP_PROBE_FAILED: engine version policy probe failed" >&2
    return 6
  fi
  STAMP_VERSION="$raw"
}

validate_stamp_file() {
  validate_stamp_path "$VERSIONFILE"
}

server_binary_version() {
  local raw
  raw=$("$SERVER_BIN" --version 2>/dev/null) || return 1
  if [[ "$raw" =~ Ver[[:space:]]+([^[:space:]]+) ]]; then
    printf '%s\n' "${BASH_REMATCH[1]}"
    return 0
  fi
  return 1
}

guard_engine_transition() {
  local previous="$1" current="$2" cmp prev_numeric curr_numeric
  cmp=$(compare_versions "$previous" "$current") || {
    echo "DB_ENGINE_VERSION_UNPARSEABLE: stamp=$previous target=$current" >&2
    return 6
  }
  if [ "$cmp" = newer ]; then
    echo "DB_ENGINE_DOWNGRADE: existing data was created by $previous; refusing $current" >&2
    return 6
  fi
  prev_numeric=${previous%%-*}
  curr_numeric=${current%%-*}
  if [ "${prev_numeric%.*}" != "${curr_numeric%.*}" ]; then
    echo "DB_ENGINE_UPGRADE_UNSUPPORTED: existing data is $previous and binary is $current; use an explicit backup/migration workflow" >&2
    return 6
  fi
  if [ "$cmp" = older ]; then
    echo "DB_ENGINE_PATCH_UPGRADE_UNVERIFIED: existing data is $previous and binary is $current" >&2
  fi
  return 0
}

guard_stopped_start() {
  validate_stamp_file || return 6
  local target
  if ! target=$(server_binary_version); then
    echo "DB_ENGINE_VERSION_PROBE_FAILED: cannot determine server binary version for existing data" >&2
    return 6
  fi
  guard_engine_transition "$STAMP_VERSION" "$target"
}

probe_engine() {
  local raw out prc tmp
  if ! raw=$("$CLIENT_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root -N -B -e "SELECT VERSION()" 2>/dev/null); then
    echo "DB_ENGINE_PROBE_FAILED: SELECT VERSION() failed" >&2
    return 4
  fi
  if [ "$JUST_INITIALIZED" -ne 1 ] && [ -f "$DATA_DIR/$INIT_MARKER" ]; then
    validate_stamp_file || return 6
    guard_engine_transition "$STAMP_VERSION" "$raw" || return 6
  fi
  tmp="$VERSIONFILE.tmp.$$"
  printf '%s\n' "$raw" > "$tmp"
  chmod 600 "$tmp" 2>/dev/null || true
  mv -f "$tmp" "$VERSIONFILE"
  set +e
  out=$(bash "$ENGINE_PROBE" --version "$raw" 2>&1)
  prc=$?
  set -e
  [ -n "$out" ] && printf '%s\n' "$out"
  return "$prc"
}

recover_restore_state() {
  local journal="$STATE_DIR/restore.journal"
  local restore_dir="$STATE_DIR/data.restore"
  local pre_dir="$STATE_DIR/data.pre-restore"
  local version_new="$STATE_DIR/mariadb.version.new"
  if [ -f "$journal" ]; then
    if [ "$(sed -n '1p' "$journal" 2>/dev/null || true)" != "phase=swap" ]; then
      echo "DB_RECOVERY_JOURNAL_CORRUPT: invalid restore journal under $STATE_DIR" >&2
      return 5
    fi
    if [ -d "$DATA_DIR" ] && [ ! -e "$restore_dir" ]; then
      if [ -f "$version_new" ]; then
        mv -f "$version_new" "$VERSIONFILE" || {
          echo "DB_RESTORE_RECOVERY_FAILED: cannot publish restored version stamp" >&2
          return 5
        }
      fi
      rm -rf "$pre_dir"
      rm -f "$journal"
      echo "RESTORE_RECOVERY_COMPLETED" >&2
      return 0
    fi
    if [ ! -e "$DATA_DIR" ] && [ -d "$restore_dir" ]; then
      mv "$restore_dir" "$DATA_DIR" || {
        echo "DB_RESTORE_RECOVERY_FAILED: cannot install staged data" >&2
        return 5
      }
      if [ -f "$version_new" ]; then
        mv -f "$version_new" "$VERSIONFILE" || {
          echo "DB_RESTORE_RECOVERY_FAILED: cannot publish restored version stamp" >&2
          return 5
        }
      fi
      rm -rf "$pre_dir"
      rm -f "$journal"
      echo "RESTORE_RECOVERY_COMPLETED" >&2
      return 0
    fi
    if [ ! -e "$DATA_DIR" ] && [ ! -e "$restore_dir" ] && [ -d "$pre_dir" ]; then
      mv "$pre_dir" "$DATA_DIR" || {
        echo "DB_RESTORE_RECOVERY_FAILED: cannot roll back old data" >&2
        return 5
      }
      rm -f "$version_new" "$journal"
      echo "RESTORE_RECOVERY_ROLLED_BACK" >&2
      return 0
    fi
    if [ -d "$DATA_DIR" ] && [ -d "$restore_dir" ] && [ ! -e "$pre_dir" ]; then
      rm -rf "$restore_dir"
      rm -f "$version_new" "$journal"
      echo "RESTORE_RECOVERY_ROLLED_BACK" >&2
      return 0
    fi
    echo "DB_RESTORE_RECOVERY_FAILED: ambiguous restore state under $STATE_DIR" >&2
    return 5
  fi
  if [ -e "$restore_dir" ]; then
    rm -rf "$restore_dir"
  fi
  rm -f "$version_new"
  if [ -e "$pre_dir" ]; then
    echo "DB_RESTORE_RECOVERY_FAILED: stale pre-restore directory without journal" >&2
    return 5
  fi
  return 0
}

clean_stop_for_backup() {
  local stop_pid="" pids deadline
  if healthy; then
    if [ -f "$PIDFILE" ]; then
      stop_pid=$(cat "$PIDFILE" 2>/dev/null || true)
    fi
    if [ -z "$stop_pid" ] || ! pid_is_our_server "$stop_pid"; then
      echo "DB_BACKUP_UNTRACKED_SERVER: healthy server is not tracked by this state directory" >&2
      return 5
    fi
    if [ -z "$ADMIN_BIN" ] || [ ! -x "$ADMIN_BIN" ]; then
      echo "DB_BACKUP_SHUTDOWN_UNAVAILABLE: mariadb-admin required for verified clean shutdown" >&2
      return 5
    fi
    if command -v timeout >/dev/null 2>&1; then
      timeout 5 "$ADMIN_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root shutdown >/dev/null 2>&1 || true
    else
      "$ADMIN_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root shutdown >/dev/null 2>&1 || true
    fi
    deadline=$(( $(date +%s) + STOP_TIMEOUT ))
    while pid_running "$stop_pid" && [ "$(date +%s)" -lt "$deadline" ]; do
      sleep 0.2
    done
    if pid_running "$stop_pid"; then
      echo "DB_BACKUP_SHUTDOWN_TIMEOUT: server pid $stop_pid did not stop cleanly" >&2
      return 5
    fi
    wait "$stop_pid" 2>/dev/null || true
    rm -f "$PIDFILE"
    [ -e "$SOCKET" ] && rm -f "$SOCKET"
    write_clean_stop_marker || {
      echo "DB_BACKUP_MARKER_FAILED: could not record clean shutdown" >&2
      return 5
    }
    echo "DB_STOPPED"
    return 0
  fi
  pids=$(find_datadir_pids || true)
  if [ -n "$pids" ]; then
    echo "DB_BACKUP_SERVER_RUNNING: unresponsive server still owns data dir" >&2
    return 5
  fi
  if [ ! -f "$CLEAN_STOP_FILE" ] || [ -L "$CLEAN_STOP_FILE" ]; then
    echo "DB_BACKUP_UNCLEAN_SHUTDOWN: no verified clean shutdown marker; start and stop cleanly first" >&2
    return 9
  fi
  if [ -f "$PIDFILE" ]; then
    stop_pid=$(cat "$PIDFILE" 2>/dev/null || true)
    if [ -n "$stop_pid" ] && pid_alive "$stop_pid" && ! pid_is_our_server "$stop_pid"; then
      echo "STALE_PIDFILE_FOREIGN_PID $stop_pid: not signaling unrelated process" >&2
    else
      rm -f "$PIDFILE"
    fi
  fi
  [ -S "$SOCKET" ] && rm -f "$SOCKET"
  echo "DB_NOT_RUNNING"
  return 0
}

do_backup() {
  local parent base
  [ -n "$BACKUP_DIR" ] || { echo "BACKUP_DIR_REQUIRED: pass --backup DIR" >&2; return 2; }
  if [ ! -f "$DATA_DIR/$INIT_MARKER" ] || [ -L "$DATA_DIR/$INIT_MARKER" ]; then
    echo "DB_BACKUP_UNINITIALIZED: data dir lacks $INIT_MARKER" >&2
    return 5
  fi
  validate_stamp_file || return 6
  base=$(basename "$BACKUP_DIR")
  case "$base" in
    ''|.|..|*'*'*|*'?'*|*'['*)
      echo "INVALID_BACKUP_DIR: $BACKUP_DIR" >&2
      return 2
      ;;
  esac
  parent=$(dirname "$BACKUP_DIR")
  mkdir -p "$parent" || { echo "DB_BACKUP_DIR_FAILED: cannot create backup parent" >&2; return 5; }
  parent=$(cd "$parent" && pwd -P) || { echo "DB_BACKUP_DIR_FAILED: cannot resolve backup parent" >&2; return 5; }
  BACKUP_DIR="$parent/$base"
  if [ "$BACKUP_DIR" = "$STATE_DIR" ] || [ "$BACKUP_DIR" = "$DATA_DIR" ]; then
    echo "INVALID_BACKUP_DIR: destination must not be the state or data directory" >&2
    return 2
  fi
  case "$BACKUP_DIR" in
    "$DATA_DIR"/*)
      echo "INVALID_BACKUP_DIR: destination must not be inside the data directory" >&2
      return 2
      ;;
  esac
  if [ -e "$BACKUP_DIR" ] || [ -L "$BACKUP_DIR" ]; then
    echo "DB_BACKUP_EXISTS: destination already exists: $BACKUP_DIR" >&2
    return 5
  fi
  clean_stop_for_backup || return $?
  validate_stamp_file || return 6
  if ! command -v sha256sum >/dev/null 2>&1; then
    echo "DB_BACKUP_CHECKSUM_UNAVAILABLE: sha256sum is required for backup manifest" >&2
    return 5
  fi
  if [ -n "$(find "$DATA_DIR" \( -type l -o \( ! -type f ! -type d \) \) -print -quit 2>/dev/null || true)" ]; then
    echo "DB_BACKUP_UNSAFE_ENTRY: data directory contains a symlink or special file" >&2
    return 5
  fi
  TEMP_BACKUP_DIR="$BACKUP_DIR.tmp"
  if [ -e "$TEMP_BACKUP_DIR" ] || [ -L "$TEMP_BACKUP_DIR" ]; then
    rm -rf "$TEMP_BACKUP_DIR"
  fi
  if ! mkdir -p "$TEMP_BACKUP_DIR"; then
    echo "DB_BACKUP_DIR_FAILED: cannot create temporary backup directory" >&2
    return 5
  fi
  if ! cp -a "$DATA_DIR" "$TEMP_BACKUP_DIR/data"; then
    echo "DB_BACKUP_COPY_FAILED: could not copy data directory" >&2
    return 5
  fi
  if ! cp -a "$VERSIONFILE" "$TEMP_BACKUP_DIR/mariadb.version"; then
    echo "DB_BACKUP_COPY_FAILED: could not copy version stamp" >&2
    return 5
  fi
  if ! (cd "$TEMP_BACKUP_DIR" && find data -type f -exec sha256sum {} + > manifest.sha256.tmp && \
      sha256sum mariadb.version >> manifest.sha256.tmp && \
      LC_ALL=C sort -k2 manifest.sha256.tmp > manifest.sha256 && rm -f manifest.sha256.tmp); then
    echo "DB_BACKUP_CHECKSUM_FAILED: could not hash backup data" >&2
    return 5
  fi
  if ! (cd "$TEMP_BACKUP_DIR" && sha256sum -c --quiet manifest.sha256 >/dev/null 2>&1); then
    echo "DB_BACKUP_VERIFY_FAILED: staged backup checksum verification failed" >&2
    return 5
  fi
  if ! printf 'format=loa-db-backup/v1\nengine_version=%s\n' "$STAMP_VERSION" > "$TEMP_BACKUP_DIR/backup.info"; then
    echo "DB_BACKUP_WRITE_FAILED: could not write backup metadata" >&2
    return 5
  fi
  chmod 600 "$TEMP_BACKUP_DIR/backup.info" 2>/dev/null || true
  if ! : > "$TEMP_BACKUP_DIR/backup.complete"; then
    echo "DB_BACKUP_WRITE_FAILED: could not write completion marker" >&2
    return 5
  fi
  sync 2>/dev/null || true
  if ! mv "$TEMP_BACKUP_DIR" "$BACKUP_DIR"; then
    echo "DB_BACKUP_PUBLISH_FAILED: could not publish backup directory" >&2
    return 5
  fi
  sync 2>/dev/null || true
  TEMP_BACKUP_DIR=""
  echo "DB_BACKUP_COMPLETE path=$BACKUP_DIR"
  return 0
}

do_restore() {
  local backup_resolved info_stamp stop_pid pids
  [ -n "$BACKUP_DIR" ] || { echo "BACKUP_DIR_REQUIRED: pass --restore DIR" >&2; return 2; }
  if [ ! -d "$BACKUP_DIR" ] || [ -L "$BACKUP_DIR" ]; then
    echo "DB_RESTORE_BACKUP_MISSING: backup directory not found: $BACKUP_DIR" >&2
    return 5
  fi
  backup_resolved=$(cd "$BACKUP_DIR" && pwd -P) || {
    echo "DB_RESTORE_BACKUP_MISSING: cannot resolve backup directory" >&2
    return 5
  }
  BACKUP_DIR="$backup_resolved"
  case "$BACKUP_DIR" in
    "$DATA_DIR"|"$DATA_DIR"/*)
      echo "INVALID_BACKUP_DIR: restore source must not be inside the data directory" >&2
      return 2
      ;;
  esac
  if [ ! -f "$BACKUP_DIR/backup.complete" ] || [ -L "$BACKUP_DIR/backup.complete" ] || \
      [ ! -f "$BACKUP_DIR/backup.info" ] || [ -L "$BACKUP_DIR/backup.info" ]; then
    echo "DB_RESTORE_BACKUP_INCOMPLETE: backup metadata/completion marker missing" >&2
    return 5
  fi
  if [ ! -f "$BACKUP_DIR/manifest.sha256" ] || [ -L "$BACKUP_DIR/manifest.sha256" ]; then
    echo "DB_RESTORE_BACKUP_CORRUPT: backup checksum manifest missing" >&2
    return 5
  fi
  if [ "$(sed -n '1p' "$BACKUP_DIR/backup.info")" != "format=loa-db-backup/v1" ]; then
    echo "DB_RESTORE_BACKUP_CORRUPT: unsupported or invalid backup format" >&2
    return 5
  fi
  if [ ! -d "$BACKUP_DIR/data" ] || [ -L "$BACKUP_DIR/data" ] || \
      [ ! -f "$BACKUP_DIR/data/$INIT_MARKER" ] || [ -L "$BACKUP_DIR/data/$INIT_MARKER" ]; then
    echo "DB_RESTORE_BACKUP_CORRUPT: backup data directory incomplete" >&2
    return 5
  fi
  validate_stamp_path "$BACKUP_DIR/mariadb.version" || return 6
  info_stamp=$(sed -n 's/^engine_version=//p' "$BACKUP_DIR/backup.info" | sed -n '1p')
  if [ "$info_stamp" != "$STAMP_VERSION" ]; then
    echo "DB_RESTORE_BACKUP_CORRUPT: backup engine stamp mismatch" >&2
    return 5
  fi
  if ! (cd "$BACKUP_DIR" && sha256sum -c --quiet manifest.sha256 >/dev/null 2>&1); then
    echo "DB_RESTORE_BACKUP_CORRUPT: backup checksum verification failed" >&2
    return 5
  fi
  if healthy; then
    echo "DB_RESTORE_SERVER_RUNNING: stop the managed server before restoring" >&2
    return 5
  fi
  pids=$(find_datadir_pids || true)
  if [ -n "$pids" ]; then
    echo "DB_RESTORE_SERVER_RUNNING: a server process still owns the data dir" >&2
    return 5
  fi
  if [ -f "$PIDFILE" ]; then
    stop_pid=$(cat "$PIDFILE" 2>/dev/null || true)
    if [ -n "$stop_pid" ] && pid_alive "$stop_pid" && ! pid_is_our_server "$stop_pid"; then
      echo "STALE_PIDFILE_FOREIGN_PID $stop_pid: not signaling unrelated process" >&2
    else
      rm -f "$PIDFILE"
    fi
  fi
  [ -S "$SOCKET" ] && rm -f "$SOCKET"
  rm -rf "$STATE_DIR/data.restore"
  rm -f "$STATE_DIR/mariadb.version.new" "$STATE_DIR/restore.journal.tmp.$$"
  TEMP_RESTORE_DIR="$STATE_DIR/data.restore"
  if ! cp -a "$BACKUP_DIR/data" "$TEMP_RESTORE_DIR"; then
    echo "DB_RESTORE_COPY_FAILED: could not stage backup data" >&2
    return 5
  fi
  if [ ! -f "$TEMP_RESTORE_DIR/$INIT_MARKER" ] || [ -L "$TEMP_RESTORE_DIR/$INIT_MARKER" ]; then
    echo "DB_RESTORE_COPY_FAILED: staged data lacks $INIT_MARKER" >&2
    return 5
  fi
  if ! cp -a "$BACKUP_DIR/mariadb.version" "$STATE_DIR/mariadb.version.new"; then
    echo "DB_RESTORE_COPY_FAILED: could not stage restored version stamp" >&2
    return 5
  fi
  chmod 600 "$STATE_DIR/mariadb.version.new" 2>/dev/null || true
  sync 2>/dev/null || true
  if ! printf 'phase=swap\n' > "$STATE_DIR/restore.journal.tmp.$$" || \
      ! mv -f "$STATE_DIR/restore.journal.tmp.$$" "$STATE_DIR/restore.journal"; then
    rm -f "$STATE_DIR/restore.journal.tmp.$$"
    echo "DB_RESTORE_JOURNAL_FAILED: could not write restore journal" >&2
    return 5
  fi
  sync 2>/dev/null || true
  TEMP_RESTORE_DIR=""
  if [ -e "$DATA_DIR" ]; then
    if ! mv "$DATA_DIR" "$STATE_DIR/data.pre-restore"; then
      echo "DB_RESTORE_SWAP_FAILED: could not move current data aside" >&2
      return 5
    fi
  fi
  if ! mv "$STATE_DIR/data.restore" "$DATA_DIR"; then
    echo "DB_RESTORE_SWAP_FAILED: could not install restored data" >&2
    return 5
  fi
  if ! mv -f "$STATE_DIR/mariadb.version.new" "$VERSIONFILE"; then
    echo "DB_RESTORE_SWAP_FAILED: could not publish restored version stamp" >&2
    return 5
  fi
  sync 2>/dev/null || true
  rm -rf "$STATE_DIR/data.pre-restore"
  rm -f "$STATE_DIR/restore.journal"
  write_clean_stop_marker || true
  sync 2>/dev/null || true
  echo "DB_RESTORE_COMPLETE path=$BACKUP_DIR"
  return 0
}

recover_restore_state || exit 5

if [ "$ACTION" = stop ]; then
  STOP_PID=""
  STOP_WAS_CLEAN=0
  if [ -f "$PIDFILE" ]; then
    STOP_PID=$(cat "$PIDFILE" 2>/dev/null || true)
  fi
  if [ -n "$STOP_PID" ] && pid_is_our_server "$STOP_PID"; then
    if healthy && [ -n "$ADMIN_BIN" ] && [ -x "$ADMIN_BIN" ]; then
      if command -v timeout >/dev/null 2>&1; then
        timeout 5 "$ADMIN_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root shutdown >/dev/null 2>&1 || true
      else
        "$ADMIN_BIN" --no-defaults --protocol=socket --socket="$SOCKET" -u root shutdown >/dev/null 2>&1 || true
      fi
      STOP_DEADLINE=$(( $(date +%s) + STOP_TIMEOUT ))
      while pid_running "$STOP_PID" && [ "$(date +%s)" -lt "$STOP_DEADLINE" ]; do
        sleep 0.2
      done
      if ! pid_running "$STOP_PID"; then
        STOP_WAS_CLEAN=1
      fi
    fi
    if ! pid_running "$STOP_PID" || stop_attempt "$STOP_PID" "$STOP_TIMEOUT"; then
      wait "$STOP_PID" 2>/dev/null || true
      rm -f "$PIDFILE"
      [ -e "$SOCKET" ] && rm -f "$SOCKET"
      if [ "$STOP_WAS_CLEAN" -eq 1 ]; then
        write_clean_stop_marker || true
      else
        clear_clean_stop_marker
      fi
      echo "DB_STOPPED"
      exit 0
    fi
    echo "DB_STOP_FAILED: pid $STOP_PID did not exit" >&2
    exit 5
  fi
  if healthy; then
    echo "DB_STOP_FAILED: healthy server is not tracked by this state directory" >&2
    exit 5
  fi
  if [ -n "$STOP_PID" ] && pid_alive "$STOP_PID" && ! pid_is_our_server "$STOP_PID"; then
    echo "STALE_PIDFILE_FOREIGN_PID $STOP_PID: not signaling unrelated process" >&2
  fi
  rm -f "$PIDFILE"
  [ -e "$SOCKET" ] && rm -f "$SOCKET"
  echo "DB_NOT_RUNNING"
  exit 0
fi

if [ "$ACTION" = backup ]; then
  do_backup || exit $?
  exit 0
fi

if [ "$ACTION" = restore ]; then
  do_restore || exit $?
  exit 0
fi

if healthy; then
  set +e
  probe_engine
  PROBE_RC=$?
  set -e
  if [ "$PROBE_RC" -ne 0 ]; then
    if [ "$PROBE_RC" -ne 6 ]; then
      echo "DB_ENGINE_UNSUPPORTED: refusing managed server version (see $VERSIONFILE)" >&2
    fi
    exit 6
  fi
  if ! running_tuning_matches; then
    echo "DB_RUNNING_TUNING_MISMATCH: stop the managed server before changing database tuning" >&2
    exit 8
  fi
  clear_clean_stop_marker
  write_tuning_record
  echo "DB_ALREADY_RUNNING"
  exit 0
fi

# Detect and clear stale pid/socket state from an unclean exit.
OLD_PID=""
if [ -f "$PIDFILE" ]; then
  OLD_PID=$(cat "$PIDFILE" 2>/dev/null || true)
  if [ -n "$OLD_PID" ] && pid_is_our_server "$OLD_PID"; then
    echo "STALE_UNHEALTHY_PID $OLD_PID: stopping unresponsive instance" >&2
    stop_attempt "$OLD_PID"
  elif [ -n "$OLD_PID" ] && pid_alive "$OLD_PID"; then
    echo "STALE_PIDFILE_FOREIGN_PID $OLD_PID: not signaling unrelated process" >&2
  else
    echo "STALE_PIDFILE removed"
  fi
  rm -f "$PIDFILE"
fi
if [ -n "$OLD_PID" ] && pid_alive "$OLD_PID" && ! pid_is_our_server "$OLD_PID"; then
  ORPHANS=""
else
  ORPHANS=$(find_datadir_pids || true)
fi
if [ -n "$ORPHANS" ]; then
  for OP in $ORPHANS; do
    echo "ORPHAN_SERVER_PID $OP: stopping unresponsive instance" >&2
    if ! stop_attempt "$OP" "$STOP_TIMEOUT"; then
      echo "DB_ORPHAN_STOP_FAILED: pid $OP did not exit" >&2
      exit 5
    fi
  done
fi
if [ -S "$SOCKET" ] || [ -e "$SOCKET" ]; then
  if [ -n "$OLD_PID" ] && pid_alive "$OLD_PID" && ! pid_is_our_server "$OLD_PID"; then
    echo "SOCKET_IN_USE_BY_FOREIGN_PID: leaving socket in place" >&2
  else
    echo "STALE_SOCKET removed"
    rm -f "$SOCKET"
  fi
fi

# First-run initialization is atomic: init a temp sibling, write completion
# marker, then rename. A non-empty data dir without the marker is refused.
if [ -f "$DATA_DIR/$INIT_MARKER" ]; then
  :
elif [ -e "$DATA_DIR" ] && [ -n "$(ls -A "$DATA_DIR" 2>/dev/null || true)" ]; then
  if [ "$RESET_INCOMPLETE" -ne 1 ]; then
    echo "DB_INIT_INCOMPLETE: data dir lacks $INIT_MARKER; pass --reset-incomplete-init to recreate" >&2
    exit 5
  fi
  echo "RESET_INCOMPLETE_INIT"
  rm -rf "$DATA_DIR"
fi
if [ ! -f "$DATA_DIR/$INIT_MARKER" ]; then
  echo "INIT_DATADIR"
  [ -e "$DATA_DIR" ] && rm -rf "$DATA_DIR"
  for STALE_TMP in "$STATE_DIR"/data.init.*; do
    [ -e "$STALE_TMP" ] && rm -rf "$STALE_TMP"
  done
  TEMP_INIT_DIR="$STATE_DIR/data.init.$$"
  mkdir -p "$TEMP_INIT_DIR"
  if ! "$INIT_BIN" --no-defaults --datadir="$TEMP_INIT_DIR" \
      --auth-root-authentication-method=normal --skip-test-db >/dev/null 2>>"$ERRLOG"; then
    rm -rf "$TEMP_INIT_DIR"
    TEMP_INIT_DIR=""
    echo "DB_INIT_FAILED: see $ERRLOG" >&2
    exit 5
  fi
  : > "$TEMP_INIT_DIR/$INIT_MARKER"
  mv "$TEMP_INIT_DIR" "$DATA_DIR"
  TEMP_INIT_DIR=""
  JUST_INITIALIZED=1
fi

if [ "$JUST_INITIALIZED" -ne 1 ]; then
  guard_stopped_start || exit 6
fi

start_attempt() {
  local perf_schema="OFF"
  [ "$PERFORMANCE_SCHEMA" -eq 1 ] && perf_schema="ON"
  "$SERVER_BIN" --no-defaults --datadir="$DATA_DIR" --socket="$SOCKET" \
    --pid-file="$PIDFILE" --port="$PORT" --bind-address=127.0.0.1 \
    --max-connections="$MAX_CONNECTIONS" \
    --innodb-buffer-pool-size="${INNODB_BUFFER_POOL_MB}M" \
    --key-buffer-size="${KEY_BUFFER_MB}M" \
    --performance-schema="$perf_schema" \
    --skip-name-resolve 9>&- >>"$ERRLOG" 2>&1 &
  SRV_PID=$!
  local deadline=$(( $(date +%s) + TIMEOUT ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if healthy; then return 0; fi
    if ! pid_running "$SRV_PID"; then return 1; fi
    sleep 0.3
  done
  return 1
}

if start_attempt; then
  set +e
  probe_engine
  PROBE_RC=$?
  set -e
  if [ "$PROBE_RC" -ne 0 ]; then
    if [ "$PROBE_RC" -ne 6 ]; then
      echo "DB_ENGINE_UNSUPPORTED: stopping managed server (see $VERSIONFILE)" >&2
    fi
    stop_attempt "$SRV_PID" "$STOP_TIMEOUT"
    rm -f "$PIDFILE" "$SOCKET"
    exit 6
  fi
  START_COMPLETE=1
  clear_clean_stop_marker
  write_tuning_record
  echo "DB_STARTED"
  exit 0
fi

echo "START_ATTEMPT_FAILED: one bounded restart" >&2
stop_attempt "$SRV_PID"
SRV_PID=""
rm -f "$PIDFILE" "$SOCKET"

if start_attempt; then
  set +e
  probe_engine
  PROBE_RC=$?
  set -e
  if [ "$PROBE_RC" -ne 0 ]; then
    if [ "$PROBE_RC" -ne 6 ]; then
      echo "DB_ENGINE_UNSUPPORTED: stopping managed server (see $VERSIONFILE)" >&2
    fi
    stop_attempt "$SRV_PID" "$STOP_TIMEOUT"
    rm -f "$PIDFILE" "$SOCKET"
    exit 6
  fi
  START_COMPLETE=1
  clear_clean_stop_marker
  write_tuning_record
  echo "DB_RESTARTED"
  exit 0
fi

echo "DB_START_FAILED: see $ERRLOG" >&2
stop_attempt "$SRV_PID"
exit 5
