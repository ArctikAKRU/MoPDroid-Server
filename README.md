<p align="center">
  <img src="contrib/android/app/src/main/res/drawable-nodpi/mopdroid_server.png" width="164" alt="MoPDroid Server jade dragon emblem">
</p>

<h1 align="center">MoPDroid Server</h1>

<p align="center"><strong>Your own corner of Pandaria, running natively on Android.</strong></p>
<p align="center"><kbd>v0.1.0 Beta</kbd>　◆　<kbd>Android ARM64</kbd>　◆　<kbd>MoP 5.4.8 · 18414</kbd></p>
<p align="center">
  <a href="https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-arm64.apk"><strong>⬇ Download APK · ARM64 · 190.2 MiB</strong></a>　·&#x3000;
  <a href="https://github.com/ArctikAKRU/MoPDroid-Server/releases/tag/v0.1.0-beta">Release information</a>
</p>
<p align="center">
  <a href="#getting-started">Get started</a>　·&#x3000;
  <a href="#inside-the-app">Screenshots</a>　·&#x3000;
  <a href="#character-transfers">Character transfers</a>　·&#x3000;
  <a href="#tested-on-android">Device testing</a>　·&#x3000;
  <a href="https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots">Visit LoA ↗</a>
</p>

**MoPDroid Server lets you host a Mists of Pandaria 5.4.8 realm on an Android phone or tablet.** Play on the same device, connect from a computer on your home network, or invite a friend on the same Wi-Fi. Your characters, progress and world stay on the device hosting the server.

The APK runs the authentication server, world server and MariaDB database natively on ARM64. It also includes the tools that prepare maps and navigation data from your own game installation. Once setup is complete, you can play locally without an internet connection or a separate computer running the server.

**This is the server app.** You still need your own complete game files and a compatible game client to play. The client runs separately.

<p align="center">
  <a href="docs/images/screens/online.webp"><img src="docs/images/screens/online.webp" width="30%" alt="Local realm online with 50 active bots and 3.0 GB of memory in use"></a>
  <a href="docs/images/screens/game-data.webp"><img src="docs/images/screens/game-data.webp" width="30%" alt="Game data generation completed in 3 hours 31 minutes and 35 seconds"></a>
  <a href="docs/images/screens/characters.webp"><img src="docs/images/screens/characters.webp" width="30%" alt="Character Management showing a verified character export"></a>
</p>

<p align="center"><em>RedMagic 11 Pro · Live realm, completed extraction and character export</em></p>

## A heartfelt thank-you to LoA

**MoPDroid Server would not exist without [1LineAtaTime and the contributors to LoA-Pandaria-Playerbots](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots).**

When I log in on my phone and see other adventurers out in the world, I’m seeing the results of years of work by people in the server development community. Every quest that works, every creature that finds its way across the terrain, and every playerbot that joins a group depends on work that began long before this Android project.

The LoA team made their server core and playerbot work available as open source. That generosity made it possible to study how everything fits together, bring it to ARM64, and build an Android app around it. It also made one of my favorite parts of this project possible. Even when you're playing alone, you can have company in the world.

To **1LineAtaTime**, the **LoA-Pandaria-Playerbots contributors**, the **Legends of Azeroth** team, and everyone whose earlier work they built on, thank you. I’m deeply grateful that you shared what you built. If you enjoy MoPDroid Server, please take a moment to **[visit the original repository and give it a star](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots)**.

## Why I built it

I wanted to be able to pick up my phone, start a server, log in and continue leveling the same character wherever I happened to be. Early on, I could get a server running on Android, but starting it meant working through a Linux environment, managing a database and keeping several processes alive. Reproducing that setup on a second device was a project in itself.

The goal became simple. **Starting a realm should feel like opening an Android app.** Choose your game folder, let the phone prepare the files, create an account and play. The complicated part should happen once. The next time you want to play, your realm should be waiting for you.

That goal also shaped the backup and character transfer tools. If you change phones, you should be able to bring your realm with you. If you already have a favorite character on a compatible server, you should have a way to bring just that character.

## Inside the app

Select any screenshot to see it at full size.

<details>
<summary><strong>Starting a realm, creating accounts and choosing a playerbot target</strong></summary>

<p align="center">
  <a href="docs/images/screens/stopped.webp"><img src="docs/images/screens/stopped.webp" width="30%" alt="Home with the server stopped and verified game data"></a>
  <a href="docs/images/screens/accounts.webp"><img src="docs/images/screens/accounts.webp" width="30%" alt="Accounts with optional GM privileges"></a>
  <a href="docs/images/screens/playerbots.webp"><img src="docs/images/screens/playerbots.webp" width="30%" alt="Playerbots with the default target of 50"></a>
</p>

Start the server from **Home**, then open **Accounts** to create your login. **Playerbots** shows the configured target separately from the number of bots currently online.

</details>

<details>
<summary><strong>Settings, backups and moving to another device</strong></summary>

<p align="center">
  <a href="docs/images/screens/settings.webp"><img src="docs/images/screens/settings.webp" width="37%" alt="Settings destinations and background operation"></a>
  <a href="docs/images/screens/backups.webp"><img src="docs/images/screens/backups.webp" width="37%" alt="Offline backup, restore and transfer options"></a>
</p>

With the server stopped, open **Settings → Backups**. Tap **Backup now**, then **Export latest backup**. On the other device, use **Choose backup from another device**. Confirming replaces its accounts, characters and bots. The destination keeps its game files and settings.

</details>

<details>
<summary><strong>LAN play, database access and configuration files</strong></summary>

<p align="center">
  <a href="docs/images/screens/advanced.webp"><img src="docs/images/screens/advanced.webp" width="37%" alt="Advanced settings for LAN play, database information and background operation"></a>
  <a href="docs/images/screens/config.webp"><img src="docs/images/screens/config.webp" width="37%" alt="Configuration editor with earlier versions of both server files"></a>
</p>

Open **Settings → Advanced** for **Realm Network Settings** or **Server Config Files**. Stop the server before saving changes to `authserver.conf` or `worldserver.conf`. Use **Earlier versions** to recover a previous configuration.

</details>

## What you can do

| Feature | How it works |
| --- | --- |
| **Run a realm from your phone** | Start and stop the server from a dashboard that shows readiness, memory use, temperature and active playerbots. |
| **Populate the world** | LoA playerbots can quest, join groups and accompany you into dungeons. They run on the server alongside real players. |
| **Prepare game data on Android** | Generate maps, collision data and navigation meshes in the background, or import compatible data you already prepared. Follow progress from the notification while the screen is locked. |
| **Manage accounts** | Create ordinary player accounts or explicitly grant administrator privileges to a trusted account. |
| **Play over your LAN** | Host on one device and play from another. Switch back to local-only play when you're finished. The database stays private to the app. |
| **Protect your progress** | Keep local backups or export a portable backup to move your realm to another device. Restoring an older backup returns your realm to that point in time. |
| **Move a single character** | Preview an import, select a destination account, resolve a name conflict or export a character for later use. |
| **Tune your server** | Experienced users can search and edit the authentication and world server configuration files under Advanced settings while the server is stopped. |

## Character transfers

Use **Character Management** when you want to move one character into an existing realm. Use a **portable backup** when you want to move the whole server and its player progress.

A real EmuCoach character export was imported on a RedMagic 11 Pro and verified by logging in. Character export and reimport were also tested. Compatibility depends on the format and contents of each dump. A file ending in `.sql` can contain many different things, so use a supported single-character dump.

1. Tap **Stop server safely** on Home. Back up your destination realm and keep the original dump.
2. Open **Settings → Character Management**, tap **Import Character** and select the character file with Android’s file picker.
3. Review the preview and any unsupported items. Choose the destination account and resolve any name conflict.
4. Confirm the import, restart the server, then log in and check your equipment, bags, spells, pets and quest log.

Custom items that don't exist on the destination server may be left out. Temporary buffs are cleared. Some older dumps omit individual quest counters, the active pet selection and account-wide collections. The importer cannot recover information the source server never exported.

To move a character out, stop the server, open **Character Management**, tap **Export Character**, select the character and save the file somewhere private. Keep backups and character dumps out of public bug reports.

## Tested on Android

The primary test device was a **RedMagic 11 Pro**. These observations come from development and beta testing on that phone. They are useful for planning your first run, especially if you intend to run the game client on the same device.

| Measurement | Observed on the test phone |
| --- | --- |
| Full game data preparation | 3 hours, 31 minutes, 35 seconds |
| Server memory after settling | 3.3–3.6 GiB across native server processes with 50 active playerbots (v0.1.0 Beta) |
| Continuous play test | Over an hour of stable operation |
| Connection tests | Same-device login and local network multiplayer |
| Data management | Portable backup and restore, EmuCoach import, character export and reimport |

For the server and game client on the same device, we recommend **12 GB of RAM or more**. An 8 GB device may work, but we haven’t validated it. Setup time varies with processor speed, storage and cooling. See the [test results by build](release/README.md#what-was-tested).

## Where the project goes next

The first beta focuses on a dependable first launch, reliable everyday play and keeping your progress safe across sessions. Future work will be guided by reports from players and significant improvements in the upstream LoA project.

If you try it, [tell us how it went](https://github.com/ArctikAKRU/MoPDroid-Server/issues). The most useful feedback is **which device you used, your Android version, your game locale, what you tried and what happened**. For performance reports, include your playerbot count and whether the client ran on the same device. Please remove personal information from screenshots and logs.

## Getting started

### 1. Download and install

**MoPDroid Server v0.1.0 Beta · Android ARM64**

**[Download MoPDroid Server v0.1.0 Beta APK](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-arm64.apk)** · 190.2 MiB<br>
[Release information](https://github.com/ArctikAKRU/MoPDroid-Server/releases/tag/v0.1.0-beta) · [APK checksum](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-arm64.apk.sha256)

You’ll need an ARM64 phone or tablet running Android 11 or newer, a complete **Mists of Pandaria 5.4.8 installation (build 18414)** and room for the original files, generated data and database. Keep the device plugged in during the first setup.

The app recognizes enUS, enGB, deDE, esES, esMX, frFR, koKR, ruRU, zhCN and zhTW. Physical testing covered enUS and enGB.

Download the APK to the device that will host the realm. Open it and follow Android’s installation prompts. If Android asks for permission to install from your browser or file manager, allow it for the installation. You can turn that permission off afterward.

### 2. Prepare your realm

Open **MoPDroid Server** and follow the battery optimization guidance so Android can keep the setup running in the background.

- **First time here?** Choose **Generate from MoP 5.4.8 folder** and select the game installation folder containing the `Data` directory. The app reads your archives and builds the maps, collision files and navigation meshes that creatures and playerbots use to move around the world.
- **Already have compatible extracted server files?** Choose **Import existing server data** and select the folder containing DBC/DB2 files, Maps, VMaps and MMaps. This saves the time needed to generate it again. A character dump belongs in Character Management later.

Check **Settings → Game data** for free space before generating. The app needs room for a temporary copy of the game files plus working space. The RedMagic estimate was about 12 GB **in addition to the copy**.

On the test phone, generation took about **3½ hours**. Starting it before bed is a good option. You can lock the screen and follow the notification. Once game data is verified, let the app initialize its database.

### 3. Start the server and create an account

On **Home**, tap **Start server**. Wait for **Online** and **Readiness: Ready**. Open **Accounts**, enter a username and password, then tap **Create game account**. Leave the GM option unchecked for ordinary play. Use a unique password for this realm.

### 4. Connect and play

Open your compatible 5.4.8 client. For a Windows client running on the same Android phone, the tested setup used Winlator. The server itself runs directly on Android.

| Where you play | Address to use in the game client |
| --- | --- |
| On the device hosting the server | `127.0.0.1` |
| On another device on the same Wi-Fi | On the host, open **Settings → Advanced → Realm Network Settings**, enable LAN mode, apply the detected local address and restart the server. Use that address on the second device. |

For a client configured through `WTF/Config.wtf`, close the game first and update the existing realmlist entry. For same-device play, use the following line.

```text
SET realmlist "127.0.0.1"
```

For LAN play, replace `127.0.0.1` with the host’s local address. Log in with the account you created in MoPDroid Server, select your realm and create a character.

When you finish playing, log out of the game and use **Stop server safely** on the dashboard. Next time, start the server and log back in. Your prepared maps and character progress stay on the device.

### Source and licenses

[Download the corresponding source](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-0.1.0-beta-source-69d3b0a.tar.gz) · [Dependency sources](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-dependencies.tar) · [Notices and licenses](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-notices.zip)

<details>
<summary>Documentation, source and third-party notices</summary>

- [Installation, LAN setup, backups and upgrades](contrib/android/release/USER_GUIDE.md)
- [Character migration guide](contrib/android/release/CHARACTER_MIGRATION.md)
- [Release notes and limitations](contrib/android/release/RELEASE_NOTES.md) · [Changelog](CHANGELOG.md)
- [Verified build, device results and SHA-256](release/README.md) · [Build and relinking instructions](contrib/android/release/BUILDING.md)
- [Project license and artwork](contrib/android/release/PROJECT-LICENSE.md) · [Dated source changes](release/MODIFICATIONS.md)
- [Upstream credits](THANKS.md) · [Original README](UPSTREAM-README.md) · [Licensing and attribution](contrib/android/release/NOTICE.md) · [Third-party notices](LICENSES/README.md)

</details>

### Disclaimer

MoPDroid Server is an independent, community-developed project and is not affiliated with, endorsed by, or sponsored by Blizzard Entertainment.

World of Warcraft, Mists of Pandaria, and related names are the property of their respective rights holders. Third-party names are used solely for identification and compatibility purposes.

Users must provide their own compatible game files. No original Blizzard client assets are included.

<p align="center">◆　<strong>Welcome to Pandaria.</strong>　◆</p>
