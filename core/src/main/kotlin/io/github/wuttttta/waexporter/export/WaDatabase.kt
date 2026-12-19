package io.github.wuttttta.waexporter.export

import io.github.wuttttta.waexporter.crypto.UnsupportedBackupException
import io.github.wuttttta.waexporter.db.Schema
import io.github.wuttttta.waexporter.db.SqlDb
import io.github.wuttttta.waexporter.db.SqlRow

/**
 * Reads chats and messages out of a decrypted msgstore.db (the "new" schema with the `message`
 * table, which every crypt15 backup from a current WhatsApp has).
 *
 * The queries and the meaning of the columns are ported from WhatsApp-Chat-Exporter
 * (Whatsapp_Chat_Exporter/android_handler.py and utility.py, MIT, by KnugiHK). Unlike that
 * tool, which loads every message into memory before writing anything, this streams one chat
 * at a time, in batches of row ids, so memory does not grow with the size of the backup.
 *
 * @param contactName name for a phone number (digits only, with country code), e.g. from the
 *   phone's own contacts. msgstore.db itself holds no names for private chats.
 */
class WaDatabase(private val db: SqlDb, private val contactName: (String) -> String? = { null }) {
    val schema = Schema(db)

    private class Jid(val raw: String, val user: String?, val server: String?)

    private val jids = HashMap<Long, Jid>()
    /** LID jid row -> phone-number jid row, from jid_map (WhatsApp's newer privacy ids). */
    private val lidToPn = HashMap<Long, Long>()
    /** LID user part -> phone-number jid row, for resolving @mentions in text. */
    private val lidUserToPn = HashMap<String, Long>()
    private val groupSubjects = HashMap<String, String>()

    init {
        if (!schema.has("message") || !schema.has("chat") || !schema.has("jid")) {
            if (schema.has("messages")) throw UnsupportedBackupException("This backup uses WhatsApp's old database layout (before 2022), which this app does not read. Update WhatsApp and back up again.")
            throw UnsupportedBackupException("The backup decrypted, but it does not look like WhatsApp's message database.")
        }
        db.query("SELECT _id AS id, raw_string AS raw, ${schema.col("jid", "user", "user")}, ${schema.col("jid", "server", "server")} FROM jid") {
            val raw = it.text("raw") ?: return@query
            jids[it.long("id")!!] = Jid(raw, it.text("user"), it.text("server"))
        }
        if (schema.has("jid_map") && schema.has("jid_map", "lid_row_id") && schema.has("jid_map", "jid_row_id")) {
            db.query("SELECT lid_row_id AS l, jid_row_id AS p FROM jid_map") {
                val l = it.long("l") ?: return@query
                val p = it.long("p") ?: return@query
                lidToPn[l] = p
                jids[l]?.user?.let { u -> lidUserToPn[u] = p }
            }
        }
        addIndexes()
        db.query("SELECT chat.jid_row_id AS j, chat.subject AS s FROM chat WHERE chat.subject IS NOT NULL") {
            val s = it.text("s") ?: return@query
            val jid = jids[it.long("j") ?: return@query] ?: return@query
            groupSubjects[jid.raw] = s
        }
    }

    /**
     * The decrypted database is our own temporary copy, so it may get indexes for the lookups
     * this class makes; without them a big backup would be scanned once per batch. Failure is
     * harmless (only slower), e.g. on a read-only connection.
     */
    private fun addIndexes() {
        fun index(name: String, table: String?, vararg cols: String) {
            if (table == null || !schema.has(table) || !cols.all { schema.has(table, it) }) return
            runCatching { db.execute("CREATE INDEX IF NOT EXISTS $name ON $table(${cols.joinToString(", ")})") }
        }
        index("wae_message_chat_time", "message", "chat_row_id", "timestamp")
        index("wae_add_on_parent", "message_add_on", "parent_message_row_id")
        index("wae_missed_call_message", "missed_call_logs", "message_row_id")
        // (vcardTable is declared further down, so it is not initialised yet here.)
        index("wae_vcard_message", listOf("message_vcard", "messages_vcards").firstOrNull { schema.has(it) }, "message_row_id")
    }

    /** The jid for a row, with a LID replaced by the phone-number jid when known. */
    private fun jidFor(row: Long?): Jid? {
        if (row == null || row <= 0) return null
        val mapped = lidToPn[row]?.let { jids[it] }
        return mapped ?: jids[row]
    }

    private fun digitsOf(jid: Jid): String = jid.user ?: jid.raw.substringBefore('@')

    /** A person's display name: contact name, else +number, else the raw id. */
    private fun personName(jid: Jid): String {
        val server = jid.server ?: jid.raw.substringAfter('@', "")
        val user = digitsOf(jid)
        if (server == "s.whatsapp.net" || server == "c.us") {
            return contactName(user) ?: "+$user"
        }
        groupSubjects[jid.raw]?.let { return it }
        return user
    }

    private fun kindOf(jid: Jid): ChatKind {
        val server = jid.server ?: jid.raw.substringAfter('@', "")
        return when {
            jid.raw == "status@broadcast" -> ChatKind.STATUS
            server == "g.us" -> ChatKind.GROUP
            server == "broadcast" -> ChatKind.BROADCAST
            server == "newsletter" -> ChatKind.CHANNEL
            server == "s.whatsapp.net" || server == "lid" || server == "c.us" -> ChatKind.PRIVATE
            else -> ChatKind.OTHER
        }
    }

    fun chats(includeEmpty: Boolean = false): List<ChatInfo> {
        class Counts(val n: Long, val first: Long?, val last: Long?)
        val counts = HashMap<Long, Counts>()
        db.query("SELECT chat_row_id AS c, COUNT(*) AS n, MIN(timestamp) AS f, MAX(timestamp) AS l FROM message GROUP BY chat_row_id") {
            counts[it.long("c") ?: return@query] = Counts(it.long("n") ?: 0, it.long("f"), it.long("l"))
        }
        val out = ArrayList<ChatInfo>()
        db.query("SELECT chat._id AS id, chat.jid_row_id AS j, chat.subject AS s FROM chat") { row ->
            val id = row.long("id") ?: return@query
            val jid = jidFor(row.long("j")) ?: return@query
            val c = counts[id]
            if (c == null && !includeEmpty) return@query
            val kind = kindOf(jids[row.long("j")!!] ?: jid)
            val name = when (kind) {
                ChatKind.STATUS -> "Status updates"
                else -> row.text("s")?.takeIf { it.isNotBlank() } ?: personName(jid)
            }
            out += ChatInfo(id, jid.raw, name, kind, c?.n ?: 0, c?.first, c?.last)
        }
        out.sortByDescending { it.lastTimestamp ?: 0 }
        return out
    }

    /** Message row ids of a chat in display order. */
    fun messageIds(chat: ChatInfo): LongArray {
        var ids = LongArray(1024)
        var n = 0
        db.query("SELECT _id AS id FROM message WHERE chat_row_id = ${chat.rowId} ORDER BY timestamp, _id") {
            if (n == ids.size) ids = ids.copyOf(ids.size * 2)
            ids[n++] = it.long("id")!!
        }
        return ids.copyOf(n)
    }

    private val detailSql: String by lazy { buildDetailSql() }

    private fun buildDetailSql(): String {
        val s = schema
        val cols = mutableListOf(
            "message._id AS id",
            s.col("message", "from_me", "from_me"),
            s.col("message", "key_id", "key_id"),
            s.col("message", "timestamp", "ts"),
            s.col("message", "message_type", "type"),
            s.col("message", "status", "status"),
            s.col("message", "text_data", "text"),
            s.col("message", "sender_jid_row_id", "sender_row"),
        )
        val joins = mutableListOf<String>()
        fun join(table: String, on: String, vararg c: Triple<String, String, String>) {
            if (s.has(table)) {
                joins += "LEFT JOIN $table ON $table.$on = message._id"
                c.forEach { (col, alias, _) -> cols += s.col(table, col, alias) }
            } else {
                c.forEach { (_, alias, _) -> cols += "NULL AS $alias" }
            }
        }
        fun c(col: String, alias: String) = Triple(col, alias, "")
        join("message_media", "message_row_id",
            c("file_path", "m_path"), c("mime_type", "m_mime"), c("file_size", "m_size"), c("media_name", "m_name"),
            c("media_caption", "m_caption"), c("raw_transcription_text", "m_transcript"))
        join("message_quoted", "message_row_id", c("key_id", "q_key"), c("text_data", "q_text"))
        join("message_location", "message_row_id", c("latitude", "lat"), c("longitude", "lon"))
        join("message_system", "message_row_id", c("action_type", "action"))
        join("message_system_group", "message_row_id", c("is_me_joined", "me_joined"))
        join("message_system_number_change", "message_row_id", c("old_jid_row_id", "old_jid"), c("new_jid_row_id", "new_jid"))
        join("missed_call_logs", "message_row_id", c("video_call", "missed_video"))
        return "SELECT ${cols.joinToString(", ")} FROM message ${joins.joinToString(" ")} WHERE message._id IN "
    }

    private val vcardTable: String? by lazy {
        listOf("message_vcard", "messages_vcards").firstOrNull { schema.has(it) && schema.has(it, "vcard") && schema.has(it, "message_row_id") }
    }
    private val hasReactions by lazy {
        schema.has("message_add_on") && schema.has("message_add_on_reaction") &&
            schema.has("message_add_on", "parent_message_row_id") && schema.has("message_add_on_reaction", "reaction")
    }

    /** Resolves media and vCards to files in the export; supplied by [Exporter]. */
    interface Attachments {
        fun media(originalPath: String?, mime: String?, size: Long?, fileName: String?): MediaRef
        fun vcard(name: String, vcard: String): String?
    }

    /**
     * Calls [onMessage] for each message of [ids] in order, reading [batchSize] rows per query.
     * [onBatch] is told how many ids were processed (for progress and cancellation).
     */
    fun readMessages(
        chat: ChatInfo,
        ids: LongArray,
        attachments: Attachments,
        batchSize: Int = 500,
        onBatch: (Int) -> Unit = {},
        onMessage: (ChatMessage) -> Unit,
    ) {
        var start = 0
        while (start < ids.size) {
            val end = minOf(ids.size, start + batchSize)
            val inList = ids.copyOfRange(start, end).joinToString(",", "(", ")")
            val rows = HashMap<Long, RawRow>(end - start)
            db.query(detailSql + inList) { r ->
                val id = r.long("id")!!
                if (!rows.containsKey(id)) rows[id] = RawRow.from(r)
            }
            val reactions = HashMap<Long, MutableList<Reaction>>()
            if (hasReactions) runCatching {
                db.query(
                    "SELECT message_add_on.parent_message_row_id AS pid, message_add_on_reaction.reaction AS emoji, " +
                        "${schema.col("message_add_on", "from_me", "from_me")}, ${schema.col("message_add_on", "sender_jid_row_id", "sender_row")} " +
                        "FROM message_add_on JOIN message_add_on_reaction ON message_add_on._id = message_add_on_reaction.message_add_on_row_id " +
                        "WHERE message_add_on.parent_message_row_id IN $inList"
                ) { r ->
                    val emoji = r.text("emoji")?.takeIf { it.isNotBlank() } ?: return@query
                    val who = if (r.long("from_me") == 1L) "You" else jidFor(r.long("sender_row"))?.let { personName(it) } ?: "Unknown"
                    reactions.getOrPut(r.long("pid")!!) { ArrayList() } += Reaction(who, emoji)
                }
            }
            val vcards = HashMap<Long, MutableList<String>>()
            vcardTable?.let { t ->
                runCatching { db.query("SELECT message_row_id AS mid, vcard FROM $t WHERE message_row_id IN $inList") { r ->
                    val v = r.text("vcard") ?: return@query
                    vcards.getOrPut(r.long("mid")!!) { ArrayList() } += v
                } }
            }
            for (i in start until end) {
                val raw = rows[ids[i]] ?: continue
                build(chat, raw, reactions[raw.id].orEmpty(), vcards[raw.id].orEmpty(), attachments)?.let(onMessage)
            }
            onBatch(end - start)
            start = end
        }
    }

    private class RawRow(
        val id: Long, val fromMe: Boolean, val keyId: String?, val ts: Long, val type: Int, val status: Int?,
        val text: String?, val textIsBlob: Boolean, val senderRow: Long?,
        val mPath: String?, val mMime: String?, val mSize: Long?, val mName: String?, val mCaption: String?, val mTranscript: String?,
        val qKey: String?, val qText: String?, val lat: Double?, val lon: Double?,
        val action: Int?, val meJoined: Boolean, val oldJid: Long?, val newJid: Long?, val missedVideo: Long?,
    ) {
        companion object {
            fun from(r: SqlRow) = RawRow(
                id = r.long("id")!!, fromMe = r.long("from_me") == 1L, keyId = r.text("key_id"), ts = r.long("ts") ?: 0,
                type = (r.long("type") ?: 0).toInt(), status = r.long("status")?.toInt(),
                text = r.text("text"), textIsBlob = r.isBlob("text"), senderRow = r.long("sender_row"),
                mPath = r.text("m_path"), mMime = r.text("m_mime"), mSize = r.long("m_size"), mName = r.text("m_name"),
                mCaption = r.text("m_caption"), mTranscript = r.text("m_transcript"),
                qKey = r.text("q_key"), qText = r.text("q_text"), lat = r.double("lat"), lon = r.double("lon"),
                action = r.long("action")?.toInt(), meJoined = r.long("me_joined") == 1L,
                oldJid = r.long("old_jid"), newJid = r.long("new_jid"), missedVideo = r.long("missed_video"),
            )
        }
    }

    private fun build(chat: ChatInfo, r: RawRow, reactions: List<Reaction>, vcardTexts: List<String>, att: Attachments): ChatMessage? {
        // As in WhatsApp-Chat-Exporter: a message is yours only if it has no separate sender.
        val fromMe = r.fromMe && (r.senderRow == null || r.senderRow <= 0)
        val senderJid = if (fromMe) null else jidFor(r.senderRow)
        val sender = when {
            fromMe -> null
            chat.kind == ChatKind.GROUP || chat.kind == ChatKind.CHANNEL -> senderJid?.let { personName(it) }
            chat.kind == ChatKind.PRIVATE -> chat.name
            else -> null
        }
        val label = typeLabel(r.type)
        val text = if (r.textIsBlob) "(binary data)" else r.text?.let { resolveMentions(it) }

        if (r.status == 6) {
            // A system line. "who" is the actor: in groups the sender, otherwise you.
            val who = if (r.senderRow != null && r.senderRow > 0) senderJid?.let { personName(it) } else "You"
            var line = systemText(r, who, text)
            if (line == null && r.missedVideo != null) line = if (r.missedVideo == 1L) "Missed video call" else "Missed voice call"
            if (line == null) return null
            return ChatMessage(r.id, r.keyId, r.ts, fromMe, senderJid?.raw, null, r.type, "system", line, null,
                system = true, deleted = false, media = null, quoted = null, latitude = null, longitude = null,
                reactions = emptyList(), vcards = emptyList())
        }

        if (r.type == 15) {
            return ChatMessage(r.id, r.keyId, r.ts, fromMe, senderJid?.raw, sender, r.type, label, "This message was deleted", null,
                system = false, deleted = true, media = null, quoted = null, latitude = null, longitude = null,
                reactions = reactions, vcards = emptyList())
        }

        val caption = when {
            !r.mCaption.isNullOrEmpty() -> resolveMentions(r.mCaption)
            r.type in MEDIA_WITH_CAPTION && text != null -> text
            r.type == 2 && !r.mTranscript.isNullOrBlank() -> "\u201C${r.mTranscript}\u201D"
            else -> null
        }
        val isMedia = r.mPath != null || r.type in MEDIA_TYPES
        val media = if (isMedia) {
            val docTitle = if (r.type == 9) r.text else null
            att.media(r.mPath, r.mMime, r.mSize, r.mName ?: docTitle ?: r.mPath?.substringAfterLast('/'))
        } else null
        val body = when {
            isMedia -> null
            r.type == 4 -> text?.let { "Contact card: $it" } ?: "Contact card"
            r.type == 5 || r.type == 16 -> null
            else -> text
        }
        val vcards = vcardTexts.map { v ->
            val name = vcardName(v) ?: text ?: "Contact"
            VCardRef(name, att.vcard(name, v))
        }
        val quote = if (r.qKey != null || r.qText != null) Quote(r.qKey, r.qText?.let { resolveMentions(it) }?.let { if (it.length > 200) it.take(200) + "…" else it }) else null
        val lat = r.lat?.takeIf { r.type == 5 || r.type == 16 || it != 0.0 }
        val lon = r.lon?.takeIf { lat != null }
        if (body == null && media == null && caption == null && lat == null && vcards.isEmpty()) {
            // Nothing we know how to show: say so rather than drop it silently.
            return ChatMessage(r.id, r.keyId, r.ts, fromMe, senderJid?.raw, sender, r.type, label,
                "(unsupported message type ${r.type})", null, system = false, deleted = false, media = null,
                quoted = quote, latitude = null, longitude = null, reactions = reactions, vcards = emptyList())
        }
        return ChatMessage(r.id, r.keyId, r.ts, fromMe, senderJid?.raw, sender, r.type, label, body, caption,
            system = false, deleted = false, media = media, quoted = quote, latitude = lat, longitude = lon,
            reactions = reactions, vcards = vcards)
    }

    /** utility.determine_metadata, as plain text. */
    private fun systemText(r: RawRow, who: String?, data: String?): String? {
        val w = who ?: ""
        if (r.meJoined) return "You were added to the group by $w".trimEnd()
        return when (r.action) {
            1 -> "$w changed the group name to \u201C${data ?: ""}\u201D"
            4 -> "$w was added to the group"
            5 -> "$w left the group"
            6 -> "$w changed the group icon"
            7 -> "You were removed"
            8 -> "You can no longer send messages to this group"
            9 -> "$w created a broadcast list"
            10, 28 -> {
                val old = jids[r.oldJid ?: -1]?.let { digitsOf(it) } ?: return null
                val new = jids[r.newJid ?: -1]?.let { digitsOf(it) } ?: return null
                "$old changed their number to $new"
            }
            11 -> "$w created the group \u201C${data ?: ""}\u201D"
            12 -> "$w added someone"
            14 -> "$w removed someone"
            18, 57 -> if (w != "You") "Your security code with $w changed" else "The security code in this chat changed"
            19 -> "Messages in this chat are end-to-end encrypted"
            20 -> "Someone joined this group using an invite link"
            27 -> "$w changed the group description to:\n${data ?: ""}"
            47 -> "This is a business account"
            50 -> "This account changed from business to standard"
            56 -> "The disappearing message timer was changed"
            58 -> "You blocked or unblocked this contact"
            else -> null
        }
    }

    private val mentionRegex = Regex("(?<![\\w@])@(\\d{5,})\\b")

    /** "@<LID or number>" mentions shown with the person's name, as senders are. */
    private fun resolveMentions(text: String): String {
        if ('@' !in text) return text
        return mentionRegex.replace(text) { m ->
            val digits = m.groupValues[1]
            val pn = lidUserToPn[digits]?.let { jids[it] }
            when {
                pn != null -> "@" + personName(pn)
                else -> contactName(digits)?.let { "@$it" } ?: m.value
            }
        }
    }

    /** The call log, oldest first, as system lines. */
    fun calls(onCall: (ChatMessage) -> Unit): Int {
        if (!schema.has("call_log") || !schema.has("call_log", "timestamp")) return 0
        var n = 0
        val s = schema
        db.query(
            "SELECT call_log._id AS id, ${s.col("call_log", "jid_row_id", "jid_row")}, ${s.col("call_log", "from_me", "from_me")}, " +
                "${s.col("call_log", "call_id", "call_id")}, call_log.timestamp AS ts, ${s.col("call_log", "video_call", "video")}, " +
                "${s.col("call_log", "duration", "duration")}, ${s.col("call_log", "call_result", "result")}, " +
                "${s.col("call_log", "bytes_transferred", "bytes")} FROM call_log ORDER BY call_log.timestamp, call_log._id"
        ) { r ->
            val jid = jidFor(r.long("jid_row"))
            val who = jid?.let { personName(it) } ?: "unknown"
            val fromMe = r.long("from_me") == 1L
            val kind = if (r.long("video") == 1L) "Video" else "Voice"
            val dir = if (fromMe) "to" else "from"
            val outcome = when (r.long("result")?.toInt()) {
                0, 4, 7 -> if (fromMe) "cancelled" else "missed"
                2 -> if (fromMe) "not answered" else "missed"
                3 -> "unavailable"
                5 -> "lasted ${formatDuration(r.long("duration") ?: 0)}"
                else -> "status unknown"
            }
            n++
            onCall(
                ChatMessage(r.long("id")!!, r.text("call_id"), r.long("ts") ?: 0, fromMe, jid?.raw, who, 0, "call",
                    "$kind call $dir $who: $outcome", null, system = true, deleted = false, media = null, quoted = null,
                    latitude = null, longitude = null, reactions = emptyList(), vcards = emptyList())
            )
        }
        return n
    }

    companion object {
        /** utility.MEDIA_WITH_CAPTION: types whose text_data is the media's caption. */
        val MEDIA_WITH_CAPTION = setOf(1, 3, 13, 25, 28, 42, 43, 57, 62)
        private val MEDIA_TYPES = setOf(1, 2, 3, 9, 13, 20, 25, 28, 42, 43, 57, 62)

        fun typeLabel(type: Int) = when (type) {
            0 -> "text"
            1 -> "image"
            2 -> "audio"
            3 -> "video"
            4 -> "contact"
            5 -> "location"
            9 -> "document"
            13 -> "gif"
            15 -> "deleted"
            16 -> "live_location"
            20 -> "sticker"
            42 -> "view_once_image"
            43 -> "view_once_video"
            else -> "type_$type"
        }

        fun formatDuration(seconds: Long): String {
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            val s = seconds % 60
            return when {
                h > 0 -> "%d:%02d:%02d".format(h, m, s)
                else -> "%d:%02d".format(m, s)
            }
        }

        fun vcardName(vcard: String): String? = vcard.lineSequence()
            .firstOrNull { it.startsWith("FN:", ignoreCase = true) || it.startsWith("FN;", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }
    }
}
