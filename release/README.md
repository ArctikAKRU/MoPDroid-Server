# MoPDroid Server v0.1.0 Beta • release record

This is the private draft of the Android ARM64 build tested on December 27, 2026.
Do not redistribute the package, its database or the repository. The draft
records the working build without changing the application.

## Artifact identity

| Field | Verified value |
|---|---|
| APK | `MoPDroid-Server-v0.1.0-beta-arm64.apk` · 205,290,045 bytes · 195.8 MiB |
| SHA-256 | `702094503578a5f237a687953425156c032834635542bd4dd0f93b80c6159026` |
| Package | `org.loa.companion.preview25` · `0.1.0-beta` · version code 1 |
| Certificate SHA-256 | `7ce0808e1cf183fbdb16bf52a868a6e4bff7b5e73f1b72f20e9468ec11c0b8f9` |
| Original commit embedded in the APK | `acd43adafa62e61b38a9be4559491fcae6397d23` |
| Original tree | `b020754f9717e7f2359b664ba75532feec5c4ff4` |
| Exact corresponding source snapshot here | [4d27506](https://github.com/ArctikAKRU/MoPDroid-Server/tree/4d275065062f27f8f65176e3309fe330ea7d5fd2) |
| Upstream | [LoA-Pandaria-Playerbots 4a7aeac](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots/tree/4a7aeac2d3fe945affb8288adc1da8647e5fc417) |
| Android | 11+ (API 30), target 34, ARM64 only |
| World seed SHA-256 | `9b817b2d29577fc778138a9ae15d5230b7c5e3fe66969dfa0ae397e46ac17b15` |

The installation receipt and protected signed file have the same SHA-256. The
original 1,159 package entries match the unsigned input. The three additional
files in the signed ZIP are signature metadata. The permanent RSA 3072-bit
certificate is valid through May 2054. Future updates must preserve the app ID
and signer and increase the version code. No private signing material is in this
repository. A build signed by someone else cannot update the installed app.

## Source traceability

The original development history contains material outside the scope of the
release. The first commit of this repository captures the retained upstream
files. The second captures the corresponding Android sources. The latter
preserves the contents and executable bits of every retained file, including
code, SQL updates, patches, build recipes and tests. The top-level README was
moved to `UPSTREAM-README.md`, the application README moved to the root and an
[export inventory](../UPSTREAM-BASE.txt) was added. Later commits update the
documentation, notices, presentation and host release policy, including the
audit tools and regression fixtures. Use the **second commit** or the pinned
source archive to reproduce the original inputs. Run the current policy
checks from the latest reviewed release tooling.

The source archive and notice ZIP preserve their original documentation, including
the former blocking rule. The current repository documents the revised policy
and supersedes those historical instructions for distribution review.

The [revision index](provenance/history.tsv) records the 328 available revisions
back to the upstream checkout boundary. Authors' private details and internal
logs are excluded. [Source metadata](provenance/source.json) records object
IDs for the omitted files and subtrees. From a full clone, run

```sh
python3 release/provenance/verify.py /path/to/MoPDroid-Server-v0.1.0-beta-arm64.apk
```

This recomputes the original Git tree ID from the retained files and opaque
IDs of the omissions, checks parent order and compares the APK hash. The
mapping does not assert that the private commit object is in this repository
or that rebuilding from an exported commit yields the identical signed file.
See [member hashes](provenance/apk-entries.sha256) for the native programs,
world data ZIP, runtime manifest, notices and main Android code.

## What was tested

| Evidence | Scope |
|---|---|
| RedMagic 11 Pro, signed `acd43ad` | The owner imported a real EmuCoach MoP character, logged in with the game client, checked the character and successfully exported a character. Character Management accepted. No personal data accompanies the evidence. |
| RedMagic, upgrade from `a697de9` | In-place update, matching certificate and installed digest, dashboard and Character Management available with the server stopped. |
| Earlier physical builds | Independent enUS installation completed extraction, final validation, database initialization and startup on `0030b6f`. The four native extractor hashes and bundled seed match this build. This was not a new extraction on `acd43ad`. The enGB route, local and LAN play, in-game GM commands, backup/restore and background operation were also exercised on prior builds. |
| Earlier physical performance | About 3½ hours is a planning observation. One early run reached 97% after 3 h 27 min and failed at staging. No exact time was logged for the later successful enUS run. An overnight session with 50 configured bots settled near 2.3 GB and 34 °C with active cooling, with no reported crash. These observations are device-specific. |
| Host regression evidence | 45/45 tests passed, including a 17-case transfer check, plus 32/32 injected faults detected. Ten restart cycles reached 7/7 readiness. Update tests preserved the test character and interrupted generation. These checks are separate from phone testing. |

## Reproduction and distribution status

Download the signed APK, its checksum, the exact source archive, the dependency
archive, the notice bundle and `SHA256SUMS` from the private draft. Verify the
hashes before opening files. The dependency TAR contains all seven original
archives at the paths specified in [sources.json](../contrib/android/sources.json).
See [building and relinking](../contrib/android/release/BUILDING.md) and
[the license index](../LICENSES/README.md).

The owner retained the bundled LoA database for offline setup. On December 27
the host policy changed for this and future builds using that upstream channel.
The original audit stopped with `WORLD_SEED_RIGHTS_UNCONFIRMED`. The current
audit issues the same code as an advisory after technical verification.
The [descriptor](../contrib/android/world/world-seed.json) remains unconfirmed,
and the signed APK still records `distributable: false`. Preserve those records.
Follow the [database policy](../contrib/android/world/PROVENANCE.md) if origin,
licensing or distribution requirements change. This decision grants no legal clearance.

The existing advisory remains unchanged. The [MS-06 review](MS-06.md)
records one remaining publication hold for the static combination of
MariaDB and OpenSSL. Keep the separate worldserver license check in scope.
The [StormLib 8.10 policy](../doc/ANDROID_LICENSING_AUDIT.md#standing-stormlib-810-policy)
records a non-blocking historical advisory. Preserve the original evidence
and notices without asserting explicit historical permission.
The [project declaration](../contrib/android/release/PROJECT-LICENSE.md)
and [dated changes](MODIFICATIONS.md) complete the project and artwork
records. Retain these with the archived source, dependency inputs and notices.
A clean outside relink remains untested. See the [network source obligation](../contrib/android/release/NOTICE.md).
