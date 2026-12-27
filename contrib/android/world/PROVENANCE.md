# Server database content for the Android app

`world-seed.json` names the one source that may be put into an APK: `world.sql`
from the official database package of the upstream project, release
`ci-playerbot`, by SHA-256 of the package and of the file. The project publishes
its code and database under GPL-2.0.

Never build it from an installed database, a backup or a dump of a running
server. The package's `auth.sql`, `characters.sql` and `playerbots.sql` are not
used: the app has these schemas already. The content has no accounts, no
characters and no credentials, and `tools/android_world_seed.py` refuses a file
that has.

```sh
python3 tools/android_world_seed.py --package playerbot-ci-database.zip --output SEED
python3 tools/android_app_payload.py --stage STAGE --output PAYLOAD --world-seed SEED
python3 tools/android_companion_apk.py ... --private-test
```

## Redistribution: not confirmed

The content includes quest and item texts of the game's publisher. Whether they
may be redistributed is for the owner to settle. Until then `status` stays
`unconfirmed`: the distribution audit refuses the APK, and `--private-test` allows
only a test flavor for the owner's own devices. To confirm, set `status` to
`confirmed` and give the reason in `basis`.

## A new version

Change `id`, the checksums, sizes and counts together. `database_bytes` is the
measured size of the filled world database, rounded up; the app asks for that much
free space plus the size of `world.sql`. An app update never replaces a filled
database, so changes for existing installations belong in `sql/updates/world`.
