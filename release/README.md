# MoPDroid Server v0.1.0 Beta • release record

[Download the signed APK](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-arm64.apk) · [Release files](https://github.com/ArctikAKRU/MoPDroid-Server/releases/tag/v0.1.0-beta) · [Checksums](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/SHA256SUMS)

This is the first Android ARM64 public beta. This page supersedes the pre-test status
and hardware guidance recorded in the original build and notices archives.

## Artifact identity

| Field | Verified value |
|---|---|
| APK | `MoPDroid-Server-v0.1.0-beta-arm64.apk` · 199,437,033 bytes · 190.2 MiB |
| SHA-256 | `b2fe8e131fea392cb661e0e4201489053018093984185e079db1ce3afb0bdc9f` |
| Package | `org.loa.companion.preview25` · `0.1.0-beta` · version code 2 |
| Certificate SHA-256 | `7ce0808e1cf183fbdb16bf52a868a6e4bff7b5e73f1b72f20e9468ec11c0b8f9` |
| Original commit embedded in the APK | `69d3b0a3e830b43ef5e097a36747614c1ba277ce` |
| Original tree | `15dc02ca5e4d88233a766a70eb407598b75f3983` |
| Exact corresponding source snapshot here | [98ec0bc](https://github.com/ArctikAKRU/MoPDroid-Server/tree/98ec0bc783d025c4ceaa0dda14ae153f3f1a00fe) |
| Upstream | [LoA-Pandaria-Playerbots 4a7aeac](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots/tree/4a7aeac2d3fe945affb8288adc1da8647e5fc417) |
| Android | 11+ (API 30), target 34, ARM64 only |
| World seed SHA-256 | `9b817b2d29577fc778138a9ae15d5230b7c5e3fe66969dfa0ae397e46ac17b15` |

The installed APK and release file have the same SHA-256. The
[entry index](provenance/apk-entries.sha256) records all 1,164 package entries.
The permanent RSA 3072-bit
certificate is valid through May 2054. Future updates must preserve the app ID
and signer and increase the version code. No private signing material is in this
repository. A build signed by someone else cannot update the installed app.

## Source traceability

The [exact source commit](https://github.com/ArctikAKRU/MoPDroid-Server/tree/98ec0bc783d025c4ceaa0dda14ae153f3f1a00fe) contains the exported
files and executable modes from development revision `69d3b0a`. The standalone
history includes this commit as a parent of the release merge. The public
tag also includes the illustrated README, notices, guides and evidence.
The export maps the original README to `UPSTREAM-README.md` and the Android
release README to the root. See the [export inventory](../UPSTREAM-BASE.txt).

[Project source](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-0.1.0-beta-source-69d3b0a.tar.gz) · [All dependency inputs](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-dependencies.tar) · [Notices and licenses](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-notices.zip)

The [revision index](provenance/history.tsv) records the 337 available revisions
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
| Signed beta on RedMagic 11 Pro | Same-key update preserved accounts, characters, settings and prepared data. Five supervised restarts reached 7/7 readiness with 50 active bots. The dashboard reached verified status within 158–196 seconds of Start in those samples (median 169 seconds). Realm availability refreshed about 20–26 seconds after the listeners appeared. |
| Sustained run | Unchanged native processes over 21 min 35 s. Combined proportional memory was 3,423–3,700 MiB. Battery temperature was 32–34 °C. These are observations on one device. |
| Character Management | Export, duplicate-name rejection and reimport on Android with disposable characters. A headless client connected to the phone's server and checked login and persistence. |
| Isolated Android checks | Fresh database initialization and backup/restore in a separate test app using the same native programs and seed. |
| Earlier owner testing | Real EmuCoach character import, in-game login and character export on the preceding build. Previous builds covered enUS and enGB setup, LAN play, GM commands and background operation. One full extraction took 3 h 31 min 35 s. The four extractors are unchanged and full extraction was not repeated for this update. |
| Host tests | 45/45 regression checks passed. The automated package review verified the release payload, 16 native libraries, source revision and license inventory. |

For the server and game client on the same device, we recommend **12 GB of RAM or more**. An 8 GB device may work, but we haven’t validated it.

## Reproduction and distribution status

Download the signed APK, its checksum, the exact source archive, the dependency
archive, the notice bundle and `SHA256SUMS` from the [release](https://github.com/ArctikAKRU/MoPDroid-Server/releases/tag/v0.1.0-beta). Verify the
hashes before opening files. The dependency TAR contains all seven original
archives at the paths specified in [sources.json](../contrib/android/sources.json).
See [building and relinking](../contrib/android/release/BUILDING.md) and
[the license index](../LICENSES/README.md).

The [database policy](../contrib/android/world/PROVENANCE.md) retains the
bundled LoA seed for offline use. The audit reports `WORLD_SEED_RIGHTS_UNCONFIRMED`
as an advisory after checking integrity and provenance. Redistribution rights
remain unconfirmed. Review any change in origin, terms or distribution requirements.

The [linking review](MS-06.md) records the GPLv2 election for wolfSSL 5.9.4
in MariaDB 11.8.10 and its clients. The independent game programs retain
OpenSSL 3.5.10. The database stays on its private Unix socket.
The [StormLib 8.10 policy](../doc/ANDROID_LICENSING_AUDIT.md#standing-stormlib-810-policy)
records a non-blocking historical advisory. Preserve the original evidence
and notices without asserting explicit historical permission.
The [project declaration](../contrib/android/release/PROJECT-LICENSE.md)
and [dated changes](MODIFICATIONS.md) complete the project and artwork
records. Retain these with the archived source, dependency inputs and notices.
A clean outside relink remains untested. See the [network source obligation](../contrib/android/release/NOTICE.md).
