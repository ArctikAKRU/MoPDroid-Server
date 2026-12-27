# Companion Lifecycle, Readiness, and App-to-App Control Contract

This document is the reference contract for the standalone companion server
(Android ARM64 target, Linux x64 test harness). It covers ordered lifecycle
management, the machine-readable readiness gate, and the loopback-only
app-to-app control API used by a game client. The Android side is not
implemented by this document; the reference implementation and synthetic
tests run on Linux only.

## Scope and boundaries

- The companion server remains an optional, independently installable,
  self-contained APK distributed and updated separately from WoWee. No
  client is embedded in the server binary, and clients do not modify
  WoWee or server data directly.
- The control API exposes only `status`, `readiness`, `start`, and `stop`.
  It never exposes SQL, arbitrary commands, account credentials, realm/account
  provisioning, or automatic game login.
- Everything defaults to loopback (`127.0.0.1` or `::1`). Non-loopback bind
  hosts are rejected before listening. There is no remote mode and no browser
  origin support.
- Unknown callers fail closed: unauthenticated requests are rejected, unknown
  routes authenticate before returning 404, and missing/wrong contract versions
  are rejected.
- Linux loopback lifecycle/readiness/control code is reference behavior for
  Android. Actual Android process control, Keystore-backed identity, and
  device runtime verification remain separate acceptance work.

## Reference tools

| Tool | Purpose |
| --- | --- |
| `tools/db-engine-probe.sh` | Classifies the managed DB engine against the MariaDB 11.8 target. |
| `tools/db-ensure-running.sh` | Starts/stops/backs up/restores the disposable or managed database with locking, init marker, version stamp, PID ownership checks, and crash-safe restore journal. |
| `tools/stack_manager.py` | Ordered database/auth/world lifecycle (`start`, `stop`, `status`). |
| `tools/readiness_check.py` | Evaluates the readiness gate and emits `loa-readiness/v1` JSON. |
| `tools/control_server.py` | Loopback HTTP control server implementing contract v1. |
| `tools/game_data_manifest.py` | Creates, verifies, and stages game data referenced by readiness. |

Synthetic verification is in `tests/readiness_check_test.py`,
`tests/stack_lifecycle_check.py`, `tests/control_contract_check.py`,
`tests/db-ensure-running.test.sh`, and the manifest/update/runtime checks
registered in `tests/linux_baseline_check.py`.

## Database engine policy

`tools/db-engine-probe.sh` provides `--version STRING` for unit checks and
`--client BIN` with `--socket PATH` or loopback `--host`/`--port` for live
queries. Exit codes and output markers:

- MariaDB `11.8.x`: exit 0, `DB_ENGINE_SUPPORTED`.
- Other MariaDB `>= 10.4`: exit 0, `DB_ENGINE_SUBSTITUTE` (readiness reports a
  warning, not a failure; this is the local disposable test engine policy).
- Non-MariaDB or older MariaDB: exit 3, `DB_ENGINE_UNSUPPORTED` (fail closed).
- Probe/connection failure: exit 4, `DB_ENGINE_PROBE_FAILED`.

`tools/db-ensure-running.sh` records the observed version atomically in
`$STATE_DIR/mariadb.version`. For an existing initialized data directory it
fails closed before starting or accepting a healthy server when the stamp is
missing, corrupt, or outside engine policy (`DB_VERSION_STAMP_MISSING`,
`DB_VERSION_STAMP_CORRUPT`, `DB_VERSION_STAMP_UNSUPPORTED`, exit 6), when the
server binary is older than the recorded data version
(`DB_ENGINE_DOWNGRADE`, exit 6), or when the MariaDB major/minor series changes
(`DB_ENGINE_UPGRADE_UNSUPPORTED`, exit 6). A same-series newer patch emits
`DB_ENGINE_PATCH_UPGRADE_UNVERIFIED` as a warning. It uses an exclusive
non-blocking `flock` on
`$STATE_DIR/.ensure.lock` (`DB_LOCKED`, exit 7), reclaims locks after process
death, and serializes concurrent launches. Database initialization writes to
`data.init.<pid>` and atomically publishes the data directory plus a
`.loa-init-complete` marker. Non-empty data without that marker fails with
`DB_INIT_INCOMPLETE` (exit 5) unless `--reset-incomplete-init` is explicitly
supplied. PID ownership is checked against the expected server executable,
data directory, and live non-zombie process identity; foreign processes are
never signaled. Graceful `--stop` uses `mariadb-admin shutdown` when available,
waits with `--stop-timeout`, escalates SIGTERM to SIGKILL, and is idempotent.

`--stop` writes `$STATE_DIR/.loa-clean-stop` only when `mariadb-admin`
shutdown completes gracefully before escalation; starts and running-server
detection clear it. `--backup DIR` requires an initialized data directory,
performs a verified clean shutdown through `mariadb-admin` when the managed
server is running (timeout fails closed instead of escalating to SIGKILL),
and requires the clean-stop marker when the server was already stopped
(`DB_BACKUP_UNCLEAN_SHUTDOWN`, exit 9). It rejects symlinks/special files
(`DB_BACKUP_UNSAFE_ENTRY`), copies the data directory and version stamp to a
sibling `DIR.tmp`, writes and verifies `manifest.sha256` over data and stamp
(`DB_BACKUP_VERIFY_FAILED` on mismatch), writes `backup.info`
(`format=loa-db-backup/v1`, `engine_version=...`) and `backup.complete`, then
atomically publishes `DIR` with a rename. Existing destinations, destinations
inside the data directory, incomplete data, and invalid stamps fail closed
(`DB_BACKUP_*`, `INVALID_BACKUP_DIR`). A killed or failed backup never
publishes a complete destination; retrying the same destination removes its
stale `.tmp` sibling.

`--restore DIR` requires a stopped managed server, validates the backup
completion marker, metadata format, checksum manifest, engine stamp match,
and data init marker, then stages the data and version stamp before writing
an exclusive `restore.journal` (`phase=swap`). It swaps the old data to
`data.pre-restore`, installs the restored data, publishes the version stamp,
and removes the rollback copy. A crash during the swap is recovered on the
next helper invocation (`RESTORE_RECOVERY_COMPLETED` or
`RESTORE_RECOVERY_ROLLED_BACK`); corrupt or ambiguous journal state fails
closed (`DB_RECOVERY_JOURNAL_CORRUPT`, `DB_RESTORE_RECOVERY_FAILED`). Restore
refuses a healthy or still-running server (`DB_RESTORE_SERVER_RUNNING`).
Backup/restore remain owner-local management operations, not control API
endpoints. Best-effort `sync` calls bracket publish/swap steps, but shell
cannot fsync directories; full power-loss durability and free-space preflight
remain Android/native follow-up gaps.

## Ordered lifecycle manager

`tools/stack_manager.py --config <stack-config.json> start|stop|status`
reads owner-controlled JSON (`loa-stack-config/v1`); the management API never
accepts command or SQL configuration. Example:

```json
{
  "schema": "loa-stack-config/v1",
  "state_dir": "<runtime-state-dir>",
  "shutdown_timeout_seconds": 15,
  "startup_timeout_seconds": 60,
  "idle_timeout_seconds": 0,
  "database": {
    "state_dir": "<database-state-dir>",
    "port": 3306,
    "timeout": 60,
    "stop_timeout": 30,
    "max_connections": 64,
    "innodb_buffer_pool_mb": 128,
    "key_buffer_mb": 8,
    "performance_schema": false
  },
  "services": [
    {
      "name": "auth",
      "binary": "<authserver-binary>",
      "args": ["-c", "<authserver.conf>"],
      "pid_file": "<auth.pid>",
      "ready": {
        "tcp_host": "127.0.0.1",
        "tcp_port": 3724,
        "log_file": "<state-dir>/logs/auth.log",
        "log_contains": "Authserver listening"
      }
    },
    {
      "name": "world",
      "binary": "<worldserver-binary>",
      "args": ["-c", "<worldserver.conf>"],
      "pid_file": "<world.pid>",
      "ready": {
        "tcp_host": "127.0.0.1",
        "tcp_port": 8085,
        "log_file": "<state-dir>/logs/world.log",
        "log_contains": "World initialized"
      }
    }
  ]
}
```

Required fields are `state_dir` and `database`; `services` defaults to an
empty list. `database` requires `state_dir`, `port` (1..65535), `timeout`
(>=1), and `stop_timeout` (>=1); optional `script`, `server`, `client`, and
`init_db` override the default `tools/db-ensure-running.sh` and binaries.
Optional bounded tuning fields are `max_connections` (1..512, default 64),
`innodb_buffer_pool_mb` (16..2048, default 128), `key_buffer_mb` (1..512,
default 8), and `performance_schema` (boolean, default false). They are passed
as explicit MariaDB startup options, recorded in `$state_dir/mariadb.tuning`,
and never accepted from the control API. Re-running start for an already
running database with different tuning fails with `DB_RUNNING_TUNING_MISMATCH`
(exit 8) until the managed database is stopped and restarted; idempotent
re-runs with matching tuning return `DB_ALREADY_RUNNING`.
Services are started in listed order and stopped in reverse order, then the
database is stopped. Service names are `[a-z][a-z0-9_]{0,31}` and unique.
Each service requires `binary`; `args` is a string list; optional `cwd`,
`pid_file`, `log_file`, `startup_timeout_seconds`, and
`stop_timeout_seconds` are supported. Readiness can require a loopback TCP
`ready.tcp_port` (with optional `ready.tcp_host`, default `127.0.0.1`),
`ready.log_file`/`ready.log_contains`, and matching `pid_file`; a service with
no readiness criteria is ready once it stays alive to the first check.

Lifecycle guarantees:

- Mutating operations hold an exclusive non-blocking `flock` on
  `$state_dir/.stack.lock` (`STACK_LOCKED`, exit 7); stale locks are reclaimed
  by the kernel when the holder dies. State is atomically published to mode
  600 `$state_dir/stack-state.json`.
- Start starts the database first, then services in order, waiting for each
  readiness predicate. Any failure stops already-started services and the
  database, records `degraded` plus `last_error`, and returns failure.
- Stop stops services in reverse order with SIGTERM to the process group,
  waits, escalates to SIGKILL after the timeout, verifies loopback ports are
  closed, removes matching PID files, then stops the database. Repeating stop
  is idempotent.
- Status reconciles recorded PIDs and process start times (including zombie
  handling) and reports `degraded` when a previously running service is gone.
- `idle_timeout_seconds` is 0 (disabled) by default; a positive value lets the
  control server stop a running stack after inactivity when no operation is
  active.

## Readiness gate

`tools/readiness_check.py --config <readiness-config.json>` emits
`loa-readiness/v1` JSON with one result per item (`pass`, `warn`, or `fail`)
and exits 0 when ready (no `fail`; `warn` allowed), 1 when any item fails, and
2 on configuration error. Items:

- `database_reachable`: loopback/socket SQL `SELECT 1`.
- `database_engine`: engine probe policy above; substitute MariaDB is `warn`.
- `schema_current`: configured databases exist; databases with update tracking
  enabled contain `updates` and `updates_include`; every update file reachable
  from safe `updates_include` paths is already recorded. Pending updates,
  missing tables/databases, duplicate names, escaping update paths, and
  applied numeric update versions newer than the available source fail
  closed (`SCHEMA_NEWER_THAN_BINARY`). Archived older rows and non-numeric
  custom names are ignored for the newer-schema comparison. Set
  `"updates": false` on a database entry to check existence only.
- `manifest_complete`: `game_data_manifest.py verify` (marker and terrain
  coverage sidecar required by default; set `require_marker` or
  `require_terrain_coverage` false only for explicit owner legacy checks).
- `no_placeholder_tiles`: rejects missing/empty maps roots, symlinks, zero-byte
  map tiles, and the labeled 256-byte all-zero placeholder.
- `mmap_coverage`: `maps/*.map`, `mmaps/*.mmtile`, and `vmaps/*.vmtile` tile
  sets must be identical and nonempty with valid names and nonzero regular
  files; any missing, extra, zero-size, symlinked, or unparsed tile fails.
- `loopback_only_ports`: every configured port host must be a loopback IP
  literal, no non-loopback listener for that port may appear in
  `/proc/net/tcp*`, and each port must be either listening (verify connect) or
  bindable on loopback depending on `listening: true|false|"auto"`. `auto`
  infers listening by connecting, making the gate usable while stopped.
  In the Android app the owner can choose one private address of the phone
  instead of loopback. The item then demands exactly that address for both
  game ports, and its passing detail ends in `scope=local_network`. The control
  endpoint itself stays on loopback in any case.

Configuration outline:

```json
{
  "source_dir": "<server-source-checkout>",
  "playerbots_dir": "<server-source-checkout>/modules/mod_playerbots",
  "data_dir": "<staged-data-root>",
  "manifest": {
    "manifest": "<manifest.json>",
    "root": "<staged-data-root>",
    "require_marker": true,
    "require_terrain_coverage": true
  },
  "db": {
    "client": "<mariadb-client>",
    "socket": "<mysql.sock>",
    "databases": {
      "auth": {"name": "auth", "updates": true},
      "characters": {"name": "characters", "updates": true},
      "world": {"name": "world", "updates": false},
      "playerbots": {"name": "playerbots", "updates": true}
    }
  },
  "ports": [
    {"name": "auth", "host": "127.0.0.1", "port": 3724, "listening": "auto"},
    {"name": "world", "host": "127.0.0.1", "port": 8085, "listening": "auto"}
  ]
}
```

`db.host`/`db.port` can be used instead of `db.socket`, but the host must be a
loopback IP. Database names must match `[A-Za-z0-9_]{1,64}`. The control server
adds one `<service>_service` item per configured lifecycle service when
serving `/v1/readiness`, based on live stack status and readiness.

## Control API (contract v1)

Start the reference server:

```sh
python3 tools/control_server.py serve \
  --stack-config <stack-config.json> \
  --readiness-config <readiness-config.json> \
  --control-dir <control-state-dir> \
  --host 127.0.0.1 --port 49152 \
  --readiness-cache-seconds 10 \
  --idle-timeout-seconds 0
```

The server refuses non-loopback hosts, requires the control directory to be
an owner-owned real directory (mode 0700, symlinks rejected), writes
`endpoint.json` (host, port, PID, contract version) into the private control
directory with atomic replace plus directory fsync, removes its own endpoint
on clean shutdown, and logs redacted request metadata (`request id`, method,
path, status, client id) without bodies, tokens, pairing codes, or
credentials. Control-state lock waits are bounded and fail with retryable 503
`CONTROL_BUSY`.

### Pairing and authorization

Explicit secure pairing is the v1 access policy. An owner creates a
short-lived, one-time pairing code locally:

```sh
python3 tools/control_server.py pair \
  --control-dir <control-state-dir> --scope control --label game-client --ttl 120
```

The code is printed once, expires after 10..600 seconds, is stored only as a
SHA-256 hash, and failed pair attempts are rate limited (5 per 60 seconds,
HTTP 429 with `Retry-After`). Failure timestamps are persisted in the private
control directory so a restart does not reset the window. The client
exchanges it with:

```http
POST /v1/pair
X-LoA-Contract-Version: 1
Content-Type: application/json

{"code":"AAAAAAAA","client_label":"game-client"}
```

The response returns `client_id`, `token`, and `scopes` once. `scope=control`
grants `["read","control"]`; `scope=read` grants `["read"]`. Tokens are random
and stored only as hashes in mode-600 state under a mode-700 control
directory. Clients must keep tokens in OS-protected storage and never log
them. `revoke --control-dir <dir> --client-id <id>` removes a client; later
requests fail with 401.

For Android, the server APK must verify the caller through an explicit secure
pairing/consent flow or a verified app signing identity, with tokens kept in
Android Keystore/encrypted storage and never registered by a catch-all intent.
Package name is not identity: signing-identity checks must compare the
installed caller package's signing certificate against the pinned companion
certificate digest (or require an out-of-band one-time code displayed by the
companion during owner pairing), reject debug/unknown/revoked identities, and
fail closed. Pairing codes expire quickly, are single-use, and are never shown
in logs or notifications. The control listener remains an app-private/loopback
transport (HTTP on loopback or equivalent secured local transport) and must not
be exposed through exported components or catch-all intents. The Android app
must also respect foreground-service start restrictions and first-run consent:
`start` never bypasses first-run game-data/DB setup, migration policy, or the
manual login boundary. The final application ID and signing identity must be
fixed and documented before distribution. The Linux pairing flow above is the
reference behavior for tests, not a claim that Android signing verification is
complete; a host-verification APK with an ephemeral key has been assembled and
verified, but production signing/identity and device installation are not
complete.

### Transport rules

- Bind only loopback IP addresses. All requests require a single `Host` header
  containing a loopback IP literal and the bound port, plus a single
  `X-LoA-Contract-Version: 1` header; invalid Host returns 400
  `INVALID_HOST`, missing version returns 400 `CONTRACT_VERSION_REQUIRED`,
  wrong version returns 426 `UNSUPPORTED_CONTRACT_VERSION` with the supported
  version header, and duplicate headers return 400 `INVALID_REQUEST`.
- Requests with an `Origin` header (including an empty value) are rejected
  (403 `FORBIDDEN_ORIGIN`). Query strings/fragments are rejected
  (`INVALID_REQUEST`).
- Authenticated routes require an Authorization header carrying a Bearer token;
  unpaired or revoked tokens return 401. Unknown routes authenticate first and then return 404 `NOT_FOUND`.
- Request bodies must be JSON objects, at most 4096 bytes; chunked encoding,
  non-JSON content types, malformed JSON, unknown fields, and oversized bodies
  are rejected (`415`, `413`, `400`).
- Error bodies have `contract_version`, `error.code`, `error.message`,
  `error.retryable`, and `error.request_id`. Mutating operations are safe to
  retry when `retryable` is true or with the same idempotency key.

### Endpoints

| Method | Path | Scope | Request | Success response |
| --- | --- | --- | --- | --- |
| POST | `/v1/pair` | none (one-time code) | JSON `{code, client_label}` | 200 `{contract_version, client_id, token, scopes}` |
| GET | `/v1/status` | `read` | empty | 200 state summary |
| GET | `/v1/readiness` | `read` | empty | 200 readiness result plus `contract_version` |
| POST | `/v1/start` | `control` | `Idempotency-Key` header; empty/`{}` body | 202 accepted operation or 200 already running |
| POST | `/v1/stop` | `control` | `Idempotency-Key` header; optional `{timeout_seconds}` 1..120 | 202 accepted operation or 200 already stopped |

`GET /v1/status` returns `state` (`stopped`, `starting`, `running`,
`stopping`, `degraded`; database/service entries may also report `unverified`
or `unknown`), database/service summaries, the current/last
operation, `last_error`, idle/shutdown timeout settings, and the last cached
readiness summary. Mutating calls require `Idempotency-Key` matching
`[A-Za-z0-9._:-]{1,128}`; responses are cached in memory per
client/path/key for 600 seconds so replay returns the same status/body.
Reusing a key with a different request (for example a different stop
`timeout_seconds`) returns 409 `IDEMPOTENCY_CONFLICT`; the cache is not
persisted across server restarts. Cached readiness is invalidated whenever a
lifecycle operation finishes or the observed stack state changes. Only one lifecycle operation
may run at a time; conflicts return 409 `OPERATION_BUSY` with
`retryable: true` and `Retry-After: 2`. Accepted operations run in the
background; poll `status.operation` or `GET /v1/readiness` until ready.
Starting an already running stack or stopping a stopped stack returns 200 with
`accepted: false` and `operation_id: null`.

### Native companion control implementation

`contrib/android/companion/companion_control.cpp` implements the same v1 HTTP
contract for the Android payload (staged as `lib/arm64-v8a/libcompanion_control.so`)
without a Python runtime. Its CLI mirrors the reference tool:
`pair --control-dir DIR [--scope control|read] [--label NAME] [--ttl SECONDS]`,
`revoke --control-dir DIR --client-id ID`, and
`serve --control-dir DIR --backend-helper ABS_PATH [--host 127.0.0.1|::1]
[--port N] [--readiness-cache-seconds N] [--idle-timeout-seconds N]
[--shutdown-timeout N]`. It uses the same state filenames (`endpoint.json`,
`pairings.json`, `clients.json`, `pair-failures.json`, `control.log`), mode-600
hashed storage under a mode-700 owner-owned non-symlink directory, loopback
bind validation, Host/Origin/version/scope checks, idempotency, single-flight
lifecycle operations, readiness cache invalidation, idle shutdown, and redacted
logs as the reference server.

The control server does not embed MariaDB/auth/world management. It launches an
absolute-path backend helper by direct `exec` with no shell, stdin on
`/dev/null`, captured stdout/stderr, a new process group, a parent-death signal,
and bounded waits; it kills the helper group on timeout or server shutdown. The
helper protocol is:

| Command argv | Required result |
| --- | --- |
| `status` | Exit 0 with one JSON object: `state` (`stopped`, `starting`, `running`, `stopping`, or `degraded`), `database.state`, `services` array of `{name, state, ready}` (`auth`, `world`; service/database states may be `unverified` or `unknown`), `last_error`, optional positive `shutdown_timeout_seconds`, and reconciliation metadata: `identity` (`verified`, `missing`, `malformed`, `dead`, `mismatch`, `zombie`, `unreadable`, `stopped`, `none`), `identity_verified`, `recovery_safe`, `failure_class` (`none`, `service`, `identity_lost`, `identity_unverified`, `telemetry_stale`), `telemetry` `{state, heartbeat_age_seconds}`, `session_id`, and timestamped `last_good`. |
| `readiness` | Exit 0 with one JSON object containing `items` array of `{id, status, code, detail?}`; `status` is `pass`, `warn`, or `fail`. The control server appends `auth_service`/`world_service` items from `status` and computes `counts`, `ready`, and `checked_at`. |
| `start` | Exit 0 only after the stack is running (or return nonzero with a stderr line `CODE=UPPERCASE_CODE`). It must keep any daemonized runtime alive after the helper exits. |
| `stop [timeout|default]` | Exit 0 after ordered stop, or nonzero with `CODE=...` in stderr. A numeric timeout is 1..120 seconds; `default` uses the stack's configured timeout. |

`doc/ANDROID_COMPANION.md` describes how the helper wraps the native runtime, readiness, data, and DB helpers.

### Native backend-helper adapter

`contrib/android/companion/companion_backend.cpp` implements this fixed helper
protocol without a Python runtime (staged as
`lib/arm64-v8a/libcompanion_backend.so`). It reads a single absolute,
non-symlink, owner-owned mode-0600 configuration file from the
`COMPANION_BACKEND_CONFIG` environment variable with format
`loa-backend-config/v1`; its parent directory must be owner-owned and not
group- or world-writable (`CONFIG_PERMISSIONS` / `CONFIG_DIR_PERMISSIONS`).
The configuration contains the absolute paths to `runtime`, `config_dir`, `db_data_dir`,
`run_dir`, `log_dir`, `game_data_dir`, `game_manifest`, `socket`, `mariadbd`,
`authserver`, `worldserver`, `mariadb_cli`, `source_dir`, optional
`playerbots_dir` (default `source_dir/modules/mod_playerbots`), optional
`power_state_file`/`activity_file` under `run_dir`, loopback `auth_port` and
`world_port`, and the runtime timeout/restart/idle/battery policy settings.
No credentials are stored in this file; database credentials are read from the
owner-owned, non-symlink, mode-0600 `config_dir/db-credentials` file and passed
to the SQL client through a temporary mode-0600 defaults file under `run_dir`
that is unlinked after use and stale `.readiness-cnf.*` files from dead helper
processes are swept on the next readiness query. The keeper log
`log_dir/companion_runtime.out` is owner-owned, non-symlink, mode-0600, rotated
to `companion_runtime.out.1` when it reaches 1 MiB on the next start, and capped
at 1 MiB while running. The configured start budget
(`startup_timeout * (restart_attempts + 1) + restart_backoff * restart_attempts`)
is capped at 3270 seconds so the helper deadline remains strictly below the
control server's one-hour lifecycle wait.

- `status` reconciles `run_dir/runtime.state` with the live supervisor
  identity (PID plus `/proc/<pid>/stat` start ticks, classified without
  treating unreadable/missing evidence as a dead process), maps DB/auth/world
  states to the contract JSON, preserves timestamped `last_good` observations,
  and separates verified service failure (`failure_class=service`,
  `recovery_safe=true`), lost supervisor identity (`SUPERVISOR_IDENTITY_DEAD`,
  `MISMATCH`, `ZOMBIE`; `recovery_safe=true` without signaling reused PIDs),
  unverified identity (`SUPERVISOR_IDENTITY_MISSING`, `MALFORMED`,
  `UNREADABLE`; `recovery_safe=false`, never restarted or reported as merely
  not running), and stale runtime heartbeat telemetry
  (`RUNTIME_TELEMETRY_STALE`; `recovery_safe=false`). `start` fails closed for
  unverified identity and stale telemetry; `stop` never converts unverified
  identity into `NOT_RUNNING`.
- `readiness` emits the native items `database_reachable`, `database_engine`,
  `schema_current`, `manifest_complete`, `no_placeholder_tiles`,
  `mmap_coverage`, and `loopback_only_ports` with the same item codes and
  fail-closed behavior as `tools/readiness_check.py`, using
  `companion_game_data::verify_game_data_dir(..., require_marker=true,
  reject_placeholders=true, require_terrain_coverage=true)` and direct
  `/proc/net/tcp*` loopback-listener checks; unreadable socket tables fail
  closed with `SOCKET_TABLE_UNREADABLE` rather than an empty-table pass.
- `start` takes a nonblocking `run_dir/.backend.lock` (`START_BUSY` on
  contention), is idempotent when already running and ready, waits for an
  in-progress `starting` runtime, and otherwise forks a keeper that initially
  shares the helper process group so a control-side shutdown during startup
  also terminates the pending start. The keeper launches `companion_runtime run`
  with the configured absolute paths, logs runtime output to mode-0600
  `log_dir/companion_runtime.out`, detaches into its own session immediately
  before forwarding `READY` after `COMPANION_RUNTIME_READY`, and returns
  premature exit codes as `CODE=<code>` (including `RUNTIME_EXEC_FAILED` for
  exit 127). After `READY`, the helper re-reads `runtime.state` and requires a
  live running supervisor with both services ready (`RUNTIME_DEGRADED` and
  keeper/runtime cleanup otherwise). Helper timeouts terminate the
  keeper/runtime and report `START_TIMEOUT`.
- `stop [timeout|default]` validates a numeric timeout in 1..120, invokes
  `companion_runtime stop` for the configured `run_dir`, is idempotent when
  already stopped, and propagates the runtime error code.

The control server strictly validates helper `status`/`readiness` JSON
(allowed states and service set, boolean ready flags, known item ids/codes,
no duplicate or reserved ids, bounded stdout/stderr) and fails closed with
`degraded`/`BACKEND_STATUS_FAILED`/`BACKEND_STATUS_INVALID` or a
`backend_status`/`configuration` readiness failure when the helper output is
invalid. Lifecycle failures accept uppercase `CODE=...` lines and otherwise
report `LIFECYCLE_FAILED`.

`tests/companion_control_check.py` exercises the native control core on Linux
with a synthetic helper (`COMPANION_CONTROL_CHECK_PASS`).
`tests/companion_backend_check.py` compiles the native adapter and runtime and
drives a real Linux MariaDB 11.8.10 stack plus synthetic auth/world services
through status, readiness, start/stop idempotency, pending/newer/unsafe update
rejection, placeholder/tile fail-closed checks, lock and port conflicts,
failure propagation, config permission/directory checks, stale defaults-file
sweep, credential mode/symlink/owner enforcement, log rotation/cap, post-READY
state verification, and unreadable socket-table fail-closed behavior
(`COMPANION_BACKEND_CHECK_PASS`, host-only).
`tests/companion_control_integration_check.py` runs the real native control
server against the real native backend adapter, MariaDB 11.8.10, runtime
supervisor, and synthetic auth/world services over loopback HTTP, covering
stopped/running status and readiness, start/stop/replay, pending-update
fail-closed and recovery, error-code propagation, control-server kill while
the runtime survives and reconnect via a restarted server, and secret/log
hygiene (`COMPANION_CONTROL_INTEGRATION_CHECK_PASS`, host-only). The NDK ARM64 builds
are checked for PIE/16 KiB LOAD alignment/static libc++/no unresolved symbols
(cross-build only; not on-device evidence), and the native control server plus
backend adapter are not yet integrated into an APK or device flow.

## Client handover flow: first run, offline startup, readiness

The companion is an independent app with its own installation, signing
identity, release cadence, data staging, database, and updates. A client must
not bundle it, install it silently, start it through unsupported intents or
shell/root mechanisms, or write directly into its private data directories.
The client offers online play independently and treats the companion as an
optional offline backend.

### First-run choice and missing-companion handling

1. On first run, let the owner choose online play or offline companion play.
   Online play must not require the companion to be installed or running.
2. When offline play is chosen, first check for an approved companion
   installation/pairing handover. If the companion is missing, show
   "companion not installed" with owner-controlled installation instructions
   and a retry action; do not fall back to bundled server assets or pretend
   offline is ready.
3. Ask the owner to pair explicitly through the approved Android pairing path
   before any control call. Record the paired `client_id` and token using
   OS-protected storage. If setup, imports, or migrations are incomplete, show
   "companion setup required" with the readiness failure codes; do not ask for
   game credentials as a substitute.
4. Send the contract version header on every request. Treat 401/403/404 as
   terminal authorization failures requiring owner action; do not probe routes
   or retry pairing codes aggressively.

### Offline start and confirmed readiness

1. Offline play may start the companion automatically after explicit owner
   consent and successful pairing. Use one stable idempotency key per start
   intent and reuse it on retries. Start returns 202 while the operation is
   pending; a running/stopped no-op returns 200 with `accepted: false`.
2. Poll `GET /v1/status` and `GET /v1/readiness` with bounded backoff. Respect
   `retryable`, `Retry-After`, `409 OPERATION_BUSY`, and contract errors. Do
   not declare the companion ready from a process-start response alone.
3. Declare offline readiness only when `GET /v1/readiness` returns
   `ready: true`, all required items have no `fail`, and the status/readiness
   operation is no longer pending. This includes data manifest and mmap
   coverage, database reachability/engine policy, current schema and applied
   migrations, loopback-only listener checks, and both auth/world service
   readiness items. `warn` may be shown to the owner but does not replace a
   failing service or data check.
4. If startup fails, becomes `degraded`, or does not become ready within a
   bounded client timeout, stop waiting, show `last_error` and the failed
   readiness items, and offer retry/stop/diagnostics. Never bypass readiness
   by launching the client login flow against a half-started stack.

### Manual login boundary

After confirmed readiness, the client may show its normal login UI. The owner
enters username and password manually and selects a character manually. Never
auto-login, prefill or persist game passwords, create accounts, or send
username/password/character credentials through any control endpoint, status
field, URL, or log. A paired control client is authorized only for status,
readiness, and lifecycle operations. The owner remains responsible for
revoking pairing and stopping the companion when desired.

### Failure handover matrix

| Condition | Client behavior |
| --- | --- |
| Companion missing or not installed | Show setup/install guidance; keep online path available; do not start. |
| Not paired, revoked, or signature mismatch | Require owner pairing/approval; stop control calls; never retry pairing codes aggressively. |
| `426 UNSUPPORTED_CONTRACT_VERSION` | Show incompatible-client/companion message and update instructions; do not downgrade checks. |
| Setup/data/migration readiness failure | Show `GET /v1/readiness` failure codes; direct owner to companion setup; do not enter login. |
| `409 OPERATION_BUSY` or start still pending | Retry with backoff and same idempotency key; show progress; respect `Retry-After`. |
| Start failed, `degraded`, or readiness timeout | Show `last_error` and diagnostics request/operation IDs; offer safe retry or stop. |
| Token/transport loss | Re-check status/readiness after reconnection; do not assume ready or auto-login. |

### Security and evidence invariants

1. Never log tokens, pairing codes, game passwords, or other secrets. Revoke
   clients when pairing is removed. Clients must not modify WoWee, bypass
   signing/package identity checks, or weaken loopback/app-private isolation.
2. Keep the client tied to the companion's verified signing identity where
   Android supports it; any Binder/Keystore transport must preserve the same
   bearer scopes, version checks, idempotency, and fail-closed errors defined
   here.
3. Integration evidence must demonstrate the first-run choice, missing-
   companion/setup failure, paired automatic offline start, readiness wait,
   manual login boundary, and failure recovery without claiming Android runtime
   readiness from Linux-only or cross-build evidence.

## Known limitations and Android follow-up

- No Android SDK, APK packaging path, or Android device/emulator is available
  here, so no Android runtime or signed-APK claim is made. The native control
  server and native backend-helper adapter exist and pass Linux host contract
  tests with a synthetic helper and a real Linux MariaDB stack; Android pairing
  UI, Keystore token storage, foreground-service wiring, APK packaging, and
  on-device control evidence remain outstanding. Approved staged
  payload layout, loopback/socket-only config templates, and Linux 11.8.10
  bootstrap/post-init SQL checks are recorded in `doc/ANDROID_MARIADB_BUILD.md`
  and `doc/ANDROID_COMPANION.md`; these are not on-device evidence. The Android
  app still needs an owner-facing pairing UI, Keystore-backed token storage,
  app signing/package verification, native foreground-service/process lifecycle
  integration, and battery/idle policy verification. The first-run online/
  offline handover, missing-companion/setup states, automatic offline start
  with readiness polling, and manual-login boundary above are contract
  requirements not yet implemented or device-verified on Android.
- The Linux reference control server uses loopback HTTP with bearer tokens;
  Android may add Binder/signature checks or an equivalent local transport but
  must preserve the same fail-closed, loopback/app-private, scoped, idempotent
  behavior, Keystore-backed token storage, pinned signing-identity or explicit
  one-time pairing, and foreground-start/first-run consent rules.
- The control server does not expose arbitrary configuration; owner config is
  supplied locally when the companion starts.
- `loopback_only_ports` reads Linux `/proc/net/tcp*`; the Android port must
  verify listener scoping through Android APIs or equivalent device evidence
  and keep the same fail-closed readiness semantics.
- The auth/world updater checks cover explicit newer-schema refusal and
  SIGKILL during an update followed by clean reapplication. Crash-time cleanup
  removes own-owned stale `tc-db-update-*` temporary directories while
  preserving live and recent legacy directories.
- Linux MariaDB tuning defaults and validation are exercised by
  `tests/db-ensure-running.test.sh` and `tests/stack_lifecycle_check.py`;
  representative playerbot workload memory/CPU measurements and Android
  device tuning evidence remain outstanding.
