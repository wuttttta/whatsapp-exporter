package io.github.wuttttta.waexporter.export

enum class ChatKind(val label: String) {
    PRIVATE("private"), GROUP("group"), BROADCAST("broadcast"), STATUS("status"), CHANNEL("channel"), OTHER("other")
}

data class ChatInfo(
    val rowId: Long,
    /** The chat's JID, mapped from a LID to the phone-number JID when the database knows it. */
    val jid: String,
    val name: String,
    val kind: ChatKind,
    val messageCount: Long,
    val firstTimestamp: Long?,
    val lastTimestamp: Long?,
)

data class MediaRef(
    /** Where WhatsApp keeps it, relative to the WhatsApp folder, e.g. "Media/WhatsApp Images/IMG-….jpg". */
    val originalPath: String?,
    val mime: String?,
    val size: Long?,
    val fileName: String?,
    /** Path inside the export when the file was copied in, e.g. "media/Media/WhatsApp Images/IMG-….jpg". */
    val exportedPath: String?,
    val missing: Boolean,
)

data class Quote(val keyId: String?, val text: String?)
data class Reaction(val sender: String, val emoji: String)
data class VCardRef(val name: String, val exportedPath: String?)

data class ChatMessage(
    val id: Long,
    val keyId: String?,
    val timestamp: Long,
    val fromMe: Boolean,
    val senderJid: String?,
    /** Shown above the bubble in groups; null for your own messages and in private chats. */
    val sender: String?,
    val type: Int,
    val typeLabel: String,
    val text: String?,
    val caption: String?,
    /** A system line ("X joined", "Missed voice call", "Message deleted") rather than a bubble. */
    val system: Boolean,
    val deleted: Boolean,
    val media: MediaRef?,
    val quoted: Quote?,
    val latitude: Double?,
    val longitude: Double?,
    val reactions: List<Reaction>,
    val vcards: List<VCardRef>,
)

data class ExportedChat(
    val info: ChatInfo,
    val fileBase: String,
    val htmlPages: Int,
    val exportedMessages: Long,
)

enum class Phase { DECRYPTING, READING, INDEXING_MEDIA, EXPORTING, FINISHING }

data class ExportProgress(val phase: Phase, val done: Long, val total: Long, val detail: String? = null)

data class ExportOptions(
    val html: Boolean = true,
    val json: Boolean = true,
    val txt: Boolean = true,
    val copyMedia: Boolean = false,
    /** Messages per HTML page, so a WebView or phone browser can open even the longest chat. */
    val htmlPageSize: Int = 2000,
    val includeEmptyChats: Boolean = false,
)

data class ExportResult(
    val chats: List<ExportedChat>,
    val messages: Long,
    val mediaCopied: Int,
    val mediaMissing: Int,
    val calls: Int,
)

class ExportCancelledException : Exception("Export cancelled")
