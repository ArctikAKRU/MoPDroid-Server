# tools/dbimport

Reusable importers for the offline (no internet) AzerothCore + playerbots
baseline used by milestone 4 (offline database initialization and standalone
startup). Everything here runs against a local MariaDB instance only; no
network access and no Blizzard data is bundled or distributed.

## Scripts

| script | purpose |
| --- | --- |
| `import_db.sh` | creates the `acore_auth` / `acore_characters` / `acore_world` schemas and imports the base SQL (`sql/create/create.sql`, `sql/create/characters.sql`, `data/sql/playerbots/base/*.sql`). |
| `import_world.sh` | imports the external world release artifact in contiguous chunks, with a post-split coverage assertion that aborts before any import if declared parts != part files or source lines != concatenated chunk lines. |
| `import_updates.sh` | applies `sql/updates/world/*.sql` in name order, one `.done` marker per unit so an interrupted run resumes instead of re-applying. |
| `register_updates.sh` | records already-applied updates in `acore_world.updates` so the worldserver `DBUpdater` does not re-apply them. |

## Provenance

* `sql/create/*.sql` and `sql/updates/world/*.sql` come from this checkout.
* `data/sql/playerbots/base/*.sql` comes from `modules/mod_playerbots`.
* The world base artifact is an external release artifact. Whoever imports it
  records its origin and revision. It is **not** part of this repository and
  must not be committed.

## Resumable state

Importers keep per-unit `.done` markers in a state directory outside the
repository. Re-running a script skips units that already have a marker, so an
interrupted import can be resumed without duplicating statements. Delete the
state directory (or the schema) to start over.

## Coverage assertion

`import_world.sh` splits the world artifact into numbered parts and then
asserts that the number of declared parts equals the number of part files and
that the source line count equals the concatenated chunk line count. A
mismatch aborts before importing, which is how a cycle-116 splitter bug that
silently dropped half of the artifact was caught.

## Update registration contract

`UpdateFetcher::ReadSQLUpdate` streams the raw file bytes and the updater
hashes them with SHA1, so plain `sha1sum` output is the correct `hash` value.
Registration is `REPLACE INTO updates (name,hash,state,timestamp,speed)`.
`timestamp` is a `DATETIME` column, so `NOW()` must be used - `UNIX_TIMESTAMP()`
is rejected with ERROR 1292.

## Known caveat

Rows created by the base import carry an **empty** `hash`. The worldserver
`DBUpdater` therefore re-hashes those files on startup (slower first start,
no data change). `register_updates.sh` only registers updates that were
applied out of band; backfilling hashes for every base row is still open.

## Usage

```sh
qdb <db-name> bash tools/dbimport/import_db.sh
qdb <db-name> bash tools/dbimport/import_world.sh
qdb <db-name> bash tools/dbimport/import_updates.sh
qdb <db-name> bash tools/dbimport/register_updates.sh acore_world
```

`qdb` is the sandbox's private MariaDB wrapper; outside the sandbox run the
scripts with a local `mariadb` client and adjust the connection flags.
