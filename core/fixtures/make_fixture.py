#!/usr/bin/env python3
"""
Builds the synthetic test backup in core/src/test/resources/:

  msgstore.db            a small SQLite with WhatsApp's current ("message" table) schema,
                         invented people and messages only
  msgstore.db.crypt15    that database encrypted as WhatsApp does, with TEST_KEY_HEX
  encrypted_backup.key   TEST_KEY_HEX as WhatsApp's own key file (Java-serialized byte[32])

The crypt15 layout follows wa-crypt-tools (lib/db/db15.py, lib/key/key15.py, lib/utils.py):
  varint(len(header)) | header (BackupPrefix protobuf) | AES-256-GCM(zlib(db)) | tag(16) | md5(16)
with the AES key = HMAC-SHA256(HMAC-SHA256(zeros32, root), b"backup encryption" + b"\\x01").

This is written independently of the Kotlin decryptor on purpose, and its output was checked
with the reference tools: `wadecrypt <key> msgstore.db.crypt15 out.db` (wa-crypt-tools) and
`wtsexporter -a -k <key> -b msgstore.db.crypt15` (whatsapp-chat-exporter).

Needs: python3 with the `cryptography` package. Run from anywhere; it is deterministic.
"""
import hashlib
import hmac
import os
import sqlite3
import zlib
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

TEST_KEY_HEX = hashlib.sha256(b"whatsapp-exporter synthetic test key").hexdigest()
IV = bytes(range(0x10, 0x20))
OUT = Path(__file__).resolve().parent.parent / "src" / "test" / "resources"

BASE = 1767261600000  # 2026-01-01T10:00:00Z, in ms like WhatsApp's own timestamps
MIN = 60_000

SCHEMA = """
CREATE TABLE jid (_id INTEGER PRIMARY KEY AUTOINCREMENT, user TEXT NOT NULL, server TEXT NOT NULL,
  agent INTEGER, device INTEGER, type INTEGER, raw_string TEXT);
CREATE TABLE jid_map (lid_row_id INTEGER PRIMARY KEY NOT NULL, jid_row_id INTEGER NOT NULL, sort_id INTEGER NOT NULL DEFAULT 0);
CREATE TABLE chat (_id INTEGER PRIMARY KEY AUTOINCREMENT, jid_row_id INTEGER UNIQUE, hidden INTEGER,
  subject TEXT, created_timestamp INTEGER, display_message_row_id INTEGER, last_message_row_id INTEGER,
  archived INTEGER, sort_timestamp INTEGER);
CREATE TABLE message (_id INTEGER PRIMARY KEY AUTOINCREMENT, chat_row_id INTEGER NOT NULL, from_me INTEGER NOT NULL,
  key_id TEXT NOT NULL, sender_jid_row_id INTEGER, status INTEGER, broadcast INTEGER, recipient_count INTEGER,
  participant_hash TEXT, origination_flags INTEGER, origin INTEGER, timestamp INTEGER, received_timestamp INTEGER,
  receipt_server_timestamp INTEGER, message_type INTEGER, text_data TEXT, starred INTEGER, lookup_tables INTEGER,
  message_add_on_flags INTEGER, sort_id INTEGER NOT NULL DEFAULT 0);
CREATE INDEX message_chat_id_index ON message (chat_row_id, sort_id);
CREATE TABLE message_media (message_row_id INTEGER PRIMARY KEY, chat_row_id INTEGER, autotransfer_retry_enabled INTEGER,
  multicast_id TEXT, media_job_uuid TEXT, transferred INTEGER, transcoded INTEGER, file_path TEXT, file_size INTEGER,
  suspicious_content INTEGER, trim_from INTEGER, trim_to INTEGER, face_x INTEGER, face_y INTEGER, media_key BLOB,
  media_key_timestamp INTEGER, width INTEGER, height INTEGER, has_streaming_sidecar INTEGER, gif_attribution INTEGER,
  thumbnail_height_width_ratio REAL, direct_path TEXT, first_scan_sidecar BLOB, first_scan_length INTEGER,
  message_url TEXT, mime_type TEXT, file_length INTEGER, media_name TEXT, file_hash TEXT, media_duration INTEGER,
  page_count INTEGER, enc_file_hash TEXT, partial_media_hash TEXT, partial_media_enc_hash TEXT,
  is_animated_sticker INTEGER, original_file_hash TEXT, mute_video INTEGER DEFAULT 0, media_caption TEXT,
  raw_transcription_text TEXT);
CREATE TABLE message_quoted (message_row_id INTEGER PRIMARY KEY, chat_row_id INTEGER NOT NULL,
  parent_message_chat_row_id INTEGER NOT NULL, from_me INTEGER NOT NULL, sender_jid_row_id INTEGER, key_id TEXT NOT NULL,
  timestamp INTEGER, message_type INTEGER, origin INTEGER, text_data TEXT, payment_transaction_id TEXT, lookup_tables INTEGER);
CREATE TABLE message_location (message_row_id INTEGER PRIMARY KEY, chat_row_id INTEGER, latitude REAL, longitude REAL,
  place_name TEXT, place_address TEXT, url TEXT, live_location_share_duration INTEGER,
  live_location_sequence_number INTEGER, live_location_final_latitude REAL, live_location_final_longitude REAL,
  live_location_final_timestamp INTEGER, map_download_status INTEGER);
CREATE TABLE message_system (message_row_id INTEGER PRIMARY KEY, action_type INTEGER NOT NULL);
CREATE TABLE message_system_group (message_row_id INTEGER PRIMARY KEY, is_me_joined INTEGER);
CREATE TABLE message_system_number_change (message_row_id INTEGER PRIMARY KEY, old_jid_row_id INTEGER, new_jid_row_id INTEGER);
CREATE TABLE missed_call_logs (_id INTEGER PRIMARY KEY AUTOINCREMENT, message_row_id INTEGER, timestamp INTEGER,
  video_call INTEGER, group_jid_row_id INTEGER, is_joinable_group_call INTEGER);
CREATE TABLE message_future (message_row_id INTEGER PRIMARY KEY, version INTEGER, data BLOB, future_message_type INTEGER);
CREATE TABLE message_thumbnail (message_row_id INTEGER PRIMARY KEY, thumbnail BLOB);
CREATE TABLE media_hash_thumbnail (media_hash TEXT PRIMARY KEY, thumbnail BLOB);
CREATE TABLE receipt_user (_id INTEGER PRIMARY KEY AUTOINCREMENT, message_row_id INTEGER NOT NULL,
  receipt_user_jid_row_id INTEGER NOT NULL, receipt_timestamp INTEGER, read_timestamp INTEGER, played_timestamp INTEGER);
CREATE TABLE message_add_on (_id INTEGER PRIMARY KEY AUTOINCREMENT, chat_row_id INTEGER NOT NULL, from_me INTEGER NOT NULL,
  key_id TEXT NOT NULL, sender_jid_row_id INTEGER, parent_message_row_id INTEGER, timestamp INTEGER, status INTEGER,
  message_add_on_type INTEGER);
CREATE TABLE message_add_on_reaction (message_add_on_row_id INTEGER PRIMARY KEY, reaction TEXT, sender_timestamp INTEGER);
CREATE TABLE message_vcard (_id INTEGER PRIMARY KEY AUTOINCREMENT, message_row_id INTEGER, vcard TEXT);
CREATE TABLE call_log (_id INTEGER PRIMARY KEY AUTOINCREMENT, jid_row_id INTEGER, from_me INTEGER, call_id TEXT,
  transaction_id INTEGER, timestamp INTEGER, video_call INTEGER, duration INTEGER, call_result INTEGER,
  is_dnd_mode_on INTEGER, bytes_transferred INTEGER, group_jid_row_id INTEGER, is_joinable_group_call INTEGER,
  call_creator_device_jid_row_id INTEGER, call_random_id TEXT, call_type INTEGER);
"""


def build_db(path: Path):
    if path.exists():
        path.unlink()
    db = sqlite3.connect(path)
    db.executescript(SCHEMA)
    jids = [
        (1, "393330000001", "s.whatsapp.net", 0, "393330000001@s.whatsapp.net"),    # Alice
        (2, "447700900123", "s.whatsapp.net", 0, "447700900123@s.whatsapp.net"),    # Bob
        (3, "120363000000000001", "g.us", 1, "120363000000000001@g.us"),           # group
        (4, "status", "broadcast", 11, "status@broadcast"),
        (5, "98765432109876", "lid", 0, "98765432109876@lid"),                     # Bob's LID
        (6, "15550000002", "s.whatsapp.net", 0, "15550000002@s.whatsapp.net"),      # Carol (new number)
        (7, "15550000001", "s.whatsapp.net", 0, "15550000001@s.whatsapp.net"),      # Carol (old number)
    ]
    db.executemany("INSERT INTO jid (_id, user, server, agent, device, type, raw_string) VALUES (?,?,?,0,0,?,?)", jids)
    db.execute("INSERT INTO jid_map VALUES (5, 2, 0)")
    db.executemany("INSERT INTO chat (_id, jid_row_id, hidden, subject, sort_timestamp) VALUES (?,?,0,?,0)", [
        (1, 1, None), (2, 3, "Hiking club \U0001F3D4"), (3, 5, None), (4, 6, None),
    ])

    msg_id = [0]

    def msg(chat, from_me, sender, ts, mtype=0, text=None, status=None, key=None):
        msg_id[0] += 1
        i = msg_id[0]
        if status is None:
            status = 13 if from_me else 0
        db.execute(
            "INSERT INTO message (_id, chat_row_id, from_me, key_id, sender_jid_row_id, status, timestamp, "
            "received_timestamp, message_type, text_data, sort_id) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (i, chat, from_me, key or f"KEY{i:05d}", sender, status, ts, ts + 500, mtype, text, i))
        return i

    t = BASE
    # --- Chat 1: Alice, every kind of message we handle
    e2e = msg(1, 0, 0, t, 7, None, status=6)
    db.execute("INSERT INTO message_system VALUES (?, 19)", (e2e,))
    hello = msg(1, 0, 0, t + 1 * MIN, 0, "Hi! <b>bold?</b> & \"quotes\"\nsecond line \U0001F600")
    msg(1, 1, 0, t + 2 * MIN, 0, "Look: https://example.org/path?a=1&b=2.")
    img = msg(1, 0, 0, t + 3 * MIN, 1, "Sunset at the lake")
    db.execute("INSERT INTO message_media (message_row_id, chat_row_id, file_path, file_size, mime_type, file_hash) VALUES (?,1,?,?,?,?)",
               (img, "Media/WhatsApp Images/IMG-20260101-WA0001.jpg", 12, "image/jpeg", "aGFzaDE="))
    voice = msg(1, 1, 0, t + 4 * MIN, 2, None)
    db.execute("INSERT INTO message_media (message_row_id, chat_row_id, file_path, file_size, mime_type, raw_transcription_text) VALUES (?,1,?,?,?,?)",
               (voice, "Media/WhatsApp Voice Notes/202601/PTT-20260101-WA0002.opus", 3000, "audio/ogg; codecs=opus", "see you at eight"))
    doc = msg(1, 0, 0, t + 5 * MIN, 9, "Trip plan.pdf")
    db.execute("INSERT INTO message_media (message_row_id, chat_row_id, file_path, file_size, mime_type, media_name) VALUES (?,1,?,?,?,?)",
               (doc, "/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents/Trip plan.pdf", 9, "application/pdf", "Trip plan.pdf"))
    notdl = msg(1, 0, 0, t + 6 * MIN, 3, "never downloaded")
    db.execute("INSERT INTO message_media (message_row_id, chat_row_id, file_path, mime_type) VALUES (?,1,NULL,?)", (notdl, "video/mp4"))
    msg(1, 0, 0, t + 7 * MIN, 15, None)  # deleted
    loc = msg(1, 1, 0, t + 8 * MIN, 5, None)
    db.execute("INSERT INTO message_location (message_row_id, chat_row_id, latitude, longitude) VALUES (?,1,45.4642,9.19)", (loc,))
    reply = msg(1, 1, 0, t + 9 * MIN, 0, "Yes, it was!")
    db.execute("INSERT INTO message_quoted (message_row_id, chat_row_id, parent_message_chat_row_id, from_me, key_id, text_data) VALUES (?,1,1,0,?,?)",
               (reply, f"KEY{img:05d}", "Sunset at the lake"))
    db.execute("INSERT INTO message_add_on (_id, chat_row_id, from_me, key_id, sender_jid_row_id, parent_message_row_id, timestamp, message_add_on_type) VALUES (1,1,1,'R1',0,?,?,56)",
               (hello, t + 10 * MIN))
    db.execute("INSERT INTO message_add_on_reaction VALUES (1, ?, ?)", ("\u2764\ufe0f", t + 10 * MIN))
    card = msg(1, 0, 0, t + 11 * MIN, 4, "Dr. Example")
    db.execute("INSERT INTO message_vcard (message_row_id, vcard) VALUES (?, ?)",
               (card, "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Dr. Example\r\nTEL;type=CELL:+15550000099\r\nEND:VCARD"))
    missed = msg(1, 0, 0, t + 12 * MIN, 8, None, status=6)
    db.execute("INSERT INTO missed_call_logs (message_row_id, timestamp, video_call) VALUES (?, ?, 0)", (missed, t + 12 * MIN))
    msg(1, 0, 0, t + 13 * MIN + 1440 * MIN, 0, "Next day")
    binary = msg(1, 0, 0, t + 14 * MIN + 1440 * MIN, 0, None)
    db.execute("UPDATE message SET text_data = ? WHERE _id = ?", (b"\x00\x01binary", binary))

    # --- Chat 2: a group
    t = BASE + 2 * 1440 * MIN
    created = msg(2, 0, 1, t, 7, "Hiking club \U0001F3D4", status=6)
    db.execute("INSERT INTO message_system VALUES (?, 11)", (created,))
    msg(2, 0, 1, t + MIN, 0, "Saturday at 8?")
    msg(2, 0, 5, t + 2 * MIN, 0, "Works for me")     # Bob through his LID
    msg(2, 1, 0, t + 3 * MIN, 0, "@98765432109876 bring the map")
    change = msg(2, 0, 6, t + 4 * MIN, 7, None, status=6)
    db.execute("INSERT INTO message_system VALUES (?, 28)", (change,))
    db.execute("INSERT INTO message_system_number_change VALUES (?, 7, 6)", (change,))
    left = msg(2, 0, 6, t + 5 * MIN, 7, None, status=6)
    db.execute("INSERT INTO message_system VALUES (?, 5)", (left,))
    sticker = msg(2, 0, 1, t + 6 * MIN, 20, None)
    db.execute("INSERT INTO message_media (message_row_id, chat_row_id, file_path, mime_type) VALUES (?,2,?,?)",
               (sticker, "Media/WhatsApp Stickers/STK-20260103-WA0003.webp", "image/webp"))
    db.execute("INSERT INTO message_add_on (_id, chat_row_id, from_me, key_id, sender_jid_row_id, parent_message_row_id, timestamp, message_add_on_type) VALUES (2,2,0,'R2',5,?,?,56)",
               (sticker, t + 7 * MIN))
    db.execute("INSERT INTO message_add_on_reaction VALUES (2, ?, ?)", ("\U0001F602", t + 7 * MIN))

    # --- Chat 3: Bob, keyed by his LID; long enough for several HTML pages and id batches
    t = BASE + 3 * 1440 * MIN
    for n in range(2345):
        msg(3, n % 3 == 0, 0, t + n * 7_000, 0, f"Message number {n + 1}")
    # Out-of-order insert: shown by timestamp, not by row id.
    msg(3, 0, 0, t - MIN, 0, "Earliest message, inserted last")

    # Chat 4 (Carol) has no messages and is left out.

    db.executemany("INSERT INTO call_log (jid_row_id, from_me, call_id, timestamp, video_call, duration, call_result, bytes_transferred) VALUES (?,?,?,?,?,?,?,?)", [
        (1, 1, "CALL1", BASE + 20 * MIN, 0, 125, 5, 1_200_000),
        (5, 0, "CALL2", BASE + 30 * MIN, 1, 0, 2, 0),
    ])
    db.commit()
    db.execute("VACUUM")
    db.close()


def varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def field_varint(num: int, v: int) -> bytes:
    return varint(num << 3) + varint(v)


def field_bytes(num: int, b: bytes) -> bytes:
    return varint((num << 3) | 2) + varint(len(b)) + b


def header() -> bytes:
    metadata = field_bytes(1, b"2.26.34.7") + field_bytes(3, b"00") + field_varint(4, 1)
    for flag in list(range(5, 38)) + [39]:
        metadata += field_varint(flag, 1)
    return (field_varint(1, 1)                       # key_type_deprecated = E2EE_DEPRECATED
            + field_bytes(3, field_bytes(1, IV))     # e2ee_key_data.encryption_iv
            + field_bytes(4, metadata)               # backup_metadata
            + field_varint(6, 3))                    # key_type_new = E2EE_ENCRYPTION_KEY


def backup_key(root: bytes) -> bytes:
    private = hmac.new(b"\x00" * 32, root, hashlib.sha256).digest()
    return hmac.new(private, b"backup encryption\x01", hashlib.sha256).digest()


def encrypt(plain_db: bytes, root: bytes) -> bytes:
    h = header()
    prefix = varint(len(h)) + h
    sealed = AESGCM(backup_key(root)).encrypt(IV, zlib.compress(plain_db, 9), None)  # ciphertext || tag
    body = prefix + sealed
    return body + hashlib.md5(body).digest()


def java_key_file(root: bytes) -> bytes:
    return (bytes.fromhex("aced0005757200025b42acf317f8060854e0020000787000000020") + root)


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    db_path = OUT / "msgstore.db"
    build_db(db_path)
    root = bytes.fromhex(TEST_KEY_HEX)
    (OUT / "msgstore.db.crypt15").write_bytes(encrypt(db_path.read_bytes(), root))
    (OUT / "encrypted_backup.key").write_bytes(java_key_file(root))
    (OUT / "test_key.txt").write_text(TEST_KEY_HEX + "\n")
    print("key:", TEST_KEY_HEX)
    for f in sorted(OUT.iterdir()):
        print(f"{f.name}: {f.stat().st_size} bytes")


if __name__ == "__main__":
    main()
