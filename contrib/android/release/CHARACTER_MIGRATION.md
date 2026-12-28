# Move one character

Use **Character Management** to copy a character into an account on this server
or save a portable file. For a whole realm, including accounts and settings, use
[Backups](USER_GUIDE.md#7-backups). Keep both kinds of file private.

## Before importing

1. Keep the original dump unchanged. Use an individual character file exported
   by this app or a compatible MoP `.pdump`. A dump can have a `.sql` extension.
   The importer checks the structure. A full database export is unsuitable.
2. Finish setup, start the server once and create the destination account if needed.
   Stop the server safely. Make a backup of any progress you want to keep.
3. Go to **Accounts** or **Settings** and open **Character Management**.

## Import and check

1. Tap **Import Character** and select the file in Android's picker.
2. Verify the character, level and compatibility preview. Check the listed
   omissions and unknown items. Cancel if anything essential would be lost.
3. Tap **Choose the account**. Pick the destination and a valid unused name.
   You can accept a suggested name if the original is taken.
4. Tap **Import this character** and confirm. Wait for the persistence check.
   If interrupted, use **Check now** before attempting another import.
5. Start the server and log in with the destination account. Check the character,
   equipment, bags, spells, pets and important progression. Log out normally and
   verify the character again before disposing of any original file.

The import assigns new identifiers. It does not overwrite another character or
transfer login credentials or GM privileges. Legacy exports can omit quest
objective counters, daily and weekly status, temporary effects and spell charges.
Mail and attachments, guild relationships, auctions, battle pets and account-wide
achievements do not move. A title that needs an absent achievement may be lost.
See the [full limitations](USER_GUIDE.md#what-does-not-come-along).

## Export

With the server stopped, tap **Export Character**, select the account and
character, review the omissions and choose **Save file**. Select a new filename
in a private folder. Wait for the app to read back and verify the file. Export
leaves the original character in place. The file is unencrypted.

## Compatibility evidence

On December 27, 2026 the owner imported an actual EmuCoach MoP character on a
RedMagic 11 Pro, logged into the game, confirmed expected behavior and verified
export on `acd43ad`. This covers a real example. Server-specific tables, items
and other export versions can differ. It does not establish lossless conversion
of every field or compatibility with every server. No personal dump is included.

The released build also passed an Android export and reimport using disposable
characters. A duplicate name was rejected. A compatible headless client
verified login and persistence on the phone's server. See the
[device results](../../../release/README.md#what-was-tested).
