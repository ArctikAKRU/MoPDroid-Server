# MoPDroid Server: Standalone Android ARM64 Companion

> **Beta evidence update, December 27, 2026.** The [release record](../release/README.md)
> supersedes earlier test-status statements below. On a RedMagic 11 Pro, the owner
> verified import, in-game login and export on the signed `acd43ad` build.
> Earlier physical runs covered native extraction and database setup, with an
> overnight session near 2.3 GB and 34 °C with active cooling and 50 configured
> bots. The approximate extraction planning time was 3½ hours. Earlier
> test results below describe the individual components at the time of testing.

MoPDroid Server 0.1.0 Beta (until December 2026: WoWee Server) is an optional,
independently installable and separately updated native Android ARM64 companion
APK. It is never bundled into WoWee and does not require Termux, Debian, PRoot,
Wine, Box64, root, KSWEB, or an external database application. WoWee (the client,
a separate project) chooses online or offline play and can ask a paired
companion to start; all game login remains manual in the client.

## Historical status and evidence boundary

Completed locally and reproducible:

- Native Linux x86-64 baseline and synthetic/real-data Linux regression checks.
- Android ARM64 NDK cross-builds of `authserver`, `worldserver`, and standalone
  MariaDB 11.8.10 (`mariadbd`, non-interactive `mariadb` SQL client,
  `mariadb-admin`, `my_print_defaults`).
- Stripped Android runtime staging with APK native-library layout, SQL asset
  trees, loopback/socket-only configuration templates, bootstrap/post-init SQL,
  license mirrors, a deterministic integrity manifest with source/build
  provenance (commit, clean-tree flag, submodules, compiler, SDK/NDK, strip
  tool, build flags and per-file pre/post-strip hashes), and an independent
  `--check --verify-sources` gate that compares live build outputs, re-stripped
  binaries, bootstrap SQL, templates, licenses and SQL trees before packaging
  (`tools/android_runtime_stage.py`, `tests/android_runtime_stage_check.py`).
  Fresh `sql/base/auth.sql` seeds contain no default account or administrator
  grant; stage/payload checks also reject those seeds and legacy provisioning
  markers.
- Native `companion_db` initialization helper (`contrib/android/companion/`),
  cross-built for Android ARM64 and verified as a host binary against the Linux
  11.8.10 engine: first-run bootstrap, generated credentials, least-privilege
  post-init, rendered configs, restart persistence, idempotency, unsafe-path
  and lock rejection, and failed-bootstrap cleanup
  (`tests/companion_db_init_check.py`, `tests/companion_db_build_check.py`).
- Native `companion_db import-world` owner-supplied world SQL importer and
  pure-Java `DatabasePackage` ZIP preflight:
  private-file checks, SHA-256, chunked resumable non-destructive import on a
  freshly initialized empty world schema, checkpoint/journal validation,
  timeout/SQL-error rollback, existing-data refusal and idempotence
  (`tests/companion_world_import_check.py`; host-only synthetic fixtures).
  A host-only trial of the owner-supplied database package imported its
  `world.sql` (238 base tables across 10 chunks) and repeated idempotently;
  on-device execution and SAF picker behavior remain unverified.
- Native `companion_data` manifest-verification and resumable staged-import
  helper (`tests/companion_data_check.py`): build-18414 schema/path/hash/DBC
  checks, atomic per-file copy with source-hash verification, lock, state
  journal, stale-temp cleanup, marker publication, overlap/path/extra/symlink/
  placeholder/tamper rejection, and idempotent resume.
- On-phone ARM64 extraction implementation source (host-synthetic tests only;
  no physical extraction evidence yet): `ExtractionEngine` orchestrates the
  packaged `mapextractor` (tables `-e 6`, per-map inventory `-e 1 -m ID -b
  18414 -n inventory`), `vmap4extractor`/`vmap4assembler` and
  `mmaps_generator` (bounded tools, 100 ms cancel polling, 5 s heartbeat,
  4 MiB log cap); `ExtractionState` persists source-fingerprinted receipts for
  verified resume and rejects stale sources; `TerrainCoverage` validates
  build-18414 `Map.dbc`/map headers and writes `dbc/terrain-coverage.json`
  with explicit recorded `build_override` for original-MPQ header-build
  mismatches; per-map `-n` inventories are ASCII, end with a final LF and an
  `end <tileCount>` trailer, and are validated strictly (exact count up to
  4096, canonical unique tiles, no blank/CRLF/trailing lines); native
  `mapextractor` records missing WDT files as absent but fails corrupt,
  unreadable or malformed WDT files without writing an absent inventory,
  fails missing, unreadable and malformed ADT files of the tiles the WDT lists,
  and fails required base/locale/common
  archive loads, corrupt patch attachments, or orphan incremental patch entries
  before map processing; its `--probe-source <locale>` mode opens the
  locale/common archive chain through StormLib, parses the capped
  `component.wow-<locale>.txt` build, reads the patched `Map.dbc`,
  `LiquidType.dbc`, the lists of names, the WDT of every map and one ADT of
  each, and prints one bounded `COMPANION_SOURCE_PROBE v1` line for the Java
  source-validation gate, followed by a `SOURCE_PROBLEM v1` line for each
  archive or file that cannot be used (host synthetic fixtures
  `tests/map_extractor_source_probe_check.py` and
  `tests/source_archives_check.py`); stale map inventory/tile outputs are removed before
  rerun, the native inventory is published through a sibling temporary file and
  atomic rename, and ADT MCNK/MCVT plus MCIN/MH2O/MCLQ offset, liquid extent
  and data bounds are checked, with liquid type indices bounds-checked before
  DBC lookup (host synthetic StormLib MPQ fixture verifies real archive
  open/patch-chain and loader classification paths, including malformed MH2O
  and MCIN offsets);
  `ExtractionStatusStore` atomically persists bounded run status
  (`loa-extraction-status/v3`: `run_id`, `run_seq`, `state`, `control`,
  `attempt`, `reason`; mode 0600, exact-field/symlink/size validated, with
  legacy v2 read compatibility), and `ExtractionProgress` atomically
  checkpoints a versioned weighted progress record
  (`loa-extraction-progress/v5`, bound to `run_id`/`run_seq`, legacy v1 to v4
  read compatibility normalized to a resumable unfinished state, mode 0600,
  symlink/size/field validated) for validation,
  DBC/DB2, maps, coverage, VMaps, MMaps, database preparation and
  verification. `ExtractionRunStore` serializes start/pause/cancel/finish and
  reopen reconciliation under `state/extraction-run.lock` with compare-and-set
  on `run_id`; each run gets a fresh private attempt directory
  `state/extraction-runs/r-<seq>-<runId>/child.lock`, and prior attempts are
  retired only while holding their child lock. The child lock is acquired by
  the native launcher (`libcompanion_runtime.so exec-locked`) with a
  non-blocking whole-file `fcntl` record lock that survives `exec` into the
  extraction tool; Java only probes it with `FileChannel.tryLock` and never
  holds it across spawn. A busy child lock blocks reconcile/start without
  overwriting status. Reopen derives interrupted RUNNING/NONE state without
  rewriting status, finalizes idle RUNNING control PAUSE/CANCEL, preserves
  corrupt status bytes for `EXTRACTION_STATUS_RECOVERY_REQUIRED`, and uses the
  highest valid sequence plus one after status loss. Overall percent is
  monotonic across stages and follows the time they take: 3% until the VMaps are
  finished, 94% for the MMaps by finished tiles, 3% for the rest (measured on one
  recent phone, see `ExtractionProgress.WEIGHTS`). A resumed run begins with
  what is finished, not with the number an older app has stored. The screen
  shows each number once (`ExtractionProgress.screenText`): the overall
  percentage as the only one, maps complete, the tiles of all maps, the tiles of
  the current map, elapsed time, estimated remaining and total time, which says
  that it leaves out the final checks, and the battery temperature if there is
  one. Diagnostics has the rest: tiles
  generated, skipped and reused, the range of the estimate and what it still
  waits for, and free space. ETA is withheld as "Calculating time remaining..."
  until at least 10% and 5 seconds elapsed and credible unit work has begun
  (at least one MMaps unit emitted, or the database preparation/verification
  stage), and elapsed active time is accumulated from monotonic clock deltas
  (persisted as bounded milliseconds) so wall-clock changes do not inflate it;
  during MMaps the remaining time comes from one sample that holds the
  finished tiles and the active time of the same intervals. The sample starts
  with the first tile that is really built, leaves out the check of saved maps
  and any gap above 120 seconds, is trusted from 60 seconds and 20 tiles, and
  goes on after a resume unless the number of workers changed. Until then the
  app says "Recalculating time remaining...";
  resume creates a new run identity and shows "Resuming: checking saved stages
  and receipts; earlier progress was N%" while verified receipts are
  rechecked and reused units are explained (rechecking table/map/VMap/MMap
  files) until real rebuild work resumes. Progress reaches 100% only on the
  final completed transition; non-completed states, including verify 1/1,
  failed and cancelled, cap at 99%, early engine `complete` events are
  ignored, database preparation and verification emit indeterminate totals,
  and stage changes persist immediately. Maps and MMaps commit
  per-map receipts, so completed maps stay verified across pause and resume;
  pausing or cancelling interrupts the active tool promptly, so the unfinished
  map/unit is repeated on resume while completed receipts are kept (DBC/DB2
  and VMaps likewise repeat only the interrupted step). Battery temperature is
  sampled from the battery broadcast; a sustained reading of at least 45.0 C
  for 15 seconds commits a recoverable pause only if the run is still RUNNING,
  the run id matches, and no cancel or terminal state won under the publish
  lock. The typed thermal reason and trigger temperature are persisted in the
  same atomic status write and the message is derived from that reason, so
  late progress cannot erase it and old pauses default to a user pause.
  Persistence failure still stops work and reports that pause could not be
  saved; pause never reaches cleanup. Resume and new starts are blocked while
  a valid battery reading is at or above 42.0 C (unknown readings are allowed),
  and a resume after a thermal pause uses one worker to reduce heat. Reconcile
  derives the thermal message from the persisted reason; unavailable,
  out-of-range and backward-clock readings never trigger a pause. The UI
  states that pausing stops the current map or stage, completed stages and
  finished maps are saved, and resume restarts only the unfinished map or
  stage (DBC/DB2 and VMaps repeat the interrupted step). The cancel
  confirmation states that the private source copy and
  partial extraction work/output are removed, the original folder is not
  changed, existing initialized databases are not deleted, and any in-progress
  database preparation may need to run again; starting again requires choosing
  the original folder again. Pause and cancel share one
  atomic stop arbiter (`ExtractionStop`, cancel overrides pause); only the
  worker's final lock-guarded publication writes terminal state, so a late
  pause cannot overwrite completion, and resume waits for the prior service
  loop. Verified publication is one durable commit point: completion overrides
  a pause/cancel persisted before the commit returns, later controls are
  rejected, and cleanup follows the published terminal status. Confirmed
  cancellation discards the resume checkpoint and extracted staging before a
  later run can start; stale start ids are rejected even when status is
  missing or legacy. Child-process locks use Linux open-file-description locks
  so they survive fork and exec, launchers use no-create nonblocking opens and
  inode checks, retired attempt locks are deleted while still held, and
  same-process lock probes consult the lock registry before opening. A
  foreground-service timeout callback (`Service.onTimeout`) requests,
  persists and stops the service for the same recoverable pause, and
  unintended service destruction persists a recoverable pause; only an explicit
  cancellation is destructive. A valid start arriving while the previous worker is finishing
  is queued instead of dropped, and a control whose status write fails still
  stops the matching live run in memory. Failed states map
  cancellation to "Choose folder again" with a message that private staging
  was removed, low storage to "Free space, then resume", changed source to
  "Choose folder again", a bad original archive named by an extractor
  (`EXTRACTION_SOURCE_DAMAGED`) to "Choose folder again" with the name of the
  archive, and damaged installed data to "Repair the game
  files" with matching button behavior; failure reasons remain visible with
  actionable hints.
  Cancelling a persisted paused run finalizes it as failed/cancelled even
  when no worker exists, including after process recreation, without touching
  imported data or the database. The Game data screen offers two explicit routes: Import
  existing server data (verified staging/import) and Generate from MoP 5.4.8
  folder (original MPQ extraction) with persistent route choice and free/required
  storage guidance. Both routes accept a selected parent folder containing a
  single nested game folder. Discovery is bounded (depth 3, 256 directories,
  4096 rows with 1024 rows per listing), treats provider errors/cycles/duplicate
  display names as fail-closed, and rejects repeated document IDs. Route 1
  searches SAF for `dbc/maps/vmaps/mmaps/cameras`: a selected root with all
  required directories wins directly, one complete root beats partial roots,
  multiple complete or multiple partial roots return ambiguity, case-variant
  required roots are rejected before copying, and only the required top-level
  directories are copied. Route 1 remembers the discovered
  root across resume and clears staging when the root changes. Route 1
  captures a bounded pre-copy SAF metadata snapshot of the required roots,
  checks every directory listing and file byte count against it while copying,
  re-captures the snapshot afterwards and fails with `IMPORT_SOURCE_CHANGED`
  on any added, removed, renamed, retyped, resized or provider-reported
  modified-time entry; conflicting stale file/directory types are reconciled
  inside staging before copy, and only after the post-copy check does it prune
  private files outside the snapshot while preserving expected directories.
  A cancelled post-copy snapshot keeps staging without pruning. Metadata
  snapshots do not re-read every file body, so same-document-ID same-size
  same-header changes without a provider modified-time change are not claimed
  as detected. A discovered
  root carrying an original MPQ `Data` folder is rejected, as is a tree whose
  only archive data is a recognized `Data` folder containing MPQ files. Route
  2 finds a bounded nested folder containing `Data`; only candidates with
  recognized nonempty base archive files count, one complete root beats partial
  roots, multiple complete or multiple partial roots return `ROOT_AMBIGUOUS`,
  zero-score `Data` folders are ignored, and entries stay relative to the
  discovered root.
  Route 2 fails closed before copying: `SourceValidation`
  scans the SAF tree shallowly (bounded entries/path lengths, regular files
  only, case-clash rejection, canonical `Data` and archive names), checks the
  required base archives and selected locale archive, accepts only canonical
  known MoP 5.4.8 data-chain patch names (`16016`..`18273`) sorted by name and
  rejects newer/unlisted patches, validates each planned MPQ header with
  bounded overflow-safe bounds checks (including v4 explicit compressed table
  sizes, v1/v2 derived sizes, 64-bit table offsets, cross-table overlap,
  user-data redirect scan aligned to the bundled StormLib and archive-size
  bounds), and requires the free space of the busiest moment, just before the
  new set goes live: the selected archives, the generated set twice (output
  and verified copy, 6.5 GB each; one complete set was measured with
  6,252,452,645 bytes in 39,213 files) and the 256 MB safety reserve. What an
  interrupted run has left in the private folders is deducted. A refusal names
  the space needed and the space free. Extraction checks free space at each
  stage and before
  staging measures the verified output tree (rounded to filesystem blocks)
  and requires that size plus the 256 MB reserve. Multiple supported locales
  prompt for one language; selections are confirmed with build 18414,
  data-chain 18273, locale, archive counts and required storage displayed;
  the preflight confirmation says the layout was checked and data chain 18273
  is expected, before the native probe verifies it. An original client has all
  18 `wow-update-base-*` and all 18 `wow-update-LOCALE-*` archives; both
  originals examined so far (enGB and enUS) do. With a gap the extractor would
  take the older file without a word, so a folder with a gap is refused as
  `MISSING_UPDATE` with the names of the missing archives. `Data/Cache` is
  filled by the client itself and may be there, partly there or absent; other
  archives, such as sound, are neither needed nor copied. The selected-language
  check shows checking, copy, verification and failure
  status directly under Generate; failures also open a dialog with Retry
  preserving the selected folder and language, and choose-folder-again.
  Only the selected archives are copied into app-private storage
  (`SafImport.copySelection`), with each archive's copied byte count checked
  against the scanned size when the provider reports one and unknown sizes
  accepted with streaming limits; conflicting stale file/directory types are
  reconciled inside staging before copy. After the copy the SAF tree is
  re-scanned and selected archive identities, sizes, provider modified times
  and headers are compared, allowing unknown-to-known size only when it
  matches the copied bytes, before unselected private entries are pruned and
  the private copy is promoted (`EXTRACTION_SOURCE_CHANGED` on proven
  mismatch). A transient re-scan failure keeps staging/resume state instead
  of discarding the copy. The private copy is then rechecked with
  `SourceValidation.verifyPrivateSource`: preflight, full source fingerprint,
  the bundled `mapextractor --probe-source <locale>` native probe
  (opens the locale/patch archive chain through StormLib, reads
  `component.wow-<locale>.txt` build, a patched `Map.dbc` canary, the first
  tables, the lists of names, every WDT and one terrain tile per map, and
  reports the number of archives it has open; see "Damaged and incomplete game
  folders" below), probe-decision checks for locale/opened
  count/raw data-chain build 18273 (separate from client target 18414; a
  probe reporting any other build fails as BAD_BUILD without rewriting the
  reported value), and a second fingerprint to reject concurrent changes.
  The verified result is persisted to `state/extraction-source.txt` in
  format/rules v2 with the data-chain build 18273, client target 18414,
  locale, opened count and fingerprint; legacy v1 or malformed/tampered
  state is rejected as unvalidated without deleting source copies or
  completed outputs, and the source is always re-fingerprinted on resume.
  The app-private state has no MAC, so it detects inconsistent edits rather
  than a consistent forgery. Only enGB raw probe output has physical capture;
  other supported locales remain host-fixture-only until separately captured
  on device. `ExtractionService` re-runs the probe and fingerprint check
  before every start/resume, uses the persisted locale for extraction and
  manifest generation, and requests explicit terrain header-build override
  only from data chain 18273 to target 18414. Route 1 rejects a selected original MPQ `Data` folder and
  directs the user to Route 2 instead of marking it available unvalidated.
  Both import routes own a durable import record
  (`state/import-progress.txt`, `loa-import-progress/v1`, exact-field and
  symlink/size validated) plus a single-worker dedicated lock
  (`state/import.lock`, never deleted, never opened by diagnostics/cleanup)
  with an in-process guard and a versioned sequence identity separate from
  extraction state. Route 1 uses ordered stages preflight, copy, manifest,
  stage, cleanup and database; Route 2 uses preflight, copy, recheck, verify
  and persist. Unknown copy totals remain indeterminate, the source-archive
  handoff never reaches 100%, and 100% is reserved for the completed
  transition after Route 1 database preparation or Route 2 final
  verification/persist. Resume continues from the saved stage without
  recopying after cleanup before database setup, explains the earlier
  percent, ignores stale attempts by run identity/sequence, rejects overlap
  in the same process or a second process as busy with the record unchanged,
  keeps the lock until a cancelled worker finishes and closes, and makes
  terminal states immutable within an attempt. Compare, state transition and
  durable write occur under one monitor with injectable fault seams; a write
  that throws marks the handle uncertain so the next transition reloads and
  adopts the durable record (or rejects if the reload fails), preventing
  memory/disk divergence after a post-rename failure. Lock identity
  canonicalizes the state directory so aliases contend correctly, and status
  reads are side-effect free (no layout creation or quarantine). Record reads
  capture bytes once and parse those same bytes with typed format/unsupported
  exceptions; I/O errors stay `READ_FAILED` without quarantine, quarantine
  happens only on lock-holding paths under the monitor, and the bounded
  quarantine copy keeps the originally captured corrupt bytes even if the file
  is replaced concurrently (a failed first quarantine reports
  `QUARANTINE_FAILED`, a later different copy `QUARANTINE_NOT_UPDATED`). The staged-data
  marker (digest, file count and locale matched to the manifest) plus manifest
  (Route 1), private archive copy (Route 2) and persisted verification proof
  (Route 2) decide whether earlier stages may be skipped; missing or invalid
  evidence rewinds the record to the earliest safe stage with an explanation
  instead of reporting completion. Changed source, revoked grant, full
  storage and cancel record distinct outcomes; a truncated/corrupt import
  record fails recovery without modifying extraction files and keeps one
  bounded quarantine copy (a later different corrupt copy is reported as not
  quarantined), while an unknown future record version is preserved and
  reported unsupported. Extraction progress likewise
  preserves future versions as unsupported, quarantines one bounded corrupt
  copy, caps legacy full-count or inconsistent completed records at 99% as
  recheck-required, and rejects zero/negative/over-total counters without
  overflow.
  The Game data screen shows stage/overall progress,
  reliable temperature/free space, pause/resume and confirmed cancel,
  recovers interrupted RUNNING status as FAILED with a resumable message,
  resumes only from an existing failed/paused/running state file, and marks
  COMPLETED only after staging, verifying the extracted manifest, and
  completing automatic private database preparation via `OfflineSetup.ensureDatabase`
  (which preserves existing database evidence, verifies DB validity, and never
  starts the server). PAUSE keeps the work directory and committed receipts;
  pause and cancel intents carry the captured run id, the notification Cancel
  PendingIntent is data-URI bound to that run id with immutable flags, and
  start/resume compares the expected prior run id under the controller lock,
  so null, redelivered, stale or mismatched requests cannot start or affect a
  later run. Source fingerprint v2 hashes full
  content for sources up to 64 MiB and records size, mtime and three bounded
  64 KiB content samples per file for larger sources; `ExtractionStorage`
  checks `File.getUsableSpace()` at preflight, before each tool/publish and on
  5 s process heartbeats, preserving completed receipts on low-storage
  failure. Before copy/staging both import routes require native
  `companion_data preflight` against the pinned app-private anchor, and native
  `stage`/`verify` likewise require `--anchor`, traverse descriptor-relatively
  without following descendant symlinks, and reject unsafe anchors, escapes and
  non-regular lock/state/marker paths. `preflight` exercises the real lock,
  state, manifest and live paths and never writes to the published directory.
  Staging builds in the sibling `game-data.next` under the persistent stage
  lock; entries the new manifest does not list are pruned there, and the
  published `game-data` is not opened for writing. After native verification of
  the staged copy and the final source recheck (a changed source fails with
  `EXTRACTION_SOURCE_CHANGED`, one that cannot be read right now with
  `EXTRACTION_SOURCE_UNREADABLE`), `companion_data publish` writes
  `config/game-data-manifest.pending.json`, renames `game-data` to
  `game-data.previous`, renames `game-data.next` to `game-data`, renames the
  pending manifest over the final one and then deletes the previous set, with a
  directory sync after each step. The pending manifest therefore marks a
  publication in flight and blocks readiness. `companion_data recover` runs at
  setup-state refresh, before server start and before the next staging when a
  pending manifest or previous set exists: it restores the previous set if the
  switch had not happened and commits the new manifest if it had. If neither
  copy matches a manifest it deletes nothing and reports
  `PUBLISH_STATE_AMBIGUOUS`. Replacing a set needs free space for a second full
  copy until publication completes. Readiness requires the staged marker digest
  to equal the published manifest digest. Renames by another process running
  under the same app UID are outside this trust boundary.
  After manifest generation a strict small finalization checkpoint records the
  verified extraction output, source fingerprint and expected terrain/staging
  counts, plus a digest of what produced the output: the four extraction tools,
  locale, target build, build override and output format versions. If final
  staging or verification fails after extraction completed, retry requires the
  same producer digest and source fingerprint, verifies the retained output
  natively, skips engine extraction, and retries only
  staging/publication/readiness, with `FINALIZATION_RETAINED` guidance and a
  "Retry final staging" action. A different producer or proven damage to the
  retained output clears the checkpoint and the engine rechecks every unit. A
  timeout, killed helper, busy lock or read error proves nothing about the
  output, so the checkpoint is kept. Cancel and thermal pause stop a running
  stage or verify helper; publication itself is not interrupted, and a stop
  that arrives after it is recorded as completed.
  Automatic and service start require both the final manifest and staged
  marker. Older app builds cannot read status v3; downgrade only after
  extraction is stopped and recovery is resolved. Extraction is owned by
  `ExtractionService`, a non-exported special-use foreground service with a
  visible progress notification and Cancel action; the Activity only starts,
  cancels, attaches a weak listener and displays snapshots, so leaving the
  Activity no longer cancels extraction. An exclusive `ExtractionLock` covers
  the full run (preflight, status, tools, manifest generation, staging,
  verification, publication and cleanup), a start/import gate prevents
  starting the server or another extraction while it is held, and failed
  termination/publication leaves readiness blocked until reverified.
  Tool termination waits are interrupt-safe and verify exit; a tool that
  survives polite and forced termination raises
  `EXTRACTION_CHILD_NOT_REAPED`, and the lease is retained until a daemon
  reaper observes that direct child exit (later acquisitions are refused
  meanwhile) without promoting or writing receipts. Only the direct child is
  tracked (tools must not fork), and forced kill is a request. The parent
  `ExtractionLock` lease is in-process, but the separate per-run child lock is
  held by the native-launched tool itself, so an orphan surviving parent
  process death keeps the lock busy until it exits and blocks resume. Tables
  and VMaps use owner-only unique
  `extraction-work/attempts/<label>-<random>/` directories with `raw/` and
  `out/`, a last-written `ready` manifest, pre-promotion output verification,
  atomic target displacement/rename (no non-atomic copy fallback), output
  file/directory sync before the ready manifest, receipt commit after target
  verification, and recovery that promotes a matching ready attempt without
  rerunning its tool. Maps and MMaps use the same unique attempts with sealed
  per-map output and flat-file promotion into the shared `maps`/`mmaps`
  directories: only canonical owned tile names are cleaned or replaced, tiles
  are renamed before the MMaps header, symlinked or unreadable owned entries
  are rejected, a missing attempt source is accepted only when the published
  target already matches the ready manifest, and per-map inventory or
  skip-report sidecars are replaced atomically before receipt commit. A
  recovered attempt whose manifest content no longer matches its sealed files
  is discarded and rerun once; unsafe links or read errors preserve the
  attempt. Missing map inventories are rebuilt from the committed receipt
  when the canonical bytes still match its signature. MMaps generation passes
  the native `--output` directory, so the published tree is never used as
  scratch; completed maps remain resumable while partial work in an unready
  map/MMaps attempt is discarded rather than adopted. Legacy fixed
  staging is swept under the lock and never written again. Output handling
  rejects an explicitly empty `--output` (absent still defaults to `mmaps`),
  creates the selected directory, checks it is a directory and writable with a
  create/remove probe, and validates the map header and every tile before
  generation. Map headers and tiles are written to a temporary file in the
  output directory with checked `fwrite`/`fflush`/`fclose` and atomic rename;
  failed header/tile writes emit one captured-errno stderr record, remove the
  temporary file, record a tile skip or map failure, and exit nonzero. Resume
  accepts an existing tile only when its outer and inner magic/version match,
  its payload is at least the 100-byte navigation mesh header, and declared
  payload size matches the actual file size; malformed or truncated tiles are
  rebuilt (a failed rebuild removes the invalid tile and exits nonzero), stale
  temporary files are replaced, and stale skip reports are truncated for the
  run. Engine promotion
  additionally validates the 28-byte MMaps base header (finite origin and
  positive tile dimensions, bounded tile count, nonzero maxPolys) and rejects
  `error_open_tile`/`error_write_tile` skips.
  When all maps are done, the reasons for tiles without a movement map are
  checked again for every map, also for maps of an earlier run, and written as
  `dbc/mmap-generator-skips.txt`. That file belongs to the manifest and is
  what the coverage check compares with; without a skipped tile it does not
  exist. A missing tile without a reason still fails the check.
  Solid objects are made for every map of the client. Many dungeons are one
  large object and have no terrain; a map with a `vmaps/MMMM.vmtree` but no
  terrain tile gets its movement maps after all others, and
  `dbc/mmap-global-wmo-map-ids.txt` names these maps, as the coverage check
  expects. The generator alone knows their tiles, so their number is a guess
  from the size of the object until it has begun, and a lost tile shows in the
  receipt of the map. Finished movement maps of an interrupted older version
  stay valid; only the solid objects are made again.
  Data generated by an app that did not keep these reasons is settled in
  place: when the app opens it counts terrain tiles that have neither a
  movement map nor a reason and offers `Check movement maps` (Home and Game
  data). With the server stopped it verifies the installed set, then runs the
  packaged generator map by map in `mmap-replay`, where the finished tiles are
  only linked, so it looks at nothing but the open ones. The frame of the map
  has to equal the installed one, and each open tile needs the generator's
  reason or a tile that passes the usual checks; a missing file alone proves
  nothing. The result is added behind a journal: files, manifest, then the
  mark that names the manifest. An interruption before that changes nothing,
  one after it is completed when the app opens again. Finished maps are not
  repeated. Sets with their own coverage receipt are left alone. In
  Diagnostics an incomplete coverage lists its counts and the first five tiles
  of each kind as `map_y_x`.
  Process
  death recovers persisted RUNNING status as FAILED and resumes only from an
  existing state file and app-private receipts. While active, the service holds
  a non-reference-counted partial wake lock (`WAKE_LOCK` normal permission) with
  a 15-minute timeout renewed on engine heartbeats and released in `finally`
  and `onDestroy`; `GameServerService` uses the same timed renewal during
  startup, running, stop and recovery monitoring. Host tests cover the lease
  renewal/release/failure paths; physical screen-off/thermal/battery behavior
  remains pending because Android may still stop a force-stopped app.
  Extraction tools are staged as `libmapextractor.so`,
  `libvmap4extractor.so`, `libvmap4assembler.so` and
  `libmmaps_generator.so` in the APK payload. Original files stay read-only;
  temporary output is app-private and cleanup runs after verified completion.
- Native `companion_control` loopback control server and
  `companion_backend` adapter (`contrib/android/companion/`, cross-built for
  Android ARM64, host-functional tested only): fixed control-helper protocol,
  detached runtime keeper, reconciled status, native readiness checks, ordered
  stop, lock/port/failure propagation, and mode-0600 config/credential handling
  (`tests/companion_control_check.py`, `tests/companion_backend_check.py`,
  `tests/companion_control_integration_check.py`).
- Linux 11.8.10-engine verification of the staged bootstrap SQL, socket-only
  startup, credential hardening, schema persistence across restart, and
  graceful shutdown.
- Categorized game-data validation and selective repair: `GameDataManifest`
  validates the trusted manifest schema/build/locale/coverage, sorted file
  paths and SHA-256 entries with a strict bounded `Json` parser and recomputes
  its canonical digest before use, so an import manifest is not self-certifying.
  The Game data screen's `Check game data` action reports Tables, Maps,
  Collision (VMaps) and Movement (MMaps) separately as Ready, Missing,
  Damaged, Wrong version or Not checked, with bounded per-category findings for
  absent/truncated/size/header/content/extra/unsafe/read-error cases. Extra
  files and unsafe paths are included in repair planning rather than hidden by
  the 20-finding display cap; malformed original-source contents are
  classified by content, and bounded root discovery (depth 3, 5000 directories)
  refuses symlink traversal and asks the user to choose when multiple candidate
  roots exist. `Repair missing items` stages the selected source through SAF
  into isolated `game-repair-source`/state directories, previews an exact plan
  before any change, requires a stopped runtime, an `ExtractionLock`, free
  space and a compatible complete source, and leaves data untouched when a
  replacement does not match the trusted manifest hash. Repair reuses verified
  files, copies only replacements to a private work area with SHA-256
  verification and fsync, writes `state/game-data-repair.conf`, withdraws the
  ready marker, moves damaged/extra files to quarantine outside the data
  directory, installs replacements, runs native game-data verification without
  the marker, then publishes the marker from the trusted manifest and closes
  the journal. A pending/invalid journal is reported by setup, blocks start,
  import and extraction, and is resumed by re-inspecting and verifying existing
  files before closing; marker-missing/invalid ready data is reverified and
  republished; unsafe targets or marker/journal paths fail closed without
  mutation. Quarantined files are retained until the next repair/cleanup; the
  manifest stays unchanged and database setup/repair remains separate.
- Pure-Java companion core source under
  `contrib/android/app/src/main/java/org/loa/companion/core/` (private layout,
  settings and backend-config rendering, bounded helper invocation and
  redacted failures, pairing/revoke CLI wrapper, power/activity state,
  build-18414 game-data manifest generation, and typed wrappers for
  `companion_db init`, `companion_data stage/verify`, and
  `companion_backup backup/restore` with init-marker/backup-name checks).
- WoWee Server dashboard UI redesign source: approved palette tokens in
  `DashboardTheme`, pure `DashboardState` reducer and formatting/state tests in
  `CoreSelfTest`, `HelperRunner.metrics`, and native programmatic screens in
  `MainActivity` (Home dashboard, Accounts, Playerbots, Settings hub plus
  Server configuration, Game data (owner-folder staging, on-phone original
  MPQ extraction with progress/cancel/resume, runtime assets, verify),
  Backups, Diagnostics and Advanced subscreens; fixed bottom navigation; responsive single/two-column metric
  reflow on narrow screens or large font scale; retained state across
  rotation via `configChanges` and saved screen key). `tests/android_companion_app_check.py`
  includes host stub compilation and source wiring checks, and
  `tests/android_companion_apk_check.py` builds/signs the refreshed UI source
  with ephemeral keys; no device screenshot, accessibility, sensor or
  interaction proof exists yet.
- Pure-Java `RuntimeAssets` core and `AndroidAssetSource` adapter:
  validates the staged `manifest.json` (schema, ABI, cross-build label,
  native artifacts/executables, runtime roots/required files, path/case
  collisions, size and SHA-256 fields, bounds), requires the APK asset file
  set to match exactly, and extracts `assets/runtime/` into app-private
  `files/runtime/` with a versioned state marker, hash-checked skipped/repair
  resume, atomic upgrade reset with symlink/temp guards, mode-0600 files,
  mode-0700 directories, executable/ELF rejection, manifest publication last,
  process-wide serialization of concurrent extraction calls, and cancellation
  between files and mid-read. `MainActivity` calls it from a dedicated action,
  database initialization and server start with a dedicated asset-cancel flag;
  `CompanionService` prepares assets once on its worker thread before the
  control restart loop with a stop-aware listener and stops rather than spinning
  if asset preparation fails.
- `tools/android_app_payload.py` transforms a verified staged runtime into
  deterministic APK build inputs: runtime assets plus `manifest.json` under
  `assets/runtime/`, native executables under `jniLibs/arm64-v8a/`, and a
  `payload.json` summary, with independent `--check` verification of stage
  files, asset/lib sets, hashes, sizes, and modes
  (`tests/android_app_payload_check.py`, host/synthetic only). Building checks
  that stage provenance matches the current clean source revision and
  submodules, records `source_revision` and `provenance_sha256` in
  `payload.json`, and rejects legacy account provisioning markers or SQL
  provisioning inserts. APK build/verify outputs print the chain
  `source_revision`/`provenance_sha256` -> `payload_stage` manifest digest ->
  `payload_info_sha256` -> APK SHA-256/certificate, with optional
  `--expected-source-revision` pinning on verification. The existing
  `/work/build/android-runtime-stage` payload built and verified
  (`runtime_files=1124 runtime_bytes=112515584 native_libs=12`), and the Java
  `RuntimeAssets` core extracted and idempotently re-verified those real
  payload assets on the host (`written=1124` then `written=0
  skipped=1124`); this remains host-only asset evidence, not APK/device proof.
  No device run has exercised `AndroidAssetSource`, service-start ordering, or
  asset extraction against a live backend.
- `tools/android_companion_apk.py` builds and verifies the signed ARM64 APK
  using the offline Android 34 toolchain (`source /tools/android34/env`):
  compiles the real manifest (min 30, target 34, versionCode 1, versionName
  1.0) and main Java sources against the Android bootclasspath
  (`android.jar` plus build-tools `core-lambda-stubs.jar`) with
  `-source 8 -target 8`, converts with `d8 --release --min-api 30`, adds all
  `classes*.dex`, the verified payload `assets/runtime/` and
  `lib/arm64-v8a/` entries, aligns with `zipalign -p 4`, signs with a supplied
  keystore or an explicit disposable ephemeral key (temporary artifact, file
  and directory fsync, then atomic output replace only after full
  verification), and verifies badging, manifest flags, DEX classes, ZIP
  hashes/entry sets, duplicate/unsafe-entry rejection, `resources.arsc`
  stored/4-byte alignment, stored native-library 4096 alignment,
  `zipalign -c -p 4`, v2/v3 signature scheme, signer certificate SHA-256 pin,
  and tamper rejection. `--verify-only` requires both
  `--expected-cert-sha256` and an explicit `--flavor`; when supplied for a
  key-backed build, the signing key's certificate must match that pin before
  publication. Builds default to production when `--flavor` is omitted.
  `--flavor production|qa|stageqa23|firstrun24|reuse24|preview25` selects the application
  identity.
  Production keeps
  package `org.loa.companion`, label `MoPDroid Server`, versionName `0.1.0-beta` and the
  `core/AppFlavor.java` constants (action/extra prefix `org.loa.companion.*`,
  notification IDs 1/3724/18414, channels `companion_control`,
  `local_game_server`, `game_data_extraction`, default loopback ports
  3724/8085/49152). The QA flavor derives its manifest from the production
  manifest with package `org.loa.companion.qa`, label `MoPDroid Server QA`,
  versionName `0.1.0-beta-qa`, fully qualified component class names, and any
  provider authority prefixed from production package to QA package (an
  unrecognized authority fails closed). Manifest derivation also fails closed
  on `sharedUserId`, custom permission declarations, exported
  services/receivers/providers, and foreign task affinities, and rewrites
  production-prefixed affinities; the overlay is restricted to exactly
  `contrib/android/app/src/qa/java/org/loa/companion/core/AppFlavor.java`
  (action/extra prefix `org.loa.companion.qa.*`, notification IDs 9001/9002/
  9003, distinct `qa_*` channels, control port 28153 below the Linux ephemeral
  range). The game ports are 3724/8085 in every flavor, see "Game ports". Build/verify validates the compiled
  `AppFlavor` constants against the selected flavor, requires every manifest
  component class in DEX, requires exactly one launcher activity, and matches
  exact DEX string literals rather than substrings. Host tests compile and run
  both `AppFlavor` classes, check no production action/channel/port literals
  leak outside `AppFlavor.java`, build production then QA then production with
  distinct ephemeral keys, reject cross-flavor verification, and assert the
  two production builds have identical `classes.dex` bytes. Distinct
  application ID and UID isolate app-private staging, database and save roots
  (all roots come from `Context.getFilesDir()`/`nativeLibraryDir`, with no
  hard-coded production data paths); no provider authorities exist today; QA
  installs require their own signing identity (never reuse the production key)
  and `--verify-only --flavor qa` rejects a production or cross-flavor
  package. QA must keep its own separate output collection and must not write
  into production app-private/staging directories; a read-only game-data
  source folder may be the same. The real payload built from strict stage
  `8972b09b...` produced `/work/build/loa-companion.apk` (75,206,282 bytes,
  SHA-256 `a721f7eaba207359e0ada58dd946b94d1c7c9a98b82ee4e55f9c9ab5fe878154`,
  signer certificate SHA-256
  `885b052a9c022ed8294259068e05c375b837abff2f24e5d2ed0d18760aa17bad`)
  signed only with an ephemeral host-verification key. It is not for
  distribution or upgrades; production signing identity/keys remain controlled
  outside the agent. A later listener-proof/readiness hardening rebuild of
  `companion_backend`/`companion_runtime` staged separately as
  `/work/build/android-runtime-stage.listener-hardened` (stage manifest
  `a8bdaa83...`, still cross-build only) and produced
  `/work/build/loa-companion.listener-hardened.apk` (75,210,378 bytes,
  SHA-256 `7cc3aad78d3820abd885fd34140763a56c6b3bd5435f7108c1c062d0c2539e73`,
  signer certificate SHA-256
  `3889b409942df29376bb211b8f0261185c86f1553295993799b4f0c5eb253132`,
  ephemeral key only); the original `/work/build/loa-companion.apk`, its
  payload, and the frozen strict stage directories remain preserved, and the
  new stage/binaries need fresh host review before any authorized physical TCP
  trial. The builder compiles launcher resources (`res/values/colors.xml`,
  `res/drawable/ic_launcher_foreground.xml`,
  `res/drawable-nodpi/mopdroid_server.png`,
  `res/mipmap-anydpi-v26/ic_launcher.xml`) with `aapt2 compile`/`link`,
  verifies badging launcher activity/icon and exact resource entries (no ELF
  in resources/assets), and rejects ELF assets. Adaptive icon layers are
  background color and the owner's artwork, which fills the 72dp that a launcher
  shows from edge to edge. The four insets differ because the picture has 14 empty
  lines below and 2 at the right. Half a dp of the outermost line is cut; a round
  launcher also cuts the corners of the golden frame and nothing inside. Behind the
  round corners of the picture is the bronze of its frame (`#965607`, the median of
  the frame at the corners): 2.5% of the area with corners of 12dp, nothing from
  18dp on. The owner saw a dark border at 54dp and at 69dp on `#11151B`. `contrib/android/branding/MoPDroid-Server.png` is the
  artwork as supplied (SHA-256 `47b85525...`), the app holds it with 512 pixels.
  There is no themed layer: the artwork has no form in one color, and none was
  invented. Host-only
  `tests/android_icon_mask_check.py` / `tools/android_icon_mask.py` convert the
  supported VectorDrawable subset (vector/group/path with fill/stroke/alpha,
  color resources, group transforms) to SVG, reject unsupported attributes,
  clip paths, trim paths and off-canvas content (padded render), and rasterize
  with host GdkPixbuf while recording its version. For signs, the strict 66dp
  safe-zone policy requires visible alpha (>=8/255) centres within 33dp + 0.2dp
  antialias tolerance, minimum 12dp extent, alpha-weighted coverage 3%-105% of
  the safe sector, at least 60% of visible foreground area
  contrasting >=3:1 against the opaque background, and no clipping by representative circle,
  square, rounded-square and squircle masks (all contain the safe disc and fit
  inside the 72dp viewport), with the circle as worst case. Monochrome is
  validated independently (safe zone, extent, coverage); equality is required
  only when it shares the foreground drawable, and sharing records a warning
  when internal colored detail would be lost under themed tinting. Artwork with a
  frame of its own has other limits: no gap on any side, at most 0.75dp cut from
  a side, a limit per shape for what shows behind the corners, and no dark color
  there. No launcher has shown it in this size yet
  (`ANDROID_ICON_MASK_CHECK_PASS host_only=yes masks=4 safe_zone=yes
  artwork=yes fixture_only=no`). The latest UI-hints/launcher
  rebuild `/work/build/loa-companion-1.0.0.apk` (75,218,738 bytes, SHA-256
  `adddaf52ec249715c59435a1d15dd5d5f7b3d1dba9f4c7c7bc58af859afea1d1`,
  signer certificate SHA-256
  `7981d4351cfd7c377680d94c88e3f5f13ce5782f3cf59ebc5d4702d727d41583`,
  payload stage `a8bdaa83...`, ephemeral key only) adds the launcher icon,
  "Resume previous import", notification Stop action, foreground-start failure
  handling, and notification-permission/refresh feedback. The follow-up
  `loa-companion-1.0.0.backup-catalog.apk` (75,222,834 bytes, SHA-256
  `3c4fe83c1f87db925c61b173a290b411e090b1726447e79ad0df40194ebd6879`,
  cert `566ad57f...`, payload stage `a8bdaa83...`) adds pure-Java
  `BackupCatalog` structural backup prechecks (manifest/completion marker hash,
  modes, required entries, marker contents), newest-first capped display with
  unusable reasons, latest-usable restore selection, and
  a check of the documented setup steps and action labels. The
  status-summary follow-up adds pure-Java `StatusSummary` (overall
  READY/STARTING/STOPPING/STOPPED/DEGRADED/NOT_READY/ERROR headline; READY
  requires every readiness item to pass; stale-result helper; failure hints),
  wired into `MainActivity` status display. The backup-export follow-up
  `loa-companion-1.0.0.backup-export.apk` (75,226,930 bytes, SHA-256
  `1d62a5f2999ffa7531777522a716fc9a25977cd46046fe4145886eeee421f415`,
  cert `dfc5aa1a...`, payload stage `a8bdaa83...`) adds pure-Java
  `BackupExporter`: Export latest backup re-verifies the full backup tree and
  manifest SHA-256/sizes while streaming a portable ZIP through SAF
  `ACTION_CREATE_DOCUMENT`; extra/missing/symlinked/tampered files fail with
  `BACKUP_TAMPERED`, and unusable selections fail before opening the archive.
  The exported ZIP is for off-device safekeeping and is not directly restorable
  in-app; host stream tests cover deterministic entries, tamper/extra-file
  rejection, and invalid selections, with no device SAF export proof. The
  backup-guard follow-up `loa-companion-1.0.0.backup-guard.apk` (75,226,930
  bytes, SHA-256
  `18cdb6ff56f39d42d2d8fcc8e07e446a4ff5deea83e3d2beacdb17e899b383c5`,
  cert `151c2822...`) adds `BackupGuard` fail-closed UI gating before Backup
  now and Restore latest backup/confirmation (requires backend status `ok` and
  state `stopped`; running/starting/stopping/degraded ->
  `RUNTIME_NOT_STOPPED`, missing/failed/unknown -> `RUNTIME_STATE_UNKNOWN`),
  while the native helper still enforces clean-stop/live-process checks as the
  final authority. It also routes output updates through `runOnUiThread` so
  background task completions and errors no longer touch views off the UI
  thread. The stale-status follow-up
  `loa-companion-1.0.0.stale-status.apk` (75,226,930 bytes, SHA-256
  `39c1b7740ec91d4d1e5aa0aa8e0f5dde8fe3f89f94e3f916b303ea0b88d5ecd8`,
  cert `2529e3bf...`) wires `StatusSummary.stale` to a 5-second
  UI ticker: once the last status/readiness result is older than 30 seconds,
  the status header is prefixed with a stale warning until Refresh status &
  readiness succeeds; the ticker is shut down in `onDestroy`. Device UI
  stale-redraw/stopped-state refusal/dialog behavior remain unverified pending
  authorization. The export-hardening follow-up
  `loa-companion-1.0.0.export-hardened.apk` (75,226,930 bytes, SHA-256
  `c71a21fc1a27278a84d0a0b392a7f1be0cc5623193e673a67ff27c72d08f9a21`,
  cert `5d1638c7...`) opens SAF output with truncating `wt`, rejects a second
  export while one is pending, maps provider write/close errors to stable
  `EXPORT_*` codes without echoing document URIs, adds an unavailable-picker
  hint, and guards UI posts after activity destruction. What a picker is open
  for outlives the screen: Generate and Import have request codes of their own,
  which Android keeps, and the name of the backup to export is saved with the
  screen. An answer whose backup is not known writes nothing and asks for a new
  choice; no other backup takes its place. `BackupExporter` also
  verifies every exported file is `0600` and directory `0700` (metadata files
  included via catalog), failing `BACKUP_PERMISSIONS` before an unsafe-mode
  archive is produced.
  `tests/android_companion_apk_check.py` exercises the
  builder on synthetic fixtures with both ephemeral and supplied test keys plus
  the isolated QA flavors and unsigned output
  (`ANDROID_COMPANION_APK_CHECK_PASS ... qa_flavor=yes stage_qa_flavor=yes
  unsigned_output=yes isolated_identity=yes`); `tests/android_companion_app_check.py` checks the
  production constants remain unchanged, QA constants differ, and compiled
  host probes match both constant sets. These are
  host-only packaging checks, not device installation/UI/Keystore evidence.
  Android app wiring source is now present: `AndroidManifest.xml` (API 30/34,
  loopback-only permissions, `allowBackup="false"`,
  `usesCleartextTraffic="false"`, non-exported `dataSync` control service and
  `specialUse` game-server/extraction services with declared subtypes, normal
  `WAKE_LOCK` permission for timed active-service renewal),
  `CompanionService` (foreground notification with a Stop action, fails closed
  if `startForeground` throws, control `serve` restart loop with backoff,
  battery/power-save snapshot polling, stops only the control helper and leaves
  the backend runtime running), `ExtractionService` (special-use foreground
  service for resumable extraction with notification Cancel action, exclusive
  extraction lock, stopped-runtime and server-start gates), and
  `MainActivity`
  (programmatic status/readiness, start/stop, DB init, SAF game-data folder
  import delegating to pure-Java `SafImport` for source-tree marker, bounded
  traversal, cancellation, hash-checked resumable atomic copy, cleanup, then
  manifest/stage/verify, backup/restore confirmation using `BackupCatalog`
  latest-usable selection and unusable-reason display, pairing/revoke-all,
  settings captured on the UI thread and saved only after a fail-closed
  stopped-runtime check when values change, destroyed-activity guarded UI
  posts for background progress/dialog/clipboard callbacks, redacted
  diagnostics clipboard copy including safe loopback/timeout/power settings).
  The account-admin follow-up adds local Create game account while the server
  is running: `AccountAdmin` validates usernames (3-32 ASCII letters, digits,
  or underscores, stored uppercase) and passwords (8-64 printable ASCII
  characters without spaces), `HelperRunner` supports bounded private stdin
  and closes child stdin, and `CompanionOperations.createAccount` invokes
  `companion_db account-create`. The native helper validates owned private
  config/run paths and a live socket, checks duplicate `auth.account` names,
  generates a 32-byte salt and SRP6 v/s matching the authserver/rmtest formula,
  inserts an expansion-4 account, and emits only
  `COMPANION_DB_ACCOUNT_OK username=... id=...` or a `code=...` failure. The
  password is passed only over stdin (never argv, environment, SQL, logs, or
  diagnostics); no plaintext is stored and the UI clears the password field on
  success. Host tests verify the helper over Linux MariaDB 11.8.10 with the
  repo auth schema and an independent Python SRP6 calculation; device UI and
  real login remain unverified pending authorization.
  The mark "Make this a GM account" is off by default, is not saved, and is
  cleared after each creation. Only with it the helper gets `--role gm`; a name
  such as `admin` gives no rights. Account and rights (`gmlevel` 3,
  `SEC_ADMINISTRATOR`, `RealmID` -1; never 4, the console) are stored in one
  transaction for the id of that insert, then read back: the answer ends with
  `role=gm`, and any other role than the chosen one is a failure. If the rights
  cannot be stored, no account is created (`ACCOUNT_GM_NOT_CREATED`); without
  InnoDB tables or the role of that level nothing is tried
  (`ACCOUNT_GM_UNSUPPORTED`). An existing account keeps its password and rights
  (`ACCOUNT_EXISTS`), and rights left behind by a deleted account never reach a
  new one. There is no remote call for this, and no way in the app to promote an
  existing account.
  `tests/android_companion_app_check.py`
  validates the manifest and wiring, compiles core + app sources against
  generated Android API test stubs with `--release 8`, runs the core
  self-test, and checks byte-identical canonical manifests against
  `tools/game_data_manifest.py` (`ANDROID_COMPANION_APP_CHECK_PASS`). These
  stubs are host compile checks only: this is not Android SDK, APK, or device
  evidence.

Host functional checks and cross-builds are not Android runtime proof;
device broker evidence is limited to the receipt below.

Native device evidence (host test broker receipt, trial 1, snapshot
`6156bdb8e7ea60c02c6a4eb8926e692c753112e78ed3e817db17ab4bb2cdc524`,
`complete: true`, overall exit 0):

- Pinned artifact hashes match the current cross-builds: `mariadbd`
  `136248f3...dd42f3`, `authserver` `c06fb6c1...f4783`, `worldserver`
  `bd4e3928...e51`.
- Passed native ARM64 stages: `database-version`, `database-bootstrap`,
  `database-start-stop` (ready=1), `database-persistence`,
  `database-restart-stop` (ready=1), `auth-version`, `world-help`,
  `auth-help`, `world-version`, each exit=0 with no abort.
- This establishes standalone native MariaDB bootstrap, socket start/stop,
  restart persistence and native authserver/worldserver loading/argument
  handling in the broker's app-private disposable environment only. It does
  not establish companion-helper execution, full auth/world startup against
  MariaDB, login/gameplay, app lifecycle, or APK installation.

Later broker trials under the current authorization (private-unix-adapter
transport unless noted; not TCP/APK/UI evidence):

- `84bd2738c2b2908f` lifecycle (driver `04ab3447...`, stage
  `ec249396...`): control stopped-state pair/serve/HTTP checks, runtime
  readiness/socket/port and backend running/stopped status plus graceful
  shutdown passed. Backend running readiness failed closed with
  `SOCKET_TABLE_UNREADABLE` for `loopback_only_ports` because `/proc/net/tcp*`
  is unreadable in the lab app sandbox; the other six readiness items passed.
- `588b143669334417` migration (driver `04ab3447...`, stage `ec249396...`):
  clean pass `db/socket/sql 447/migration 0/import 1/shutdown`.
- `70d6bdb085d5c0f8` migration with the expanded driver (`c243aa10...`, stage
  `ec249396...`): clean pass `db/socket/sql 447/migration 0/import 0/backup/
  shutdown`, physically exercising `companion_backup` backup manifest/modes
  and journaled restore round-trip on the app-private database/config copy.

Not yet completed or verified:

- The offline Android 34 toolchain is available and a real companion APK has
  been compiled, aligned, signed (ephemeral host-verification key), and
  verified on the host as documented above. It has not been installed or run
  on a device, no production signing identity/Keystore has been used, and
  helper execution has broker physical evidence for
  init/migration/import/backup/restore, runtime supervisor readiness/shutdown,
  and control stopped-state only; there is no device signed-APK/UI/Keystore
  evidence.
- `MainActivity` and `CompanionService` source is present, stub-compiled on
  the host, and compiled/linked with the real Android platform jar into the
  APK, and APK asset/JNI payload preparation and asset extraction are
  implemented and host-tested (including against the real staged payload).
  Keystore-backed pairing/token handling, production packaging/signing, and
  on-device resource/lifecycle/UI-import evidence remain unverified.
  Backup/restore helper round-trip is physically covered by
  `70d6bdb085d5c0f8`.
- Full authserver/worldserver startup against Android MariaDB with build 18414
  data, database login, character persistence, and playerbot gameplay remain
  unverified on Android.

The owner-approved one-time physical test window is limited to the host test
broker; direct device, ADB, client, live server, and credential access is not
authorized here.

## Packaging contract

- Ship the twelve stripped executables under `lib/arm64-v8a` with names matching
  `lib*.so`: `libmariadbd.so`, `libmariadb_cli.so`, `libmariadb_admin.so`,
  `libmy_print_defaults.so`, `libauthserver.so`, `libworldserver.so`,
  `libcompanion_db.so`, `libcompanion_runtime.so`, `libcompanion_backup.so`,
  `libcompanion_data.so`, `libcompanion_control.so`, and
  `libcompanion_backend.so`. Set `android:extractNativeLibs="true"` and execute them
  from `applicationInfo.nativeLibraryDir`. Modern Android blocks executing
  binaries from writable app storage, so never copy executables into `filesDir`
  or `cacheDir` and execute them there.
- Each executable is ELF64 AArch64 PIE (`ET_DYN`, interpreter
  `/system/bin/linker64`, API 30, NDK r28c), with 16 KiB `LOAD` alignment and
  only Android system `NEEDED` libraries (`libc.so`, `libm.so`, `libdl.so`, and
  for auth/world `libz.so`), no RPATH/RUNPATH, and debug info stripped.
- Extract APK assets (`share/`, `sql/`, `modules/`, `templates/`, `licenses/`)
  to app-private storage and verify every file against the staged
  `manifest.json` before first use or after an upgrade. The manifest also
  records original unstripped source hashes for the native artifacts.
- Do not include proprietary game assets, world databases, credentials,
  backups, or personal diagnostics in the APK or repository. Owner-supplied
  local game files are staged and verified separately with
  `tools/game_data_manifest.py` (build 18414 manifest, required roots,
  hashes/sizes, traversal/symlink rejection, resumable checkpoint, completion
  marker) before worldserver starts.

## App-private storage layout (recommended)

```text
files/
  runtime/            verified extracted assets (share, sql, modules, templates, licenses)
  db/data/            MariaDB data directory (exclude from Android auto-backup)
  db/tmp/             MariaDB temporary directory
  db/backups/         verified backup snapshots and journals
  run/                mode-0700 directory for Unix socket and pid files
  logs/               redacted server and supervisor logs
  game-data/          staged, owner-supplied build-18414 data (read-only after verify)
  game-import/        temporary SAF copy; original MPQ Data kept for extraction
  extraction-output/  temporary extracted DBC/maps/VMaps/MMaps before staging
  extraction-work/    bounded logs, attempts, inventories, reports, state.txt (legacy staging swept)
  extraction-work.lock  persistent mode-0600 exclusive extraction lease (never deleted)
  config/             rendered configs and per-install generated credentials (mode-0600)
  state/              init/clean-stop markers, migration journal, settings
```

- Keep `run/` and `config/` mode `0700`/`0600`; the Unix socket is protected by
  directory traversal rather than socket permissions. Prefer a short socket
  path (Android's Unix path limit is about 108 bytes).
- Flush files and parent directories (`fsync`) around init publication, config
  and manifest updates, backup/restore swaps, and marker writes.
- Disable cloud/auto-backup for the database, credentials, and control tokens.
  A partial restore would bypass the backup/restore journal. Clear storage or
  uninstall removes all companion data; document this before destructive
  actions.

## Database: standalone MariaDB 11.8.10

- Use the staged 11.8.10 `libmariadbd.so` and the rendered
  `templates/mariadb.cnf.in`: `skip-networking`, `bind-address=127.0.0.1`,
  private Unix `socket`, app-private `datadir`/`tmpdir`/`pid-file`, 32
  connection cap, reduced buffers, performance schema off. MariaDB must not
  listen on TCP; DB access is app-private socket only.
- First-run initialization must **not** run the generated
  `scripts/mariadb-install-db` shell script: it contains build-host paths and
  relies on host shell tooling. The native `libcompanion_db.so` helper performs
  the full first-run flow with no shell: it validates input paths/templates,
  locks `run/.db-init.lock`, pipes the staged `share/mariadb/bootstrap.sql`
  (six MariaDB system-table scripts with hostname-variable lines filtered so no
  device hostname is stored) into `libmariadbd.so --bootstrap` with explicit
  `--basedir`, `--datadir`, `--lc-messages-dir`, `--plugin-dir`, and
  `--tmpdir` in a temporary sibling directory, writes `mariadb_upgrade_info`
  (`11.8.10-MariaDB`), starts the socket-only server, applies the rendered
  post-init SQL, verifies engine/network policy, least privilege, and remote
  account removal, performs a graceful stop, writes the completion marker,
  `fsync`s, and atomically publishes `db/data/`. On any failure it stops the
  temporary server, removes its temporary data directory, and leaves no
  published data.
- `libcompanion_db.so init` generates random `loa_` database credentials from
  `/dev/urandom`, renders `config/mariadb.cnf`, `config/authserver.conf`,
  `config/worldserver.conf`, `config/playerbots.conf`, and
  `config/db-credentials` atomically with mode `0600`, and never prints credentials to stdout/stderr or logs. Existing
  initialized data fails closed (`DB_ALREADY_INITIALIZED`); non-empty data
  without the marker fails (`DB_INIT_INCOMPLETE`); symlink targets, lock
  contention, unsafe template paths, and failed bootstrap fail closed. Future
  startup code should verify the marker/credentials/configs and use the
  generated `mariadb_upgrade_info` for same-series policy checks.
- `libcompanion_runtime.so run` is the native ordered supervisor. It holds an
  exclusive `run/.runtime.lock`, validates mode-0600 loopback/socket configs and
  the DB init marker, verifies the staged game-data manifest
  (`loa-game-data-manifest/v1`: build 18414, locale, required roots, sorted/
  unique safe paths, sizes/SHA-256, DBC/DB2 headers, placeholder-tile rejection,
  staged marker digest, no extra/symlink entries), refuses live duplicate
  supervisors and occupied loopback ports, stops live tracked orphans from a
  stale state file, and starts `mariadbd` -> `authserver` -> `worldserver` with
  `PR_SET_PDEATHSIG` and logs under app-private `log/`. Readiness gates on the
  private DB Unix socket, loopback auth/world ports plus matching PID files, and
  new `Server.log` content containing `World initialized in` without
  `Load playerbots failed`. State is written atomically to mode-0600
  `run/runtime.state` without secrets; `status` and `stop` verify recorded
  supervisor PID start times and detect stale state, and stop is reverse order
  world -> auth -> DB with SIGTERM then SIGKILL escalation and stale socket/PID
  cleanup. Database updates run inside auth/world startup through the staged
  `libmariadb_cli.so` (`Updates.EnableDatabases`); `run` does not import or
  stage game data itself, so the app completes resumable preparation and
  manifest creation first and passes `--game-data-dir` and `--game-manifest`.
  The supervisor and DB helper coordinate across processes with a mode-0600
  `run/.mariadb.lease` exclusive flock, acquired before stale-socket cleanup and
  inherited by the engine for its lifetime; the lease file is never deleted by
  production cleanup. Refusals (`RECOVERY_DB_IN_USE`/`DB_ALREADY_RUNNING`)
  occur without launching an engine or removing a live socket. This protection
  assumes cooperating lease-honoring processes: a legacy process that ignores
  the lease can still bind between the final liveness check and socket removal.
  Upgrade/update condition: install or update only while the old supervisor and
  engine are stopped, and do not treat lease-based recovery as safe while an old
  lease-ignoring process may be running.
- Android listener supervision is fail-closed. The runtime supervisor creates
  the exact `127.0.0.1` TCP listener for each role (no wildcard, IPv6
  dual-stack, port zero, or `SO_REUSEPORT`), hands one role-specific FD to each
  auth/world child over a private inherited AF_UNIX `SOCK_SEQPACKET` channel
  with a fresh random generation and challenge, `SO_PASSCRED` +
  `SCM_CREDENTIALS`, PID/UID/GID and live-start-time matching, exactly one
  `SCM_RIGHTS` listener, `MSG_CMSG_CLOEXEC`, and prompt closure of received
  duplicates (including control-truncation/error paths). Children adopt the FD
  through Boost.Asio, independently check `SO_DOMAIN=AF_INET`,
  `SO_TYPE=SOCK_STREAM`, `SO_PROTOCOL=IPPROTO_TCP`, `SO_ACCEPTCONN=1`, and
  exact `getsockname` address/port, and install a seccomp BPF filter before
  exec that rejects non-native syscall architectures and denies `bind`/`listen`
  with `EPERM`. The supervisor keeps the live proof channel, revalidates both
  children on each backend request through the mode-0600
  `run/listener-verify.sock` token/generation protocol, and revokes/restarts on
  EOF, child exit, generation mismatch, socket-identity change/rebind, or
  timeout. The verify request carries both configured role/port pairs and the
  supervisor attests them against its held auth/world listener roles, ports,
  generations and live child identities (`ERR LISTENER_IDENTITY_MISMATCH` on
  mismatch); the reply returns the attested ports. A local network address is
  named and attested the same way. Before sending the token the
  backend checks `SO_PEERCRED` against the live supervisor PID/UID/GID and its
  recorded `/proc` start time, then re-reads `runtime.state` after the reply
  and fails closed if the supervisor PID/start, token, generations or listener
  state changed during verification. `runtime.state` records per-role listener
  state/generation and a per-run verify token (no secrets). The runtime
  revalidates the live auth listener and database socket before publishing
  `COMPANION_RUNTIME_READY` after world startup, and the backend repeats
  listener proof plus DB engine/reachability checks before reporting a
  successful start or idempotent running start. Android backend readiness uses
  this proof for `loopback_only_ports` and fails closed on
  `LISTENER_UNVERIFIED`/`LISTENER_PROOF_UNAVAILABLE`/
  `LISTENER_PROOF_REJECTED`/`LISTENER_PROOF_INVALID`; Linux retains its
  `/proc/net/tcp*` checks and additionally verifies proof when the supervisor
  is running. AF_UNIX lab adapters are rejected as non-TCP and receive no TCP
  or exclusivity credit. The independent control listener remains separately
  loopback-only (exact IPv4/IPv6 loopback, wildcard rejected) and is not part
  of auth/world listener proof. Listener creation failures report distinct
  role-prefixed sanitized reasons (`AUTH_LISTENER_BIND_FAILED`,
  `WORLD_LISTENER_NOT_TCP_AF_INET`, and the equivalent socket/option/listen or
  identity reasons); unknown detail collapses to the role's
  `LISTENER_BIND_FAILED` code so unsanitized text never reaches diagnostics,
  state files, or the UI.
- `libcompanion_data.so preflight|verify|stage|publish|recover|discard
  --anchor <trusted-dir> ...`
  requires an existing real directory owned by the effective user as the
  pinned `O_NOFOLLOW` anchor (rejecting `/`, leaf symlink, unsafe anchors and
  escapes as `ANCHOR_UNSAFE`/`OUTSIDE_ANCHOR`), then accesses descendants
  descriptor-relatively with `openat`/`mkdirat`/`fstatat`/`renameat` and
  rejects symlinks, non-regular lock/state/marker paths and unsafe targets.
  `stage` and `verify` accept `--progress`: one
  `COMPANION_DATA_PROGRESS pass=... files=a/b bytes=c/d` line at the start and
  end of each pass and at most one a second between. `HelperRunner` hands these
  lines to its monitor and keeps them out of the captured output.
  `preflight`, `recover` and `discard` take `--state`, `--live`,
  `--live-manifest` and `--pending`; `publish` adds `--manifest` and
  `--expected-manifest-sha256`. `stage --live <dir>` requires
  `--target <dir>.next`. The staging, previous and scratch names are derived
  inside the helper, so no argument selects a directory to delete.
  `verify --manifest ... --data-dir ...
  [--require-marker]` validates the manifest/data pair and marker using the
  same build-18414 manifest rules. `stage --manifest ... --source ... --target
  ... [--state ...]` verifies the source, checks target validity and free space,
  locks the state lock (reclaiming stale locks after death), verifies existing
  target files for reuse, copies changed/missing files through fsynced temp
  files and atomic renames with source SHA-256 checks, writes the target on
  completion, and publishes `.loa-game-data-staged.json` only after full
  verification. A state journal keyed by manifest digest keeps reruns/
  idempotent resumes independent of app version; target extra files or
  symlinks fail closed. It prints `COMPANION_DATA_PREFLIGHT_OK`/
  `COMPANION_DATA_VERIFY_OK`/`COMPANION_DATA_STAGE_OK` or `code=...`.
- `libcompanion_backup.so backup` refuses unclean/live runtime state, stale
  PID files, an existing destination, restore journals, and insufficient free
  space; it validates the DB init/upgrade markers and mode-0600 configs, copies
  the DB data and config trees without following symlinks into a sibling temp
  directory (files `0600`, dirs `0700`), writes a sorted SHA-256/size/mode
  manifest plus a completion marker containing the manifest hash, `fsync`s, and
  atomically publishes the backup directory. `restore` refuses tampered,
  incomplete, extra-file, symlink, or manifest-mismatched backups; stages
  verified copies beside the targets, uses a mode-0600 `run/.restore-journal`
  with `prepared`/`db_old_moved`/`cfg_old_moved`/`db_new_installed`/
  `cfg_new_installed` phases, renames both data and config trees crash-safely,
  rolls back interrupted swaps to the prior durable state (or commits a fully
  installed swap), cleans old/staged trees, and never logs credentials. The
  runtime supervisor refuses to start while a restore journal is present.
  All commands hold the database lease until they end. Game data manifests and
  `backend.conf` are never restored: they describe this installation, not the
  backup. Copies a killed run left behind are removed by the next one; an
  `.restore.old` tree without a journal still needs attention. `recover` ends
  an interrupted exchange without needing the backup; the app calls it when it
  opens and nothing is running.
- **Move from another device:** `BackupTransfer` unpacks an exported backup ZIP
  to `db/incoming` (outside `db/backups`, so no ordinary backup action can use
  it). It accepts only names a backup can have, checks every size and SHA-256
  against the manifest, the engine version and the free space, and leaves
  nothing if it fails. Free space comes from `File.getUsableSpace()`, because
  Android refuses `Files.getFileStore` for every path; no answer is an error of
  its own (`TRANSFER_STORAGE_UNKNOWN`), never taken for enough or for a full
  storage. The other device's configuration and passwords are
  hashed and never written. `companion_db adopt-transfer` then starts MariaDB
  on that copy with the network off and `--skip-grant-tables`, refuses a
  database with foreign triggers, events, routines or plugins, an unfinished
  world import or released updates this app does not know, replaces all
  database accounts by this installation's, sets the realm port and proves the
  result with a second, normal start. `companion_backup install-transfer`
  exchanges it through the restore journal, after the app has made a backup of
  this device and the owner has confirmed. Restore latest backup is the way
  back. Settings, ports, passwords and game data of this device stay. The ZIP
  is not encrypted: it holds the accounts' password verifiers and the exporting
  device's private database password.
- A restored backup may have been made with other ports. The app gives the
  server files and the realm the ports of the current settings, after a restore
  and again before a start.
- The helper applies rendered `post-init.sql.in` over the private socket
  through `libmariadb_cli.so`: it pre-creates `auth`, `characters`, `world`,
  and `playerbots` schemas, creates the random-password least-privilege app
  account granted only on those four schemas, sets a random root password,
  drops remote root accounts, and flushes privileges. Credentials are
  restricted to SQL-safe hex characters, passed to the client through
  mode-0600 option files/stdin (never left in SQL files), and stored only in
  mode-0600 app-private config. The helper and reference checks confirm
  passwordless root is rejected after post-init and the app account cannot
  create databases or write the `mysql` schema.
- Existing data must carry a valid version stamp. Refuse missing/corrupt stamps,
  engine downgrades, cross-series upgrades, and schema newer than the binary.
  A same-series patch upgrade is a warning in the Linux reference policy until
  explicitly verified. Never silently reset durable character data; incomplete
  init without a completion marker requires owner-confirmed reset.
- Migrations use the server's normal database updater against the staged
  `sql/` and `modules/mod_playerbots/data/sql/` trees, with
  `MySQLExecutable` pointing at the staged `libmariadb_cli.so`. Run migrations
  during offline preparation before declaring ready, keep migration state
  transactional/idempotent, and preserve characters on failed updates. A
  kill-during-update test exists on Linux; Android restart behavior must be
  verified on device.
- Backups require a clean server+DB shutdown, an integrity check, a completion
  marker, and a crash-safe restore journal. Refuse incomplete/unclean backups
  and tampered manifests. Preflight free space (data size plus reserve) before
  init, import, and backup.

## Lifecycle, background execution, and controls

Use supported Android components only:

- A **foreground service** owns supervision, started from a user action in the
  companion activity, with an ongoing notification that includes a Stop
  action, notification permission prompt on newer Android releases (denial is
  shown in-app), and a declared special-use service type with justification. No
  boot auto-start, no exact-alarm keepalive, and no demand for a
  battery-optimization exemption; the app only advises it.
- Acquire a timed, non-reference-counted partial wake lock only while
  sessions/startup/extraction are active, renew it by heartbeat/monitor, and
  release on idle/stop/failure/destroy; release is failure-safe and physical
  screen-off/thermal/battery verification remains pending. Use
  WorkManager/JobScheduler only for backups/integrity checks with
  charging/idle constraints, not to host the servers.
- State machine: `Idle -> Preparing -> DbInit -> DbStarting -> AuthStarting ->
  WorldStarting -> Ready`, with `Degraded`, `Stopping`, `Stopped`, `Failed`.
  Each transition gates on a real readiness probe (DB query/version/schema,
  game-data manifest/mmap coverage, loopback-only listeners, auth DB pool,
  world initialized), not process liveness.
- Validate pid records against executable identity and app uid; reap only
  verified orphans. Never signal foreign processes. Always wait on children to
  avoid zombies. Recover after database/service crashes in bounded restart
  order; after repeated failures move to `Failed` with notification.
- Shutdown is ordered: worldserver, authserver, then graceful
  `mariadb-admin`/SQL shutdown, then SIGTERM escalation to SIGKILL with
  bounded timeout. Write the clean-stop marker only after graceful completion;
  clear stale pid/socket files safely on next start.
- Configurable idle shutdown, low-battery/power-save stop (with owner
  override), charging-only maintenance/backup default, and visible start/stop
  controls. Handle process death and low storage without corrupting durable
  data.

### When the phone ends the app while the server runs

Android, or a function of the manufacturer, can end the app with SIGKILL at any
moment, for example when a large game opens. The database and both servers are
processes of the app and end with it. No app can prevent that. What the app does
is host-tested only (`ServicePersistenceSelfTest`, `CoreSelfTest`):

- **The wish.** The owner's Start or Recover writes `state/desired-run.txt`; an
  attach to a running server keeps it. Stop removes it first, before the server
  is asked to stop. A final failure removes it as well, and the mark of a manual
  stop overrides it. A damaged file or a link is no wish.
- **The service** answers every command with `START_STICKY` while the server is
  wanted, also a refused duplicate, because Android goes by the last answer.
  Otherwise the answer is `START_NOT_STICKY`. An app that was force-stopped is
  not brought back by Android.
- **Back again**, the service gets no intent. Without a wish it leaves. With one
  it goes to the foreground at once and looks at what is left for up to 20
  seconds. A server that still runs and is verified is only watched again. One
  that certainly ended while running is started again. A start or stop that was
  cut off, a server that had stopped by its own rules, an end by the owner's
  hand and every state that is not certain are left alone.
- **Limits.** At most three restarts within an hour, counted on disk before each
  one. Failed starts are counted there too, so that an end of the app grants no
  new attempts. Only the owner's tap counts anew.
- **When it gives up**, a notification that can be swiped away says why. The
  same happens if Android does not allow the foreground service from the
  background; "Unrestricted" under Battery is what allows it.
- **A restart is not continuity.** The game client loses its connection, and the
  notification says when the server was started again. Restarts and continuous
  running are to be recorded separately in every test.

While the server is wanted, `state/pressure-log.txt` gets a line about every ten
seconds: importance of the app (125 is a foreground service), last trim level,
free memory, Android's low-memory limit, and the priority and memory of the
app's own processes. The last 60 lines survive the end of the app; the copied
diagnostics contain the last 12, the restarts, the battery setting and whether
this phone reports low-memory kills at all. If it does not, such a kill looks
like any other signal 9.

Home shows "Keep the server running" with a button to Android's own page while
the battery setting is not Unrestricted, or after the phone has ended the app.
It is advice: nothing is changed or demanded. The app neither starts at boot nor
restarts itself by alarms.

## Staging QA build (`stageqa23`)

`org.loa.companion.stageqa23` ("MoPDroid Server Stage QA") is the complete app
with its own package, private storage and database, notification channels and
control port 29153. Its overlay
(`contrib/android/app/src/stageqa23/java`) adds two classes that production and
`qa` builds do not contain. `StageSmokeActivity` is the launcher.
`core/StagingSmoke` checks package, folder and port isolation, runs the normal
staging preflight on the app's own folders, and then drives the production
staging, publication, recovery and saved-extraction resume classes with
synthetic files under `files/stage-smoke`. "Continue to setup" stays disabled
until the check has passed with the installed data helper. The check starts no
server and creates no database. Output goes to the screen and to logcat tag
`StageSmoke`, ending in `STAGE_SMOKE_PASS steps=11` or
`STAGE_SMOKE_FAIL step=...`. Repeat it after a restart to verify that the set
published by the previous run survived.

Signing happens outside the build host, so the build needs no key:

```sh
source /tools/android34/env
python3 tools/android_companion_apk.py --payload PAYLOAD --flavor stageqa23 \
  --unsigned --output UNSIGNED.apk
# where the QA key is kept:
apksigner sign --v4-signing-enabled false --ks QA.p12 --ks-key-alias ALIAS \
  --out SIGNED.apk UNSIGNED.apk
# compares every entry with the payload and pins the signer:
python3 tools/android_companion_apk.py --payload PAYLOAD --flavor stageqa23 \
  --output SIGNED.apk --verify-only --expected-cert-sha256 CERT_SHA256
```

## First-run QA build (`firstrun24`)

`org.loa.companion.firstrun24` ("MoPDroid Server First Run QA") is for one thing:
the first run of the complete app on a phone, from an empty installation to a
character that is still there after a restart. It has no classes of its own and
opens with `MainActivity`, exactly like the released app; only the constants in
`contrib/android/app/src/firstrun24/java` differ. Its control port is 30153 and
its notification IDs 9241-9244, so it can be installed next to production, `qa`
and `stageqa23` without sharing folders or database with them.

It is built with the server database content (`--world-seed` for the payload)
and `--private-test` for the APK. The rights to pass on that content are not
settled: such an APK is for private tests, never for distribution, and
`tools/android_distribution_audit.py` refuses it without `--private-test`.

`tests/android_first_run_check.py --apk APK --flavor firstrun24` runs the files
inside that APK on the workstation, with the app's own Java code and x86-64
builds of the same helpers, extractors and servers, in a folder that is deleted
afterwards. It begins with a read-only game folder:

1. folder check, copy, check of the copy;
2. tables, maps, solid objects and movement maps; the app and its programs are
   killed in the middle, the next run keeps what was finished;
3. a second kill when everything is generated and nothing is published; the
   next run only publishes and removes the temporary files;
4. a third kill, database included, while the server content is imported; a
   start is refused, continuing keeps the finished parts;
5. first start with 7/7 readiness and no restart, no player or administrator
   account in the shipped data, bots online;
6. own account without special rights, refused wrong password, character,
   movement, stop, second start, same character at the same place;
7. backup, then the character walks on and another account is made; after
   "Restore latest backup" both are undone and the first account logs in.
   `--restarts N` then starts and stops the server N more times and compares
   the character, the accounts and the number of bots each time;
8. a played character with administrator rights is exported and imported under
   another name into the account of a normal player, then both are played and
   the server is started again; items, money, quest and achievement are
   compared, and that the rights stayed behind.

With `--old-apk APK --old-revision REV` an older package begins and `--apk`
replaces it, either while maps are generated (`--update-at generation`) or
after the first character has played (`--update-at character`).

Run it for every candidate; it needs several minutes and is not part of the
baseline. `tests/android_first_run/client_data.py` makes up the game folder:
real archives with an update chain, but only a few tiles, one map without
terrain, one crate in each
starting area and no original file. So the test does not show how a real game
folder behaves, nor how long it takes. Android itself, the ARM64 programs and
the graphical client are not covered either. A pass is host evidence and does
not replace the run on a phone.

## Beta for the owner (`preview25`)

`org.loa.companion.preview25` is the complete app for the owner's own use before
a release, built and as private as `firstrun24`. The launcher shows "MoPDroid
Server", like a release (before that "WoWee Server Owner Preview"); the badge
"Beta" is in the header, in Recents and in notifications. Control port 32153, notification IDs
9261-9264. The application ID, the versionCode 1 and the places of all data are
those of the earlier previews, so a package signed with the same key replaces
them and keeps the data.

## Game ports

A new installation of any flavor listens on 127.0.0.1:3724 (login) and
127.0.0.1:8085 (world), because an unchanged game client expects exactly that;
Home then shows the address as `127.0.0.1`. The realm row, the server files and
the address on the screen all come from the same setting.

- Two installations can be on one phone, but only one can serve these ports at
  a time. A start checks both ports first. If another app holds one, the start
  is refused with `AUTH_PORT_IN_USE` or `WORLD_PORT_IN_USE` and a hint; nothing
  is stopped and no other port is taken instead.
- QA builds before `preview25` had other defaults (13724/18085 up to
  16724/21085). A server that is set up keeps the ports in its own files when a
  newer app replaces the old one, also if no settings were ever saved.
- "Use the standard address" on Home appears only while other ports are set. It
  asks first, needs a stopped server and changes settings, server files and
  realm row together; an interrupted change is taken back at the next start.
- The header, Recents and the notifications of a QA or preview build carry its
  name, the server notification its port too.

## Damaged and incomplete game folders

What an original folder must have, whatever its language or origin:

| Part | Needed | If not |
| --- | --- | --- |
| `Data` with `world`, `model`, `misc`, `expansion1` to `expansion4` | yes | `MISSING_BASE` |
| `Data/LOCALE/locale-LOCALE.MPQ` of a supported language | yes | `BAD_LOCALE` |
| the 36 `wow-update` archives, builds 16016 to 18273 | yes | `MISSING_UPDATE` |
| an update newer than 18273 | no | `TOO_NEW` |
| an update number that is not in the list | no | `PATCH_UNKNOWN` |
| `Data/Cache` | may be absent or partly there | - |
| other archives | ignored, not copied | - |

Supported languages are those the three extractors know: enUS, enGB, deDE,
esES, esMX, frFR, koKR, ruRU, zhCN and zhTW. Originals have been examined for
enGB and enUS only. itIT, ptBR and ptPT are refused.

Before the copy the app reads names, sizes and headers. After it the extractor
opens the whole chain and reads the build, the first tables, the lists of names,
the WDT of every map and one ADT of each (`status=` `bad_canary`, `bad_table`,
`bad_list` or `bad_world`). That finds a missing, cut or exchanged archive at
once. It does not read every file, so damage elsewhere shows when the extraction
gets there; then the stage fails and nothing of it is published. Such a file is
never left out or replaced by an older one.

Both extractors name what they could not use, one line each:

    SOURCE_PROBLEM v1 kind=K error=N archives=A,B file=F

| `kind` | Meaning |
| --- | --- |
| `archive_missing`, `archive_unreadable`, `archive_damaged` | the archive itself |
| `file_missing`, `file_unreadable`, `file_damaged` | a file in the archive; no archive is named for a missing file if it is not known which one should have it |
| `file_malformed` | read without an error, but not in the expected form |
| `file_mismatch` | every archive can be read, but the updates do not fit together |

An archive is blamed only if its own part of the file cannot be read. The app
shows the first line as a sentence and offers "Choose folder again". A folder
copied anew starts at the beginning; an unchanged private copy goes on from the
finished stages.

Not detected: a changed byte in a file that is stored without compression and
still has the right form. StormLib is not asked to compare the checksums of
sectors and tables. A file that an update does not fit is taken from the older
archives if each part can be read; the log of the tables says how many
(`recovered from an older patch level`).

`tests/source_archives_check.py` makes complete folders of both known layouts
with invented contents and breaks them in the ways above.

## Moving generated data to another installation (`reuse24`)

Generated game data can be used again without generating it a second time.
"Copy game data to a folder" (Game data, "Check and repair") asks for a folder
and writes a new folder "MoPDroid game data <locale> <id>" into it. It needs a
stopped server and a verified set of data, and changes nothing in the app:

- Only files named in the game data manifest are copied: tables, maps, solid
  objects, movement maps and the skip reasons. Database, accounts,
  characters, settings, credentials, logs and setup state are never part of it.
- Free space is checked first. Every file is hashed while it is read, has to
  match the manifest, and is read back from the new folder and hashed again.
- `COPY-NOT-FINISHED.txt` lies in the folder until everything matches; the
  list `game-data-manifest.json` is written last. An interrupted copy goes on
  where it was and keeps files that still match. A folder with files that do
  not belong to it is refused, never cleaned.

"Import existing server data" accepts that folder or the one above it. A copy
that was not finished is refused. Every import first compares the free space with
twice the size of the set, less what an earlier try has copied; a refusal
names both figures. After the usual checks the imported set has
to equal the list in size and SHA-256 of every file; otherwise nothing is
published. The list is only a comparison: the importing app validates all
files itself and creates its own manifest. If tiles have neither a movement map
nor a reason, it then offers `Check movement maps` like for its own data, as
soon as the database is ready and without opening the app again.

A set can be intact and still incomplete. Up to `reuse24` the generation left
out two groups without a word: the 33 maps that are one large object without
terrain (most classic dungeons and raids), and the list of solid doors, lifts
and bridges (`vmaps/GameObjectModels.dtree`). Such a set still passes 7/7 and
the server runs with it. The app names what is missing on Game data and in the
diagnostics, and Home says "map data incomplete". To complete it, import a
complete set or extract again; the files cannot be derived from the set itself.

A generation now compares its solid objects with three things that do not
depend on them: the extractor's own list of placed objects (each map, each
tile, their number, each model), the client's map files (each map that exists
without terrain must have its object) and `GameObjectDisplayInfo.dbc`. If
something is missing it stops with `EXTRACTION_VMAPS_INCOMPLETE` and publishes
nothing; finished terrain is kept. The rest of that line says which file is
`missing`, `cut_off`, begins with a `wrong_start` or holds an entry that was
`rejected`, by which rule, at which byte, and for which map, tile and object. The door models come from the extracted,
fully updated table (`vmap4extractor --gameobjects <table>`), not from the
unpatched one in `misc.MPQ`.

`org.loa.companion.reuse24` ("MoPDroid Server Import QA") exists to prove this
next to the app that generated the data. It is built like `firstrun24` and is
as private; its control port is 31153, its notification IDs 9251-9254.

```sh
python3 tests/android_first_run_check.py --apk APK --flavor firstrun24 \
  --old-apk OLD --old-revision REV --reuse-in reuse24
```

lets the old package generate, updates it, copies the data out with one kill
in the middle, imports it into an empty second app and goes on there: movement
maps, first start, account, character, restart, backup. It compares the first
app's data, database and settings before and after. The document picker and
real storage providers are not covered.

## Native helper build and verification

The helper source is `contrib/android/companion/companion_db.cpp` with
SRP6 registration code in `contrib/android/companion/companion_srp6.hpp` and
`contrib/android/companion/CMakeLists.txt`. Reproducible build:

```sh
cmake -S contrib/android/companion -B /work/build/android-companion -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
ninja -C /work/build/android-companion -j16
```

Verification (host functional and cross-build ELF/CMake metadata; both are
non-Android evidence):

```sh
python3 tests/companion_db_init_check.py --report /work/build/companion-db-init-check-report.txt
python3 tests/companion_db_build_check.py --report /work/build/companion-db-build-report.txt
```

Expected markers:

```text
COMPANION_DB_INIT_CHECK_PASS
COMPANION_DB_BUILD_PASS abi=arm64-v8a platform=android-30 cross_build_only=yes
```

The helper is invoked as `nativeLibraryDir/libcompanion_db.so init` with the
runtime asset directory, app-private config/DB/run/tmp/log/game-data paths,
socket path, `libmariadbd.so`, `libmariadb_cli.so` (via `--mariadb-cli`),
ports, and optional `--playerbots-bots N`. The helper CLI defaults to `0`
when omitted; new companion app installs default to `50` configurable
playerbots, while existing settings/configs are preserved on upgrade and
initialization never overwrites initialized data. `N > 0` enables random bot
autologin with `N` bots and one bot account.
`AiPlayerbot.RandomBotRandomPassword = 1` is always set: otherwise the name of
a bot account is its password. Bot accounts made before that keep theirs. It
prints only
`COMPANION_DB_INIT_OK` or a `code=...` failure (no secrets); details remain in
app-private `log/mariadb-init.log`.

Fresh loopback-only initialization imports the bundled `sql/base/auth.sql`
schema into the new `auth` database, migrates the realmlist port column to
`SMALLINT UNSIGNED` so configured high ports work, sets realm 1 to
`127.0.0.1` on the configured world port, and retains the helper's cleanup
guard for older bundled schemas while fresh seeds themselves contain no
`auth.account`/`auth.account_access` rows, so the fresh account list is empty.
The base schemas also carry no characters, items, mail or account data; the
distribution audit allows rows only in a fixed list of their tables
(`BASE_ROWS`). Databases created before that keep the five characters of the
former upstream files. They belong to no account and are not removed.
Initialization creates no default account, login, password, or GM access and
does not grant `SEC_CONSOLE=4`; a successful init marker is published only
after verification, and a failed atomic transaction publishes nothing.
Restarts/upgrades never overwrite initialized data or recreate accounts.
Users start the server explicitly, create their own ordinary account with
`Create game account`, and log in manually; GM access is never provisioned
implicitly. The removed legacy `account-ensure-admin` command is rejected as
invalid, and an existing account named `ADMIN` is only an ordinary account
unless the user grants access separately.

The helper also supports `nativeLibraryDir/libcompanion_db.so update-realm-port
--config-dir ... --db-data-dir ... --run-dir ... --tmp-dir ... --log-dir ...
--socket ... --mariadbd ... --mariadb-cli ... --world-port ...
--expected-world-port ...`. It starts the existing private engine only while
the runtime is stopped, verifies realm 1 is loopback-only, updates the port
with an expected-old-port guard (idempotent to the target port), verifies the
row, stops the engine cleanly, and prints
`COMPANION_DB_REALM_PORT_OK port=... previous=...` or a `code=...` failure.
Unexpected endpoints/ports or an active DB/socket fail closed.

The helper also supports `nativeLibraryDir/libcompanion_db.so import-world
--config-dir ... --db-data-dir ... --run-dir ... --tmp-dir ... --log-dir ...
--socket ... --mariadbd ... --mariadb-cli ... --world-sql PATH
[--max-chunk-bytes N] [--chunk-timeout SEC]`. It requires a completed
initialized database marker, private owned `0600` credentials/config and `0700`
config/data/run/log directories, a stopped private engine, and the
`.db-init.lock` run lock. The selected `world.sql` must be an absolute regular
owned non-symlink file (not group/world writable); it is hashed with SHA-256,
scanned for `CREATE TABLE` count and `UNLOCK TABLES;` table-boundary markers,
and split into bounded chunks that replay the dump preamble before later
chunks. Import is non-destructive: it runs only when the `world` database has
zero base tables (`WORLD_ALREADY_POPULATED` otherwise), records an atomic
journal under app-private `dbdata/.loa-world-import/` (`state=in_progress` or
`complete`, digest/size/prefix/expected table count/chunk ranges, mode `0600`
`chunk_N.done` checkpoints in a `0700` directory), and resumes only when the
same SQL digest and contiguous checkpoints match (`WORLD_SQL_CHANGED` on a
different file; invalid/tampered state or checkpoint files fail
`WORLD_IMPORT_STATE_INVALID`). A completed matching import is idempotent
(`already=yes`). SQL errors or chunk timeout stop the private engine, drop
partial `world` tables through the least-privilege app account, clear the
journal, and fail `WORLD_SQL_IMPORT_FAILED` (or
`WORLD_IMPORT_ROLLBACK_FAILED` if cleanup cannot be verified); successful
imports verify the exact base-table count before publishing completion and
print `COMPANION_DB_WORLD_IMPORT_OK tables=...`. An abrupt helper kill leaves
journal/checkpoints for a safe resumed retry. Account/auth/characters schemas
and all existing accounts (including any user-created admin/GM accounts) are
never modified by world import. The helper
imports only `world.sql`; owner package `auth.sql`, `characters.sql` and
`playerbots.sql` are not applied by this command.

`companion_db init` creates `world` empty, so a server started before it is
filled exits at once. A build made with the content described below fills it
during setup; other builds ask for the owner's package. `WorldContent` detects
that from file names while the engine is stopped (no `*.frm` in
`dbdata/world`, or an `in_progress` import journal). It keeps setup incomplete
and blocks the start with `WORLD_CONTENT_MISSING`/`WORLD_CONTENT_INCOMPLETE`.
When a server process ends during startup, the failure carries
`DETAIL=stage=<db|auth|world>_<exit|signal>[_reason] numeric=<status>`. The
reason comes from a fixed list of `Server.log` phrases of that run, for example
`world_exit_populate_world_db`; log text itself is never passed on.

`DatabasePackage.extractWorldSql` preflights an owner-supplied database ZIP in
pure Java before the helper runs: it accepts only root entries `world.sql`,
`auth.sql`, `characters.sql` and `playerbots.sql`, rejects unexpected entries,
directories, duplicates, traversal, missing/empty `world.sql`, and packages
over 2 GiB uncompressed, and streams `world.sql` to an app-private mode-`0600`
temp file with fsync and atomic rename (`db/tmp/world-import.sql`). The
`Import server database package (.zip)` action under Database and game data
requires a confirmed initialized database and an ended runtime (stopped, or a
dead session for which `companion_backend prepare explicit` has returned
`COMPANION_PREPARE_STOPPED`), opens the ZIP
through `ACTION_OPEN_DOCUMENT`, runs `CompanionOperations.importWorldDatabase`,
deletes the extracted SQL only after a successful helper import, and surfaces
`DB_PACKAGE_*` / `WORLD_*` hints. `tests/android_companion_app_check.py` and
`CoreSelfTest` cover extraction/preflight rejection cases and wiring;
`tests/companion_world_import_check.py` covers busy/lock/permission/invalid
paths, fresh multi-chunk import, auth-admin preservation, idempotence,
changed-file/existing-data/corrupt-state refusal, SIGKILL interruption/resume,
timeout and SQL-error rollback, and retry (`COMPANION_WORLD_IMPORT_CHECK_PASS`,
host-only; synthetic suite plus the host-only owner-package trial described
above).

Settings port and address changes are coordinated through `PortSync`: generated
`authserver.conf`/`worldserver.conf`, backend config, the port and addresses in
`auth.realmlist`, and settings are updated together with private backups under `state/port-backups`
and a durable `state/port-sync.journal`. Unexpected bind/port endpoints are
refused; an interrupted change is recovered to the old or new consistent state
before the server starts, and a failed update rolls files/settings/realmlist
back. The foreground service also rebases `MySQLExecutable` in generated
server configs to the current app-native `libmariadb_cli.so` on start, keeping
backups and refusing ambiguous/unexpected generated paths or an active socket.

The helper also supports `nativeLibraryDir/libcompanion_db.so account-create
--config-dir ... --run-dir ... --mariadb-cli ... --socket ... --username ...`,
plus `account-count` with the same runtime arguments and no username. It requires
the server to be running, validates the helper paths and socket, counts the rows
of `auth.account` that are not bot accounts (`RNDBOT...`), rejects
extra/username arguments, and
prints `COMPANION_DB_ACCOUNT_COUNT count=N` or a `code=...` failure.
It requires the server to be running (live owned socket and completed auth
schema updates), reads the password once from stdin (never argv/environment),
requires private owned `0600` credentials and `0700` config/run directories,
rejects duplicate usernames, stores only SRP6 `v`/`s` with blank
`sha_pass_hash`, and prints only `COMPANION_DB_ACCOUNT_OK username=... id=...`
or a `code=...` failure. Account names are 1-16 ASCII letters/digits/underscores
(`MAX_ACCOUNT_STR=16`). Passwords are 1-16 single-line printable ASCII bytes
(`0x20-0x7e`, including spaces and symbols; the original client/server
`MAX_PASS_STR`/`MAX_ACCOUNT_STR` limit is 16). ASCII letters are uppercased for
SRP6 compatibility, while spaces and symbols are kept exactly; input is never
trimmed or silently modified. Local UI only; the control contract never exposes
account administration.

The runtime supervisor is invoked as `nativeLibraryDir/libcompanion_runtime.so
run --config-dir ... --db-data-dir ... --run-dir ... --log-dir ...
--game-data-dir ... --game-manifest ... --socket ...
--mariadbd ... --authserver ... --worldserver ... --auth-port ... --world-port
... [--startup-timeout N] [--shutdown-timeout N] [--restart-attempts N]
[--restart-backoff N] [--idle-timeout N] [--battery-stop-percent N]
[--battery-start-min-percent N] [--on-power-save ignore|stop]
[--power-debounce N] [--power-state-max-age N]
[--power-state-file PATH] [--activity-file PATH]`. Optional power/activity
inputs must be regular files inside `--run-dir` (no symlinks). Power state is
a small key/value file (`version`, `seq`, `plugged`, `level`, `power_save`);
updates require an increasing `seq`, while missing/stale/invalid snapshots
fail open and are surfaced as `power_state=unknown|stale|invalid`. Idle
shutdown requires both `--idle-timeout` (1-86400 seconds) and an
`--activity-file` whose `seq=...` token changes on player activity. Battery
and power-save stops are debounced by `--power-debounce`; battery start
refusal uses `--battery-start-min-percent` unless plugged in, returning
`code=BATTERY_START_REFUSED` or, during restart backoff, a stopped state with
`restart_blocked=power`. `runtime.state` records `stop_reason=signal|idle|battery|power_save`,
`restart_blocked=power|0`, `power_state`, `plugged`, `battery_level`,
`power_save`, `idle_ms`, `idle_timeout_ms`, `policy_pending`, and
`policy_pending_ms`; policy stops never auto-restart. It stays in the foreground, prints
`COMPANION_RUNTIME_READY` once all readiness gates pass, and prints
`COMPANION_RUNTIME_STOPPED` or a `code=...` failure with details in
`log/runtime.log`. Transient startup/service failures trigger bounded ordered
restarts (`--restart-attempts`, default 2; `--restart-backoff` seconds, default
2) while preserving the durable database; exhaustion records `last_error` and
`last_detail`, increments `restart_count`, and exits degraded. The detail says
how the server process ended (`stage=world_signal numeric=9`) and, if the world
server named one, the cause it logged: `_db_table_or_column_missing` or
`_db_query_invalid` come from `DBErrors.log`, read only from the point where
this start began. A server that is killed while running is reported as
`WORLD_EXITED`/`AUTH_EXITED`, not as a lost listener. `log/runtime.log` has the
same detail for every automatic restart.
`status --run-dir ...` prints a redacted one-line state, and
`stop --run-dir ... --shutdown-timeout N` signals only the verified supervisor
PID and waits for ordered shutdown. The host functional check drives the real
Linux 11.8.10 DB plus synthetic auth/world processes through readiness, DB
query, ordered stop, restart, supervisor-kill/`PR_SET_PDEATHSIG` cleanup,
stale-state recovery, playerbots-config failure, early exit, readiness timeout,
world-crash auto-restart, bounded restart exhaustion, stale-log readiness
rejection, empty-PID status/stop, port collision, lock
contention, unsafe config/marker/journal rejection, and
game-data manifest/hash/extra/symlink/missing/placeholder/marker/schema
rejection, idle heartbeat/timeout stop, battery start refusal/charging
override/debounced stop, power-save stop with no auto-restart, unknown/invalid
power fail-open, policy input/symlink rejection, and supervised-listener
adoption/proof scenarios (protocol validation for wrong port, wildcard,
non-listening, UDP, AF_UNIX, IPv6, `SO_REUSEPORT`, `WaitFd` data+HUP,
`SCM_RIGHTS` count and control-truncation cleanup; seccomp extra-listener
`bind`/`listen` denial; wrong role/port/generation/duplicate FD;
bad/ignored/timeout proof revocation; proof EOF and child-exit handling;
fresh generations/token and verify-socket cleanup across restarts; live
verify protocol error cases including role/port attestation mismatch and
missing ports), plus status
(`COMPANION_RUNTIME_CHECK_PASS`); the NDK ARM64 build is
verified by `COMPANION_RUNTIME_BUILD_PASS` (cross-build only).

The data helper is invoked as `nativeLibraryDir/libcompanion_data.so
preflight|stage|verify --anchor ... --manifest ... ...` during offline
preparation; its host check covers fresh/mismatched/missing staging, idempotent
rerun, corruption resume, stale-temp cleanup, lock contention, overlap/state-
path rejection, source tamper, source special-file rejection, free-space
precheck failure, SIGKILL recovery, target extra/symlink rejection, placeholder
rejection, manifest schema rejection, anchor alias ancestry, descendant symlink
and out-of-anchor escape rejection, unsafe/non-regular lock/state/marker
rejection and preflight stale cleanup/symlink rejection
(`COMPANION_DATA_CHECK_PASS`); the NDK ARM64 build is verified by
`COMPANION_DATA_BUILD_PASS` (cross-build only).

The backup helper is invoked as `nativeLibraryDir/libcompanion_backup.so
backup|restore --config-dir ... --db-data-dir ... --run-dir ... --log-dir ...
--backup-dir ...` after a clean runtime stop. It prints
`COMPANION_BACKUP_OK`/`COMPANION_RESTORE_OK` or `code=...` with no secrets and
appends terse status lines to `log/backup.log` or `log/restore.log`. Its host
check covers real Linux 11.8.10 initialized data/config backup, independent
SHA-256 manifest verification, output/log secret checks, existing-destination
and clean-stop/active/lock-journal gates, tamper/extra-file/missing-marker/
manifest/symlink refusal, restore data/config preservation, journal rollback,
and committed-journal cleanup (`COMPANION_BACKUP_CHECK_PASS`); the NDK ARM64
build is verified by `COMPANION_BACKUP_BUILD_PASS` (cross-build only). Broker
trial `70d6bdb085d5c0f8` also ran the helper pair on-device as a migration
suite step (backup manifest/modes check and restore swap), passing under the
private-unix-adapter transport.

The control helper is invoked as `nativeLibraryDir/libcompanion_control.so
pair|revoke|serve ...` and implements contract v1 from
`doc/CONTROL_CONTRACT.md` over loopback HTTP with hashed pairing codes/tokens
and scoped bearer auth. `serve` requires `--backend-helper <abs-path>`; the
helper protocol (`status`, `readiness`, `start`, `stop [timeout|default]`) and
the required JSON shapes are defined in `doc/CONTROL_CONTRACT.md`. The native
backend adapter `nativeLibraryDir/libcompanion_backend.so` implements that
protocol using the mode-0600 `COMPANION_BACKEND_CONFIG` file
(`loa-backend-config/v1`): it reconciles `runtime.state`, computes native
readiness items, starts the native runtime supervisor through a detached keeper
that survives helper exit, logs to `log_dir/companion_runtime.out`, and stops
the runtime with ordered shutdown and `CODE=...` failure propagation. Its
additional `metrics` command emits measured supervisor uptime, deduplicated
server-process PSS (or RSS fallback) memory, and active-bot versus human-player
counts from online characters and `playerbots_account_type` when the DB is
running (null/unavailable otherwise; no SQL rows or secrets). Readiness
fails closed when `/proc/net/tcp*` is unreadable (`SOCKET_TABLE_UNREADABLE`);
on-device socket-table visibility under the app sandbox remains a physical
check. The host checks `tests/companion_control_check.py`,
`tests/companion_backend_check.py`, and
`tests/companion_control_integration_check.py` cover pairing/revocation,
scopes, transport and version rules, idempotency/single-flight, readiness
gating and cache invalidation, stop timeout propagation, idle shutdown, rate
limiting, redacted logs, native readiness/update/tile/placeholder checks,
start/stop lifecycle, lock/port conflicts, failure propagation, credential
mode/symlink/owner enforcement, keeper log rotation/cap, malformed helper
output fail-closed handling, control-server kill with runtime survival and
restarted-server reconnect, changed backend ports rejected while running,
wrong verify responder rejected by `SO_PEERCRED` before token send, unattested
port replies and state-change-during-verification rejected, auth loss during
slow world startup rejected before READY, and real control-to-backend HTTP
integration
(`COMPANION_CONTROL_CHECK_PASS`,
`COMPANION_BACKEND_CHECK_PASS`,
`COMPANION_CONTROL_INTEGRATION_CHECK_PASS`; host-only). NDK ARM64 builds are
verified by ELF/alignment/static-STL inspection (cross-build only). The
runtime/backend helpers are wired into `GameServerService`; device foreground
lifetime/stop/restart behavior still needs on-device verification; no
on-device control evidence exists.

## Loopback defaults and configuration

- `authserver.conf.dist` and `worldserver.conf.dist` now default `BindIP` to
  `127.0.0.1`; `Ra.IP` also defaults to `127.0.0.1`, and the companion
  templates disable `Ra.Enable` and SOAP while keeping `SOAP.IP` loopback.
- Game-facing listeners stay on loopback unless the owner chooses one local
  network address, see "Realm network settings": auth server `127.0.0.1:3724`
  and world server `127.0.0.1:8085` by default, with configurable ports passed
  through template placeholders. Detect bind collisions and report them; never
  fall back to wildcard binds.
  On Android the supervisor owns creation of these
  exact listeners and hands them to auth/world via supervised FD adoption;
  children cannot call `bind`/`listen` directly, and readiness uses the live
  supervisor proof rather than the unreadable Android `/proc/net/tcp*`.
- Staged templates use explicit placeholders:
  `{{RUNTIME_DIR}}`, `{{DB_DATA_DIR}}`, `{{DB_TMP_DIR}}`, `{{DB_SOCKET}}`,
  `{{RUN_DIR}}`, `{{LOG_DIR}}`, `{{DATA_DIR}}`, `{{MYSQL_CLI}}`,
  `{{DB_USER}}`, `{{DB_PASSWORD}}`, `{{DB_ROOT_PASSWORD}}`, `{{AUTH_PORT}}`,
  `{{WORLD_PORT}}`. Reject unknown/unresolved placeholders, newlines, or quote
  characters in substituted values. Server DB connection strings use the
  `.;<socket>;user;password;db` Unix-socket form.

## Server config files

Settings, Advanced, Server Config Files opens `config/authserver.conf` and
`config/worldserver.conf` of the installation as plain text. No other path can
be chosen and no link is followed.

- Reading is always possible. A save or restore first proves that the server
  has ended (`requireEndedRuntime`), finishes an interrupted port change and
  then runs `companion_backend hold`. That command takes `.backend.lock` and
  `.runtime.lock`, verifies the stopped state and the absence of all three
  server programs, prints `COMPANION_STOPPED_HELD` and keeps the locks until
  its input is closed, the app is gone or ten minutes have passed. A start
  meanwhile is refused as busy. Writers inside the app (editor, port change,
  client path after an update) take turns on one monitor.
- Every byte that was not edited stays: comments, blank lines, spacing, line
  ends and the encoding. A save based on an older state of the file is refused.
- These lines belong to the app and can be seen but not changed: `BindIP`,
  `RealmServerPort`, `WorldServerPort`, `PidFile`, `LogsDir`, `DataDir`,
  `RealmID`, `SourceDirectory`, `MySQLExecutable`, `Ra.*` and `SOAP.*` switches, addresses
  and ports, and every `...DatabaseInfo`. The database login is replaced by a
  placeholder on the screen and put back when saving. Ports have their own
  place in the settings.
- A second section, a name used twice, a line without `=` and settings before
  the section are refused. The server reads the first section only while the
  runtime checks the whole file, so this keeps both looking at the same values.
- Before each change the former file is copied to `state/config-history/`
  (private, ten per file, not part of backups or diagnostics). Restoring keeps
  the app's own lines as they are now. Files are replaced atomically and synced;
  owner and permissions stay.
- Nothing is restarted. Messages name lines and settings, never values.

## Realm network settings

Settings, Advanced, Realm Network Settings decides who can reach the game
ports. A server is for this device only (`127.0.0.1`) until the owner chooses
otherwise and answers the question that follows.

- **One address.** Both game ports listen on it (`BindIP` in both server files),
  and it is `address` and `localAddress` of realm 1. The server hands a client
  one of these two depending on where the client is, so the login and the world
  are always offered where they listen. A client on the phone itself uses the
  same address. There is no wildcard listener, no relay and no change to a
  router; the database stays on its private socket and the control service on
  `127.0.0.1`.
- **Choices.** This device only; Local network (LAN) with the address the phone
  has, or a list if it has several; Custom IP address, typed in. An address has
  to be private (10/8, 172.16/12, 192.168/16), spelled plainly, and belong to a
  running Wi-Fi, hotspot, cable, USB or Bluetooth interface of the phone at that
  moment. Mobile data, VPN and an address two interfaces share are refused.
- **At every start** the runtime checks the address again (`companion_lan.hpp`)
  before it starts anything, with `LAN_ADDRESS_MISSING`, `LAN_ADDRESS_AMBIGUOUS`
  or `LAN_INTERFACE_REFUSED` as the answer. The app does not follow a changed
  address on its own; Home and this screen say that the phone no longer has it. The listener proof names the address, so readiness fails
  if the running server uses another one than configured. The item keeps its
  name `loopback_only_ports`; with a local network address its detail ends in
  `scope=local_network`.
- **Changing** needs the stopped server and holds it like the file editor does.
  `PortSync` journals the old and the new address with the ports. Files, the
  helper's `bind_address`, the realm row and at last the settings follow; after
  an interruption the settings file decides which side everything is brought
  to, before the next change or start. `companion_db update-realm-address` runs
  the database alone on its private socket and changes port and both addresses
  of realm 1 in one transaction; `read-realm` only reads them.
- **Kept** as `network_mode` and `network_address` in the settings, which are
  only written if the choice is not this device only. Restarts and updates keep
  them. A restored backup or data of another phone gets the choice of this
  installation, never the address it came with.
- Not proven on a host, because it needs phones and a network: a second device
  over Wi-Fi, a computer, several players, a change of network while the server
  runs, and that the ports are closed after going back. Host tests use
  `127.0.0.2` in place of a network address; Android builds refuse it.

## Database access

Settings, Advanced, Database Access is information only. External SQL programs
cannot connect, also on the same phone and also in the local network mode: the
engine runs with `skip-networking`, has no TCP port, and its Unix socket lies in
the app's private `run/` (mode `0700`), where Android lets no other app in.

- `companion_db database-access` takes the arguments of `account-count` and asks
  the running engine (`@@skip_networking`, `@@port`, `@@socket`, the way of the
  login). It prints `COMPANION_DB_ACCESS version=... networking=on|off port=N
  login=...`, never a name, a password, a hash or a path.
- "No" is shown only if the running engine said so, with the time. Opening the
  page again removes the older answer before it asks anew. While the server is
  stopped the page says "No, by its configuration" and "Not checked"; nothing is
  started for it. An engine with a network port is shown as an error, without
  its port.
- The server's own login is not shown: it works only inside the app. There is
  nothing to copy, and no user is created for this.
- Not proven on a host: the attempt of another Android app. A local access that
  can be turned on is a later step with a design and review of its own.

## Character Management

Settings and Accounts, Character Management. One character comes from a file into
an existing account, or goes out of an account into a file. The server has to be
stopped; the helper holds it stopped and runs the database alone on its private
socket. No schema, no world content and no full backup is touched.

- **Files.** The text of the server's own `.pdump write`, with any file name, and
  the app's own format: the same lines, plus the tables `.pdump` skips, plus a
  row count and a SHA-256 at the end. A plain `.pdump` has to end with its
  empty line, or it is refused as cut (`CHARACTER_FILE_INCOMPLETE`). At most 64 MB.
- **No text of a file is ever run.** `companion_character.hpp` reads only
  `INSERT INTO` lines of known tables with the exact columns of this server, checks
  every value against its column, and refuses the rest. The rows are written with
  fixed prepared statements; a value is a checked number or text in hexadecimal.
- **Preview.** `companion_db character-inspect` prints the character, the notes
  (`NOTE code=... count=...`), each item that is left out by its number (`OMITTED`),
  the state of the name, the accounts, the SHA-256 of the file and `plan`, a
  fingerprint of exactly the rows an import would store.
- **Import.** `character-import` wants both fingerprints again and answers
  `CHARACTER_PLAN_CHANGED` if the result would be another one. All numbers of the
  character, its items, pets and equipment sets are new. One connection, one
  transaction: rows, read back, realm count, commit; afterwards the whole character is
  compared through a new connection. `CHARACTER_IMPORT_FAILED` means that nothing was
  stored. `CHARACTER_IMPORT_UNCERTAIN` is never repeated by itself: the app keeps a mark
  on disk and imports nothing until the owner has let it look (Check now).
- **What exists here** is decided as the server does it: items by `Item.db2` and
  `Item-sparse.db2` of the server's language and `item_template`, spells and
  achievements by the client tables, quests by `quest_template`. If a table is missing
  or damaged the import is refused; nothing is called unknown for that reason.
- **Rights** never come along: GM flags, forced actions at login, transfer and
  deletion marks are cleared. A dead character is alive again at its inn. Stored items
  keep the void storage opened; without that mark the server would erase them.
- **Export.** `character-export` writes the file, reads it with the code of the import
  and compares it. The app copies it to the chosen place, reads it back and compares
  the SHA-256 before it says "saved". What stays with the account is counted:
  achievements, battle pets, mail.
- The page keeps its state over new screens, and a save also over the end of the app.
  Names of characters do not get into the notes of a task or the diagnostics.
- Tests: `tests/companion_character_check.py` (made-up characters in a real
  database: refused files, every point of failure, round trips),
  `CharacterPageSelfTest`, `CharacterTransferSelfTest`, and step 8 of the first run.
  Not proven on a host: the ARM64 helper, the real client tables, a real client.

## Management UI and dashboard contract

The design was approved as two reference pictures of the dashboard and its
colors. The native UI uses the same edge-to-edge
charcoal `#11151B` canvas, `#1D252D` cards, gold `#D9B978`, cream header
`#F0DFBD`, healthy `#4ADE80`, secondary `#A1A1AA`, control `#2C3038`, and
divider `#343A40` palette everywhere; it never embeds the reference images.

- **Home** follows the portrait reference reading order: cream MoPDroid Server
  header with `Legends of Azeroth · 5.4.8` and settings gear; full-width
  status card with colored dot + textual state, `Local realm`, tabular HH:MM:SS
  uptime (monotonic `SystemClock.elapsedRealtime()` ticking from the
  supervisor start reported by `metrics`), divider, Database/Authentication/
  World server rows with icon + text, readiness/coverage text, and explicit
  stale/issue text; 2x2 Memory/Temperature/Players/Active bots cards; full
  width Start server / Stop server safely with confirmation, busy/disabled
  state, errors and recovery; loopback connection address card with accessible
  Copy address confirmation (never credentials); and a Latest result card.
- **State honesty:** process state comes from `companion_backend status`,
  readiness from `companion_backend readiness` plus `StatusSummary`, and
  coverage from staged manifest presence plus verified state. Running is
  shown green `Online` only when readiness passes, readings are fresh and game
  data is verified; incomplete/unchecked map data, stale/unavailable readings
  and failed probes are gold, and unknown process state or stale
  Stopped/Failed status offers Recheck instead of Start. Initial state is
  `Checking status` with the action disabled until a status result arrives.
  Supervisor identity (`identity_verified`/`recovery_safe`/`failure_class`),
  not merely telemetry freshness, gates recovery: verified service failures
  and safely lost supervisor identities may recover, while unverified identity,
  missing/malformed/unreadable PID proof and stale heartbeat telemetry are
  labeled `Unverified`, offer Recheck, and are never restarted or stopped by
  automatic recovery. Services render `Unverified` rather than fake degraded
  rows. A session-scoped per-metric last-good cache keeps stale readings with
  `last verified X ago` details and freezes uptime when status/metrics fail or
  telemetry goes stale; it clears on session/generation change or
  stop/start. Stopped, Starting, Stopping, Degraded, Failed and Unverified
  states are labeled textually and never shown green. Observation time is
  captured from the monotonic elapsed clock before the first helper call, and
  the 1 s ticker re-evaluates freshness from that clock so cards, health rows,
  action state and accessible descriptions all expire together; poll cadence
  tracks refresh completion separately so slow or failed helpers do not reset
  freshness or start duplicate refreshes. Uptime freezes at its last known
  value once status expires, stale values dim individually without reducing
  secondary-text contrast, and card accessible descriptions report fresh/stale
  state without per-second age chatter. Zero is shown only for measured
  readings; missing temperature is `Unsupported`. Action requests persist
  `Starting…`/`Stopping…` disabled/live-region feedback across ticks,
  rotation and Activity reattach until the foreground service reports an
  outcome. Opening or resuming the Activity never starts or recovers the
  server automatically: it attaches only to a confirmed verified running
  service, otherwise waits for the user's explicit Start, Stop, or Recover
  action. Back closes subscreens to their return tab, other tabs to Home, and
  never finishes the Activity at the Home root.
- **Metric sources:** `HelperRunner.metrics` calls `companion_backend metrics`.
  Uptime is supervisor process uptime (null when not live); Memory uses summed
  PSS where `/proc/<pid>/smaps_rollup` is available, otherwise summed RSS,
  labeled with its source and never invented; Temperature comes from a
  registered ambient Android sensor when present, else the sticky battery
  temperature extra, else Unsupported; Players is online non-playerbot
  characters and Active bots is online characters joined to playerbots account
  types 1/2 in one database query only while the database is running (null
  otherwise). Players and Active bots are shown separately, with Active bots
  also showing the configured target from `playerbots_bots`.
- **Refresh behavior:** status/readiness/metrics refresh on open, resume,
  service result, explicit actions and a debounced 10-second visible-screen
  poll (Home/Playerbots only while resumed and no subscreen is open); stale
  after 30 seconds (three missed polls) dims readings and shows age. A 1-second
  ticker only reformats uptime and stale text locally, never redrawing
  expensive backend scans or announcing uptime every second.
- **Destination screens:** fixed bottom navigation has Home, Accounts,
  Playerbots and Settings (active gold, inactive gray, 48+ dp targets). Accounts
  contains Create game account (1-16 ASCII letter/digit/underscore username,
  1-16 single-line printable ASCII password with spaces/symbols preserved) and
  clears the password field after success; there is no default account,
  credentials, or admin-provisioning action. Home shows a skippable first-run
  setup card derived from durable offline database/game-data artifacts and
  persisted `setup-state.conf` onboarding/route choices: existing installs are
  detected without trusting runtime status and suppress onboarding, skip
  persists across restarts, incomplete/interrupted setup offers continue or
  repair without overwriting existing data, and setup-only DB operations are
  separate from explicit server Start. A corrupt setup preference record
  surfaces a targeted notice and an explicit `Reset setup preferences` action
  that preserves bounded private quarantine copies (up to three, reusing an
  identical copy) before resetting only onboarding and route choices;
  database, game data, accounts and characters are never touched. A newer
  `loa-setup-state/vN` record is classified as newer, preserved and refused
  rather than reset; symlinked, oversized or unreadable records hide the reset
  action and are left untouched. Settings mirrors the same state-driven
  current setup row, stays visible while setup is incomplete even after Skip,
  hides once setup is complete, and routes corrupt preferences to Home's
  reset control; server control stays explicit with Start server and Stop
  server on Home.
  Playerbots shows live count as Active now independently of the configured
  Target; Configure opens Server configuration and focuses the playerbot
  target field, and no unsupported gameplay toggles are shown. Home also shows a guided first-account
  card only after a verified running server reaches ready and only when
  `account-count` returns zero; an unknown or failed count shows "Couldn't
  verify existing game accounts yet" with Check again and never implies
  absence. The count is cached per verified server session id, invalidated on
  restart, and the card opens existing Accounts controls for explicit creation;
  Skip tips persists durably and returning users go straight to the dashboard.
  Connection instructions are shown only when identity, process and readiness
  are verified and fresh, using the actual loopback port. Settings links
  Server configuration
  (playerbot target default 50 with upgrades preserved, power-save/battery
  limits first and loopback ports/idle timeout under Advanced; saved changes
  state they apply next start and Reload saved values reloads the fields),
  Game data (two routes: Import existing server data or Generate from MoP
  5.4.8 folder; the route buttons choose the folder, and the line below them
  says only what became of it, "Original enUS game files verified.", while
  whether an extraction can start, runs or has ended is said by its own card
  alone; owner-folder staging or
  original-MPQ on-phone extraction with overall/stage progress,
  temperature, ETA honesty, pause/resume, confirmed cancel and retry,
  categorized Check game data and selective Repair missing items with
  confirmation, verification and interrupted-repair recovery, Import server
  database package (.zip), and Initialize database hidden unless a loaded,
  non-error snapshot shows neither valid nor evidence database; the dialog
  uses the cached snapshot and the worker rechecks immediately before write),
  Backups (stop-first Backup now, refresh list,
  Restore latest backup with a backup-name and replacement confirmation,
  Export latest backup, and Move from another device with its own progress
  card, confirmation and discard), Diagnostics (detailed status/readiness and Copy
  redacted diagnostics), and Advanced (control service pairing/revoke,
  manual Game-data tools for folder selection/runtime assets/staged
  verification/cancellation when recovering, Close screen, keep server
  running), each with its own validation/progress/result text beside the
  initiating controls.
- **A running extraction:** the line below its button says that the start is
  pending until the service itself reports that it runs, then "Extraction
  continues in the background. You can keep using your phone." It is removed
  when the run pauses, fails, ends or was interrupted. Errors and other answers
  at that button are never replaced. After an interruption the status names the
  cause and time from Android's own record, or says that there is none; nothing
  is guessed. If only the extractor was ended (signal 9 or 15) while the app
  lived on, the same text says so instead of a tool failure, and Resume
  continues with the saved maps.
- **Advice on background work:** before an extraction the app explains once
  that Android may end it, shows the present battery setting and offers "Open
  battery settings" (Android's own page for this app) and "Continue". It asks
  again after an interruption, and once in every app session while background
  use is restricted; it never asks when the app is unrestricted. Settings has
  the same text and button. The app changes nothing by itself, requests no
  exemption and needs no new permission; the limits for temperature, memory and
  battery stay. Host-tested only; the effect of the settings on a phone has not
  been measured.
- **A server that Android ended:** when the system ends the app, its server
  ends with it and nothing of the app can record why. The service therefore
  leaves a mark (`state/server-session.txt`) before a start and removes it when
  it has seen the end. If the app opens, finds the mark and the supervisor is
  dead, `AppEnd` reads Android's own record (`ApplicationExitInfo`: reason,
  signal or status, importance, memory) and shows it once as the last failure:
  `APP_ENDED_LOW_MEMORY`, `_RESOURCES`, `_BY_SIGNAL`, `_BY_USER`, `_CRASH`,
  `_UPDATE`, `_OTHER`, or `SERVER_ENDED_UNSEEN` without a record. If only the
  supervisor is killed, the start reports `RUNTIME_KILLED` with the signal.
  `runtime.state` keeps the last six loading steps with their second and the
  memory of the three servers and the phone (`world_steps`, `memory_mb`); the
  status reports them also for a run that has ended. Diagnostics shows all of
  it under "Last server problem" and in the copied text. Host-tested only.
- **A server that gave up by itself:** after the last automatic restart the
  supervisor records the cause and exits. The backend then can only say
  `SUPERVISOR_IDENTITY_DEAD`; that code stays, because the retry rules depend on
  it, but the status adds `recorded_error` and `recorded_detail` from the
  supervisor's own record. The app shows and remembers this first cause, and it
  takes precedence over Android's record of an app end. In the copied text it is
  `server_recorded_failure`. A supervisor that was killed has no such record.
  Home and the detailed status name this cause instead of the generic code.
  The supervisor waits up to five seconds for the exit status of a server whose
  first thread has ended, because the status is ready only after the last one.
- **A start or stop that was cut off** (`runtime.state` says `starting` or
  `stopping` and its supervisor is dead) is never repeated automatically. On
  the owner's tap it is, also without a device restart: the runtime lock must
  be free, which it is not while a forked child has yet to execute its binary;
  a server with a PID on record is verified and ended; one without is searched
  for by its binary, port and socket, and if it is found or the search is
  inconclusive the start is refused. The supervisor records the world server's
  PID from the first seconds of loading. A state without a boot ID still needs
  a device restart. Home sends this case as a start, not as a recovery of a
  running server, which the service refuses for these states.
- **Action feedback:** every button shows its own action. `runTask` puts a
  line directly below the tapped button, or below its row, from the tap to the
  result: working, waiting behind another task, done, or "Did not work" with
  the time, the cause in plain words and the code (`ActionNote`). The button
  ignores further taps meanwhile. Successes clear with the next action;
  failures stay until the same action is repeated. A gold-framed strip above
  every screen shows what is running or has ended out of sight, including the
  import, and closes with OK. News nobody tapped for (server service,
  extraction service) goes to its own place on Home or Game data and to the
  strip while that place is out of sight, never to the last tapped button.
  "Latest result" on Home repeats the last message. Screen readers announce
  results and new steps, not every percent.
- **Import card:** as soon as a folder is chosen or Resume previous import is
  tapped, Game data opens at the top with a gold-framed card; Home shows a
  short version while the import runs or needs attention. `ImportFeedback`
  decides its text: step x of y, files and bytes, time running, a measured
  time left for the copy step (after 20 seconds and 2%), the outcome with its
  code, and one button for the next step. Totals come from the listing the
  copy makes before its first file (`SafImport.Listener.listed`). They are
  never written to `import-progress.txt`, because a stage whose count reaches
  its total is skipped on resume. The check of the copied files counts each
  file as well (`GameDataManifest.Listener`) and stops between two files on
  Cancel; after a resume the total is unknown and only the count is shown.
  Saving is one bar in four parts (check, save, check the saved files, final
  check) fed by the data helper's `--progress` lines; the time left is per
  part. Steps without a known amount show a busy bar. Cancel is offered until
  the new set goes live: the helper is stopped and reaped, saved files are
  reused on resume, and the published set is untouched. A resumed import reads every source file again and
  keeps the unchanged ones, so it takes about as long as the first copy.
- **An import outlives its screen:** `ImportSession` holds the one import of the
  process, of game data or of the server database (progress, counts, outcome,
  Cancel); every screen only shows it, so a
  reopened app shows the running import again. `ImportService`, a non-exported
  dataSync foreground service, keeps the process and a renewed wake lease while
  it runs, shows the same progress with "Cancel import" as a notification, and
  leaves the outcome there if no screen is open. It never starts or resumes an
  import. If Android refuses the service, the card says to keep the app open,
  and closing the app cancels at a point a resume can continue from. All
  imports start through one check (extraction, repair, journal, server action,
  other task). Meanwhile Start server, database, repair and settings actions
  are refused at once with the reason; status, backup list, export,
  diagnostics and pairing stay usable. Publication recovery waits, because it
  takes the data helper's lock. If the process is killed anyway, the saved run
  is offered as "Import was interrupted". Whether each vendor's Android keeps
  the service after a Recents swipe is not proven on a device.
- **Server database import:** it uses the same session, service and card. Step 1
  unpacks the package and shows the bytes read; Cancel is offered here only and
  changes nothing. Files a killed import left in `db/tmp` are removed before
  unpacking. Step 2 follows `companion_db import-world --progress`
  (`COMPANION_DB_PROGRESS pass=world files=parts/all bytes=done/all`; without the
  flag the output is unchanged). The helper is never stopped by the app: finished
  parts would stay, and the next try would have to wait for the database to end.
  The time left is measured on the current run only. The bar can pause while the
  database is saved between two parts.
- **Server database from the app itself:** a build made with
  `tools/android_app_payload.py --world-seed` carries `assets/world/seed.json`
  and `assets/world/world-seed.zip`, and setup needs no database file and no
  network. `BundledWorld` reads the first, `WorldSetup.fill` is the one way to
  fill the world database for both sources. It runs only while that database is
  empty (`WORLD_CONTENT_MISSING`) or while an import of the same content is
  unfinished (journal checksum); a filled database, accounts and characters are
  never touched, also not by an app update. The unpacked `world.sql` must have the
  recorded SHA-256 (`DB_PACKAGE_CHECKSUM`), and the space for the file and the
  database must be free first (`WORLD_STORAGE_LOW`). After an import of game data
  the same session goes on with the database (`continueWithDatabase`); after
  generation `ExtractionService` does it once the finished run is recorded, so a
  failure there cannot fail the extraction. If it is cancelled, fails or is killed,
  Home offers "Set up the server database" or "Continue import". The manual import
  of a package stays available. World updates newer than the content are applied by
  the server at its first start.
- **Unfinished server database import:** `WorldContent.unfinishedImport` finds the
  helper's journal and the unpacked file of the same size; Home then offers
  "Continue import" at the last finished part, without the file picker. The file
  stays as long as it can be used and is removed otherwise. If the chosen package
  is not the interrupted one (`WORLD_SQL_CHANGED`), or all parts are done but
  tables are missing (`WORLD_IMPORT_INCOMPLETE`), the card offers "Start over with
  this package". After a confirmation the helper runs with
  `--discard-unfinished`, which removes the tables of the unfinished import and
  nothing else: that import began in an empty world database. It has no effect on
  a finished import or on tables without a journal; those are still refused.
  Finished parts are forgotten before their tables are removed, also in the
  rollback after an SQL error, so a kill in between cannot leave a database that
  no attempt can complete.
- **Row counts after the import:** MariaDB is stopped between parts, often before
  it has counted the rows of the last tables, and then chooses very slow query
  plans for them. With the official package the world server's trainer query took
  minutes and no start could succeed. The helper therefore runs `ANALYZE TABLE` on
  all world tables at the end (best effort), and `ObjectMgr::LoadTrainerSpell`
  looks the shared lists up by key, which is fast without counts as well.
- **Time for a start:** loading the world may take longer than `startup_timeout`
  while it makes progress: new lines in `Server.log`, or at least 5 s of CPU time
  used by the world server and MariaDB together. Without progress for
  `startup_timeout` it ends as before. All attempts of one start share at most
  1,500 s more, never beyond 3,270 s in total (`companion_start_budget.hpp`; the
  backend and `CompanionSettings.startBudgetSeconds()` wait longer than the
  supervisor, so its reason is reported instead of `START_TIMEOUT`). The heartbeat
  goes on during loading. `runtime.state` has the step as `world_step`, the status
  output as `loading` of the world service, and Home shows it. Readiness still
  needs the verified listener, the PID file and `World initialized in`.
- **Verified gameplay-control scope:** `companion_db init --playerbots-bots N`
  renders `MinRandomBots`/`MaxRandomBots=N`, enables random autologin, and sets
  RandomBotAccountCount=1 when N>0 (the module expands random accounts);
  `CompanionSettings.playerbotsBots` defaults to 50, validates 0-1000, and is
  preserved for existing installs. The companion does not expose XP or loot
  rate controls, so the UI hides them rather than showing unsupported toggles
  (`worldserver.conf.dist` rates remain server configuration only). Bot
  counts are measured from real `characters.characters`/`playerbots` rows, not
  hardcoded. Host tests cover the reducer/states; physical Android sensor,
  screenshot, font-scale, screen-reader, focus, landscape and lifecycle checks
  remain queued for separate owner authorization.
## Licensing, distribution, and installation docs

- Components and license texts are staged under `licenses/`: original
  companion/server/extraction code and MariaDB Server GPL-2.0, MariaDB
  Connector/C LGPL-2.1, OpenSSL Apache-2.0, PCRE2 BSD-3-Clause with exception,
  zlib, Boost 1.89.0 BSL-1.0, GNU Readline 8.3 GPL-3.0, and a component notice
  summary. `Project-COPYING`, `MariaDB-COPYING`, `MariaDB-Connector-C-COPYING.LIB`,
  `OpenSSL-LICENSE.txt`, `PCRE2-LICENCE.md`, `zlib-LICENSE`, `Boost-LICENSE_1_0.txt`,
  `Readline-COPYING`, `GPL-3.0.txt`, and `COMPONENTS.txt` are included.
- Stage, payload and APK verification runs `tools/android_distribution_audit.py`
  (`--stage`, `--payload`, or `--apk`) to enforce pinned license mirrors and
  notices, expected native ELF inventory and manifest hashes, provenance and
  known prohibited content patterns (proprietary game data, databases,
  credentials, backups, logs, private keys, EmuCoach). Stage/payload builds
  verify temporary output before publishing. `tests/android_distribution_audit_check.py`
  covers the audit's negative and positive cases; see
  `doc/ANDROID_LICENSING_AUDIT.md` for the matrix and release-blocking legal
  findings (including static GPL-3.0 Readline/GPL-2.0 compatibility and
  OpenSSL/LGPL obligations).
- Distribution requires the corresponding source, exact build scripts/patches
  (`contrib/android/`), license notices, and relinking materials for LGPL-2.1
  Connector/C. This repository records provenance and hashes but does not
  replace release-engineering/legal review for the final APK.
- Installation flow: install the independently signed companion APK, open it
  to run first-time setup and permissions/notification consent, import
  owner-supplied build-18414 game files and data dumps (resuming an interrupted
  import if needed), initialize/verify the database and migrations, pair WoWee
  explicitly, then start. Updates preserve app-private databases, character data, and valid
  prepared data; migrations run transactionally and failed updates refuse
  readiness. Backup/restore, clean stop, and recovery instructions must be
  available in-app and in release documentation.
- Troubleshooting: missing companion, setup required, engine/schema mismatch,
  incomplete init, dirty backup refusal, low storage, socket path too long,
  port collision, readiness failure codes, and how to collect redacted
  diagnostics. No Termux/Debian/PRoot/Wine/Box64/root/KSWEB/external DB steps
  are supported or needed.

## App-to-app contract and client handover

See `doc/CONTROL_CONTRACT.md` for the versioned contract v1, reference harness,
pairing/authorization rules, transport checks, endpoints, failure handover
matrix, and manual-login boundary. Summary for a client:

- Companion is independent; never bundle, silently install, start through
  unsupported intents, or write its private data.
- WoWee offers online/offline on first run. Online works without the companion.
  Offline checks for an installed/pair-backed companion; missing companion or
  setup/migration failure shows clear states and does not pretend readiness.
- Authenticate callers by verified Android signing identity or explicit secure
  one-time pairing; store tokens in Keystore/OS-protected storage; fail closed
  for unknown/revoked/wrong-version callers.
- Control API exposes only `status`, `readiness`, `start`, and `stop`, with
  loopback-only transport, scoped tokens, idempotency keys, timeouts, and
  retry-safe errors. Never expose SQL, arbitrary commands, account secrets, or
  auto-login.
- WoWee can request offline startup after consent and poll bounded-backoff
  readiness until `ready: true` with no failing items (DB/migrations, game
  data, loopback listeners, auth/world health). Only then show normal login;
  owner enters username/password and selects a character manually. Never pass
  credentials through any control endpoint, log, or status field.

## Required Android acceptance evidence (partially available)

Remaining before claiming runtime readiness (subject to separate authorization):
companion helper execution from the native library directory under the app
uid/SELinux context; socket-only/no-TCP listener check and app-private storage
init verified for the companion helper; migrations on app-private storage;
authserver/worldserver startup and login against the native Android MariaDB;
real build-18414 data load, authentication, character create/login/persistence,
and basic gameplay/playerbot behavior; lifecycle/foreground service, battery/
idle shutdown, low-storage, process-death/orphan recovery, and backup/restore/
APK-upgrade preservation; 16 KiB page-size and resource measurements against
the 8 GB device budget.

The broker receipt covers only the disposable diagnostic stages listed above
(database bootstrap/start-stop/persistence/restart-stop and auth/world
version/help). It does not include the companion helpers, combined
auth/world-on-MariaDB operation, gameplay, or APK signing/installation.
