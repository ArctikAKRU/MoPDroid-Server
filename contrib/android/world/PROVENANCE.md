# Server database content for the Android app

`world-seed.json` names the one source that may be put into an APK: `world.sql`
from the official database package of the upstream project, release
`ci-playerbot`, by SHA-256 of the package and of the file. The upstream README
identifies GPL-2.0 and the upstream release ships the database.
The scope of permission for third-party text remains unresolved.

Never build it from an installed database, a backup or a dump of a running
server. The package's `auth.sql`, `characters.sql` and `playerbots.sql` are not
used: the app has these schemas already. The content has no accounts, no
characters and no credentials, and `tools/android_world_seed.py` refuses a file
that has.

```sh
python3 tools/android_world_seed.py --package playerbot-ci-database.zip --output SEED
python3 tools/android_app_payload.py --stage STAGE --output PAYLOAD --world-seed SEED
python3 tools/android_distribution_audit.py --payload PAYLOAD
```

## Standing distribution policy • 27 December 2026

Offline installation uses the bundled LoA world database. Preserve the original
content, the SQL updates and the recorded evidence for this and future releases.
Users supply their own client data. A seedless build cannot replace the release APK.

The owner accepts the outstanding uncertainty about redistribution of the
publisher's quest and item text in the seed and related world updates. Keep
`redistribution.status` at `unconfirmed` and the basis empty until independent
evidence supports a change. The signed beta records `distributable: false`.
This is the build-time record. Preserve it and the exact signed APK.

After verifying the source and data, the standard host audit issues
`WORLD_SEED_RIGHTS_UNCONFIRMED` as a warning and reports
`world_content=rights_unconfirmed`. This policy applies to the verified LoA
channel in the descriptor. Technical acceptance conveys no legal clearance.
The explicit `--private-test` option still marks test artifacts for private use.
Never use that option to verify a release.

## Release review

- Compare upstream terms, COPYING, notices and release instructions against the
  previously reviewed revision on each update. Record the comparison and flag
  material changes for fresh review before proceeding. The tool detects a
  changed project, distribution URL, package name, license label or new terms
  fields with `WORLD_SEED_POLICY_REVIEW_REQUIRED`. It cannot infer legal changes
  from a remote document or from unchanged labels.
- Preserve the official package hash, SQL hash and size, revision and count
  checks for each version. An origin or integrity failure still stops packaging.
  Never use personal data or ship game client assets.
- Verify signature, signer, application ID, APK hash and source revision separately.
  Check credentials and privacy, notices, attribution, corresponding sources,
  rebuild and relinking materials. Record unresolved independent reviews.
  The warning authorizes no publication by itself.

## A new version

Change `id`, the checksums, sizes and counts together. `database_bytes` is the
measured size of the filled world database, rounded up; the app asks for that much
free space plus the size of `world.sql`. An app update never replaces a filled
database, so changes for existing installations belong in `sql/updates/world`.
