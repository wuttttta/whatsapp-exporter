[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="60">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/wuttttta/whatsapp-exporter)

Tap the badge on your phone to add the app to [Obtainium](https://obtainium.imranr.dev/); it then
updates itself from this repo's releases. Or install the APK from the
[latest release](https://github.com/wuttttta/whatsapp-exporter/releases/latest) by hand.

# Chat Exporter (whatsapp-exporter)

WhatsApp's own "Export chat" does one conversation at a time. This Android app exports **all
your chats at once**, on the phone, with no computer and no root. It decrypts WhatsApp's own
end-to-end encrypted backup (`msgstore.db.crypt15`) with your 64-digit key, reads the message
database and writes every chat as **HTML** (readable on the phone), **JSON** and **TXT**.
Photos, videos, voice notes and documents can be copied in too.

> **Unofficial.** Not made by, affiliated with or endorsed by WhatsApp or Meta. "WhatsApp" is
> their trademark and is used here only to say which app's backups this reads.

## How to use

1. **In WhatsApp:** Settings › Chats › Chat backup › End-to-end encrypted backup › Turn on, and
   choose **"Use 64-digit encryption key instead"**. Write the key down. Then tap **Back up**.
   This writes `msgstore.db.crypt15` to `Android/media/com.whatsapp/WhatsApp/Databases/`.
2. **In this app:** tap *Choose the WhatsApp folder*. The picker opens near the right place: go to
   **Android › media › com.whatsapp › WhatsApp** and tap *Use this folder*. The app lists the
   backups it finds there (the newest first). You can also pick just the backup file.
3. Type or paste the 64-digit key (spaces are fine), or load it from a text file or from
   WhatsApp's `encrypted_backup.key`.
4. Choose the formats, whether to copy media, and whether to show names from your contacts.
5. Tap **Export all chats** and choose where to save: a new folder `WhatsApp export <date>` inside
   a folder you pick (for example Documents), or a ZIP file. When it is done, the app says
   where it went and lets you browse the chats in the app.

## Android versions and the folder picker

The app has no storage permission. It reads and writes only through the system folder picker
(Storage Access Framework), where you choose the folders.

- **Android 11 and newer** (including Android 14 on the Galaxy A34): the picker refuses the
  storage root, `Download`, `Android/data` and `Android/obb` as folders, but **allows
  `Android/media`**, which is where current WhatsApp keeps `WhatsApp/Databases` and
  `WhatsApp/Media`. Pick `Android/media/com.whatsapp/WhatsApp` (WhatsApp Business:
  `Android/media/com.whatsapp.w4b/WhatsApp Business`). Picking the `Databases` folder also works,
  but then media can't be copied.
- **Android 10 and older**: any folder can be picked. Older WhatsApp versions kept their folder at
  the top of the storage (`/WhatsApp`): pick that, or the storage root. The app looks in all these
  places.
- If a picker on some phone won't open the folder, use *Or pick the backup file itself*. Most file
  pickers can open a single file there.

## Privacy and security

- **Fully offline:** the APK does **not** request the INTERNET permission. The manifest removes
  it even if a library asked for it, and every CI build checks the built APK with `aapt2` and
  fails if it is there. The key and the chats never leave the phone.
- The key is **not stored** unless you tick *Remember the key on this phone*. If you do, it is
  saved only after it has opened a backup, encrypted with an AES-256-GCM key kept in the
  **Android Keystore**. *Forget the saved key* deletes both.
- The decrypted database and temporary files live in the app's private `no_backup` storage, and
  are **deleted when the export ends**: on success, on error and on cancel. Leftovers from a run
  that was killed are deleted the next time the app starts. A half-written export is deleted too.
- App backups and device-to-device transfer are off (`allowBackup=false` and data-extraction
  rules), so neither the saved key nor anything else goes to a cloud backup.
- The app never logs the key or message text (release builds also strip all `android.util.Log`
  calls).
- Exports contain other people's messages. The app, every exported page and the README in the
  export say so in one line.
- Contact names (optional) are read from the phone's contacts during the export and not stored.

## What an export contains

```
index.html           list of chats; open it in any browser
chats.json           the same list, for programs (and the app's chat browser)
README.txt
html/<chat>.html     each chat; long chats are split into pages of 2000 messages (<chat>-2.html …)
json/<chat>.json     each chat as JSON: time, sender, text, caption, media, reply, reactions, location, contacts
txt/<chat>.txt       each chat as plain text, one line per message
calls.html|json|txt  the call log
stats/daily.json     messages sent and received per day, overall and per chat: counts only, no text
media/…              copied media (only if chosen), same sub-folders as WhatsApp's Media folder
vcards/…             shared contact cards
```

Formats for other programs (`chats.json` says `"format": "whatsapp-exporter/1"`; a field rename
would bump it to `/2`):

- `json/<chat>.json`: `{"name","jid","type","note","messages":[…]}`, `type` being `private`, `group`,
  `broadcast`, `status`, `channel` or `other`. Each message has `id`, `timestamp` (ms), `time`
  (ISO 8601 with the phone's offset), `from_me`, `type`, and when present `system: true`,
  `deleted: true`, `sender`, `sender_jid`, `text`, `caption`, `media`, `quoted`, `location`,
  `reactions`, `vcards`. Line layout: line 1 is the header up to `"messages":[`, then one message
  per line (from the second on, starting with a comma), and the last line is `]}`.
- `stats/daily.json` (always written, even without JSON):
  `{"format":"whatsapp-exporter-daily/1","time_zone":"…","days":{"YYYY-MM-DD":{"sent":n,"received":n}},"chats":[{"name","type","file","days":{…}}]}`.
  Days are local dates, ascending. A message counts unless it is a system line; deleted messages
  count. The `days` totals leave out status updates and broadcast lists (whose messages also appear
  in the individual chats); `chats` lists every chat with its own days.

HTML pages are self-contained: inline styles, no scripts, nothing loaded from the internet. They
follow the phone's dark mode. Times are in the phone's time zone.

**Names:** WhatsApp's message database (`msgstore.db`) has group names but **no names for private
chats or group members**; those live in a separate database that isn't in the backup. Without
contact names the export shows phone numbers. With *Show names from my contacts* the app matches
numbers to your phone's contacts. Chats keyed by WhatsApp's newer privacy IDs (LIDs) are mapped
to phone numbers through the database's `jid_map` table when it has them.

## Big backups

Everything streams, so memory use does not grow with the backup:

- Decryption reads the file in 256 KB pieces through AES-GCM (BouncyCastle's streaming GCM; the
  standard Android/Java GCM ciphers keep the whole ciphertext in memory until the end) and
  decompresses as it goes. Only the database file is written, to private storage.
- Export goes one chat at a time and reads messages 500 row ids at a time. Each chat goes to
  temporary files first and then into the folder or ZIP, one file at a time.
- Progress is shown in bytes while decrypting and in messages while exporting. The screen stays
  on during an export. Keep the app open: Android may stop an app in the background.
- Free space needed: about 3 to 4 times the size of `msgstore.db.crypt15` (the decrypted database
  is larger than the compressed backup), plus the size of the export.

## Status: written vs verified

| | |
|---|---|
| **Verified here (CI and locally)** | crypt15 decryption and the full export, by unit tests on a synthetic backup (below): byte-exact decryption, odd read sizes, multi-MB streaming, wrong key, truncated or tampered files, crypt14 and password backups refused with an explanation; every chat in HTML, JSON and TXT, pagination, media copying, ZIP output, cancel and temp-file cleanup. The APK builds and is checked for the INTERNET permission. |
| **Verified with the reference tools** | The synthetic backup decrypts byte for byte with wa-crypt-tools' `wadecrypt` (hex key and key file), and whatsapp-chat-exporter's `wtsexporter -a -k … -b …` parses it (all 2367 messages, reactions, media, vCards, calls). So the test fixture matches what those tools expect. |
| **Not yet verified on a real phone** | Everything that touches Android: the folder picker on `Android/media`, the backup list, reading a real backup over SAF, writing the export folder or ZIP, Keystore storage, contacts, the in-app chat viewer, speed on large backups. To be tested by rod on a Galaxy A34 (Android 14). |
| **Not yet verified on a real backup** | Real WhatsApp databases have more message types and columns than the fixture. Queries only use columns that exist (they check the schema first), and unknown message types show as "(unsupported message type N)" rather than disappearing. |

## Limitations

- Only **crypt15** backups made with the **64-digit key**. crypt14 and older backups (not
  end-to-end encrypted) keep their key in WhatsApp's private storage, which needs root. Password
  and passkey backups use a key the app can't derive; switch WhatsApp to the 64-digit key.
- Only the current database layout (the `message` table, WhatsApp 2022 and later).
- Polls, view-once contents, payments and some newer message types appear as placeholders.
- Media that WhatsApp has deleted or never downloaded is listed but can't be copied.
- Copying media through the Storage Access Framework is slow for tens of thousands of files.
- No QR-code import of the key yet (text file and `encrypted_backup.key` work).

## How it works, and credits

- Decryption follows **[wa-crypt-tools](https://github.com/ElDavoo/wa-crypt-tools)** by ElDavoo
  (GPL-3.0). From it: the crypt15 layout (a varint-sized protobuf header carrying the IV, then
  AES-256-GCM of the zlib-compressed database, the tag, and an MD5 of everything before), the
  key derivation (HMAC-SHA256 over the root key, then "backup encryption"), multi-file backups
  without an MD5, and the key file format. See `core/.../crypto/Crypt15.kt`.
- Message parsing follows **[WhatsApp-Chat-Exporter](https://github.com/KnugiHK/Whatsapp-Chat-Exporter)**
  by KnugiHK (MIT). From it: the Android queries, LID mapping through `jid_map`, captions,
  transcriptions, system messages, reactions, vCards and the call log. See
  `core/.../export/WaDatabase.kt`.
- [BouncyCastle](https://www.bouncycastle.org/) (MIT-style license) for streaming AES-GCM.

Because it ports GPL-3.0 code, **this app is GPL-3.0** (see `LICENSE`).

## Code layout

- `core/`: plain Kotlin/JVM, no Android. Contains `crypto/` (key parsing, crypt15 decryption),
  `export/` (reading msgstore.db, HTML/JSON/TXT writers, folder and ZIP sinks) and `db/` (the small
  SQL interface). Its tests run on any JDK: `./gradlew -PcoreOnly :core:test` (the flag skips
  the Android app, for machines without an Android SDK).
- `app/`: the Android app (Compose): folder picker and backup discovery (`Saf.kt`), the export
  run (`ExportViewModel.kt`), Keystore, contacts and SQLite glue (`Platform.kt`), and the chat
  viewer (`ExportFilesProvider.kt` serves an export folder to a WebView as `content://` URLs,
  which needs no network).

### The test backup

`core/fixtures/make_fixture.py` builds `core/src/test/resources/msgstore.db`: a small database
with WhatsApp's current schema and **invented people and messages only**, never real chats. It
encrypts the database as `msgstore.db.crypt15` with a published test key
(`test_key.txt`) and also writes it as `encrypted_backup.key`. It is written independently of
the Kotlin decryptor, in Python with `cryptography`, so the tests compare two implementations.

## Signing

`signing/release.p12` is committed. It is a throwaway key that only identifies this sideloaded
app to itself, so updates install in place. It is not a secret, as in this account's other
Obtainium-distributed apps. CI (`.github/workflows/release.yml`) builds, tests and signs on every
push to `main`, and attaches the APK to a GitHub Release, which Obtainium tracks.
