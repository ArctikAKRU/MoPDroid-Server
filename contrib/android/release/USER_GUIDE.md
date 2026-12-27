# User guide

For MoPDroid Server 0.1.0 Beta. Words in **bold** are the names on the screen.

## 1. Install

1. Copy the APK to the device and open it. Android asks once whether this source
   may install apps.
2. Compare the SHA-256 of the file with the one in the release notes before you
   install it.
3. Open the app and allow notifications. While the server runs or game data is
   generated, a notification shows it.
4. Follow the advice about the battery: open the app's page in the Android
   settings, tap Battery and choose Unrestricted. Without that, Android may end the
   server when you switch to the game.

The app never starts the server on its own, neither after installation nor after
the device has been switched on.

## 2. Prepare the game data

The server reads tables, maps, solid objects and movement maps that are made from
your own client files. There are two ways.

### From your client folder

1. Copy your complete 5.4.8 client folder to the device, or connect a drive that
   Android can open. The app needs the folder that contains `Data`.
2. In the app choose **Generate from MoP 5.4.8 folder** and select that folder.
3. If the folder has several languages, choose one.
4. The app checks the folder and says how much space is needed. Tap **Copy and
   validate**: it copies the archives it needs into its private storage and checks
   the copy.
5. When it says that the game files are verified, tap **Extract game data on phone**.
   The app does not begin with this by itself.

This takes hours, and most of it is the movement maps. The estimated time ends with
them; the final checks and the database come after it. Keep the device on its
charger and let it cool. You can leave the app. **Pause extraction** and
**Resume extraction** work at any time; finished maps are kept after an interruption. If the device gets
too hot, the app pauses by itself.

Your client folder is only read, never changed.

If a file in it is missing or damaged, the app stops and names the archive. It
does not go on with a gap or with an older file. Replace that archive from a sound
copy of the same client and choose the folder again.

### From data you already have

**Import existing server data** takes a folder with data that was generated from build
18414 (`dbc`, `maps`, `vmaps`, `mmaps`, `cameras`). The app copies it and checks every
file.

To take the generated data to another device, use **Copy game data to a folder**
under **Check and repair game data**. It contains only game data: no accounts, no
characters, no passwords.

## 3. The database

The app creates its own private database after the game data is ready. If the app has
the world content built in, it fills the database by itself; nothing has to be chosen.

An app without built-in world content asks for a server database package: choose
**Import server database package (.zip)** and select the ZIP, with the server stopped.

- The one that was tested is `playerbot-ci-database.zip` of the
  [LoA-Pandaria-Playerbots](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots)
  release `ci-playerbot` of 14 December 2026. That release can be replaced under the
  same name, so compare the SHA-256 of the file:
  `bb1ba2304f96a121a131481a0541383a9d0d611b9df9a8e5197cb5bdb2206ada`
- The app does not know other versions. It refuses a `world.sql` it cannot read
  safely, but a different one that it accepts may not fit the server.
- It uses only `world.sql`. `auth.sql`, `characters.sql` and `playerbots.sql` may be in
  the ZIP and are not read; any other file or folder in it is refused.
- It needs about 1.6 GB of free space. After an interruption tap **Continue import**;
  the file does not have to be chosen again. What was imported stays.

A new database contains no player account and no administrator.

## 4. Start and play

1. **Home**, **Start server**. The first start can take several minutes because
   the bots are created. Wait until Home says that the server is ready; it checks seven
   things, among them a real connection to both game ports.
2. **Create first account** on Home, or **Accounts**, **Create game account**. Name
   and password have 1 to 16 characters.
3. **Make this a GM account** gives the account full administrator rights in the
   game. Leave it empty for a normal player.
4. In your client set the login address to the one Home shows. For a client on the
   same device that is `127.0.0.1`: `SET realmlist "127.0.0.1"` in `WTF/Config.wtf`.
5. Log in with the account you created.

**Stop server safely** ends the server and saves everything. Use it before you
switch the device off.

If Android ends the app while the server runs, the server is started again up to
three times in an hour. You have to log in again; what the server had saved is
still there.

## 5. Friends in your local network

A new installation can only be reached from the same device. To change that, stop
the server and open **Settings**, **Advanced**, **Realm Network Settings**:

- **This device only**: the default.
- **Local network (LAN)**: other devices in the same Wi-Fi, hotspot or cable
  network can log in with the address that is shown.

Only do this in a network you trust. The protocol of the game is old and does not
protect against others in the same network, and everyone there can reach the login. The app opens nothing
to the internet and does not change your router; please do not forward these ports.
The database can never be reached from outside the app.

The address of a phone can change. The app then refuses to start and asks you to
choose again. All devices, also the phone itself, use the same address.

## 6. Settings

- **Playerbots**: how many bots there are. A new installation has 50. Every bot
  costs memory and battery.
- **Server configuration**: ports, and stopping when idle or at a low battery.
- **Advanced**, **Server Config Files**: `authserver.conf` and `worldserver.conf` as
  text. What you write stays as it is, also comments. Lines that protect the
  installation can be read but not changed. Every change keeps a copy of the file
  before it.

## 7. Backups

Under **Backups**, with the server stopped:

- **Backup now** saves accounts, characters and bots in the app.
- **Restore latest backup** replaces everything the server has now by the latest
  usable backup. Accounts, characters and bots as they became after that backup are
  gone, and no copy of them is made. A backup made just before does not help, as it
  would then be the latest one.
- **Export latest backup** writes a ZIP to a place you choose. Do this from time to
  time: **if you uninstall the app or clear its data, everything inside it is gone,
  also the backups.**
- **Choose backup from another device** takes such a ZIP. Its accounts, characters
  and bots replace those on this device after you confirm. Only here the app makes a
  backup of this device first.

The exported ZIP is not encrypted. It holds everything the server knows about your
accounts and characters, among it the password verifiers, and also the server's
settings with the passwords of its private database. Whoever has the file has all of
that: keep it in a private place, not in a shared folder, and never publish it or
attach it to a question or an error report. It does not contain game data.

## 8. Move a single character

**Character Management** brings one character from a file into one of your accounts, or
saves one as a file. You find it under **Settings** and on the page **Accounts**. The
server has to be stopped. For everything at once use a backup, see section 7.

### Import

1. Tap **Import Character** and choose the file. The app reads `.pdump` files, which
   servers of this kind write with their command `.pdump`, also if the name ends in
   `.sql`, and files it has saved itself. The content decides, not the name.
2. Look at the preview. It shows who the character is, what it carries and what does
   not come along. Every item this server does not have is listed with its number and
   quantity.
3. Tap **Choose the account**, and give the character another name if you like. If its
   name is taken, a free one is suggested.
4. Tap **Import this character** and confirm. Until then nothing is changed, and
   **Cancel** ends it.

The character is stored completely or not at all. No other character, item or account
is changed, and your file stays as it is. If the app was ended in the middle, it says
that the end of the import was not seen: tap **Check now**, and it looks whether the
character is there.

### Export

1. Tap **Export Character**, then choose the account and the character.
2. Read what is not in the file, tap **Save file** and choose a place.

The app reads the saved file back before it says that it is saved. The character stays
where it is. The file holds what the character is and has, also its interface
settings, but no password and no administrator rights. It is not encrypted.

### What does not come along

- Never: administrator rights, mail and what is attached to it, friends, guild, auctions,
  battle pets, and achievements that belong to the whole account. If a title needs one
  of these achievements, the server takes the title away at the first login. Empty your
  mailbox before you export.
- Mounts and companions of the whole account are saved with the character and belong to
  it afterwards.
- From a `.pdump` file also not: counters of quest objectives (a quest in progress may
  begin again), daily and weekly quests, spell charges and temporary effects. The file
  does not have them.
- Items, spells, quests and achievements this server does not know.

The app refuses a file that is cut off, damaged or changed by hand, and one from a
server whose tables are different. A `.pdump` file ends with an empty line. If a text
editor has removed it, the app takes the file for cut off: add the empty line again.

## 9. Updates

Install the newer APK over the old one; do not uninstall first. Android accepts it
only if it is signed with the same key. Game data, accounts and settings stay.
Make and export a backup before you update.

## 10. If something does not work

Every error has a code and says what to do next. The most frequent ones:

| Message | Meaning |
| --- | --- |
| `MISSING_UPDATE` | An update archive is missing in your client folder; its name is shown |
| `SOURCE_PROBLEM` | An archive is damaged; its name is shown |
| `AUTH_PORT_IN_USE`, `WORLD_PORT_IN_USE` | Another app, perhaps another copy of this server, uses the port. Stop it there |
| `WORLD_CONTENT_MISSING` | The server database package has not been imported yet |
| `LAN_ADDRESS_MISSING` | The device no longer has the chosen address |
| `CHARACTER_FILE_INCOMPLETE` | The end of the character file is missing, or only its last empty line |
| `CHARACTER_LAYOUT_UNSUPPORTED` | The character comes from a server of another kind or game version |
| `CHARACTER_IMPORT_UNCERTAIN` | The end of an import was not seen. Tap **Check now** first |

**Copy redacted diagnostics** under **Advanced**, **Diagnostics** copies a report without passwords,
account names and file contents. Read it before you send it to someone.

## 11. What it cannot do

- No guarantee that Android lets it run. Some manufacturers end apps in the
  background whatever the settings say.
- Not a public server: there is no protection against attacks from the internet.
- Only client build 18414.
- The world is as complete as the server project behind it. Quests, bosses and
  spells can be missing or behave differently.
