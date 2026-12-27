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
release documentation and notices only. Use the **second commit** or the pinned
source archive for build inputs rather than a later documentation commit.

The archived source includes the documentation as it stood at the time of the build.
For current instructions and test results use this repository or the accompanying
notice and guide ZIP.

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

The product decision retains the bundled database for offline setup. No separate
SQL download is needed by the user. The project verified 16 native programs and
18 packaged notice files and reported no known prohibited patterns. The private
package check passed. The public check returned `WORLD_SEED_RIGHTS_UNCONFIRMED`.
The [recorded status](../contrib/android/world/world-seed.json) has no approval
basis. Keep this gate intact. A smaller unseeded build is not the tested APK.

The existing distribution review still distinguishes source availability from
permission to redistribute. Carry forward the recorded world content and SQL
rights question, MariaDB and OpenSSL static-link terms, historical StormLib
license scope, project license scope and artwork permission. The supplied
sources and instructions address source availability. Independent relinking by
an outside recipient has not been demonstrated. Network access to a modified
AGPL-covered program must be accompanied by the applicable source offer. No
public release or clearance is implied by this draft.
