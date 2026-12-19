package io.github.wuttttta.waexporter.export

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

/**
 * Exports every chat of a decrypted msgstore.db.
 *
 * Layout of the export:
 * ```
 * index.html           list of chats, open it in a browser
 * chats.json           the same list, for programs (and this app's chat browser)
 * README.txt
 * html/<chat>.html     one page per [ExportOptions.htmlPageSize] messages (<chat>-2.html, …)
 * json/<chat>.json
 * txt/<chat>.txt
 * calls.html|json|txt  the call log, when there is one
 * media/…              copied media, when asked for, same sub-folders as WhatsApp's Media folder
 * vcards/…             shared contact cards
 * ```
 * Each chat is written to temporary files in [tempDir] (one pass over its messages for all
 * formats) and then copied into [sink], so the sink only ever has one file open.
 */
class Exporter(
    private val wa: WaDatabase,
    private val sink: ExportSink,
    private val options: ExportOptions,
    private val tempDir: File,
    zone: ZoneId,
    private val media: MediaSource? = null,
    private val progress: (ExportProgress) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
    private val generatedAt: Instant = Instant.now(),
) {
    private val times = Times(zone)
    private val copiedMedia = HashMap<String, String?>()
    private var mediaCopied = 0
    private var mediaMissing = 0
    private val vcardFiles = HashMap<String, String>()
    private val vcardNames = HashSet<String>()

    private fun checkCancel() { if (isCancelled()) throw ExportCancelledException() }

    fun run(): ExportResult {
        tempDir.mkdirs()
        progress(ExportProgress(Phase.READING, 0, 0))
        val chats = wa.chats(options.includeEmptyChats)
        val total = chats.sumOf { it.messageCount }
        var done = 0L
        val usedBases = HashSet<String>()
        val exported = ArrayList<ExportedChat>()

        for (chat in chats) {
            checkCancel()
            val base = uniqueBase(PathNames.safe(chat.name, "chat-${chat.rowId}"), usedBases)
            progress(ExportProgress(Phase.EXPORTING, done, total, chat.name))
            val html = if (options.html) HtmlChatWriter(tempDir, base, chat, times, options.htmlPageSize) else null
            val writers = listOfNotNull(
                html,
                if (options.json) JsonChatWriter(tempDir, "json/$base.json", chat, times) else null,
                if (options.txt) TxtChatWriter(tempDir, "txt/$base.txt", chat, times) else null,
            )
            var count = 0L
            try {
                val ids = wa.messageIds(chat)
                wa.readMessages(chat, ids, attachments, onBatch = { n ->
                    done += n
                    progress(ExportProgress(Phase.EXPORTING, done, total, chat.name))
                    checkCancel()
                }) { m ->
                    count++
                    writers.forEach { it.message(m) }
                }
                if (count == 0L && !options.includeEmptyChats) {
                    writers.forEach { it.abort() }
                    continue
                }
                writers.flatMap { it.finish() }.forEach(::moveIntoSink)
            } catch (e: Throwable) {
                writers.forEach { it.abort() }
                throw e
            }
            exported += ExportedChat(chat, base, html?.pageCount ?: 0, count)
        }

        checkCancel()
        progress(ExportProgress(Phase.FINISHING, done, total))
        val calls = exportCalls()
        writeIndex(exported, calls)
        writeChatsJson(exported, calls)
        writeReadme(exported, calls)
        return ExportResult(exported, exported.sumOf { it.exportedMessages }, mediaCopied, mediaMissing, calls)
    }

    private fun uniqueBase(base: String, used: MutableSet<String>): String {
        var name = base
        var i = 2
        while (!used.add(name.lowercase())) name = "$base ($i)".also { i++ }
        return name
    }

    private fun moveIntoSink(out: TempOutput) {
        try {
            sink.write(out.path) { os -> out.file.inputStream().use { it.copyTo(os, 256 * 1024) } }
        } finally {
            out.file.delete()
        }
    }

    private val attachments = object : WaDatabase.Attachments {
        override fun media(originalPath: String?, mime: String?, size: Long?, fileName: String?): MediaRef {
            val rel = originalPath?.let { PathNames.mediaRelative(it) }
            if (rel == null) {
                return MediaRef(originalPath, mime, size, fileName, null, missing = originalPath != null && options.copyMedia)
            }
            if (!options.copyMedia || media == null) return MediaRef(rel, mime, size, fileName, null, missing = false)
            val exportedPath = copiedMedia.getOrPut(rel) { copyMedia(rel) }
            return MediaRef(rel, mime, size, fileName, exportedPath, missing = exportedPath == null)
        }

        override fun vcard(name: String, vcard: String): String? {
            val digest = MessageDigest.getInstance("SHA-256").digest(vcard.toByteArray()).joinToString("") { "%02x".format(it) }
            vcardFiles[digest]?.let { return it }
            val safe = PathNames.safe(name, "contact")
            var file = "vcards/$safe.vcf"
            var i = 2
            while (!vcardNames.add(file.lowercase())) file = "vcards/$safe ($i).vcf".also { i++ }
            sink.write(file) { it.write(vcard.toByteArray(Charsets.UTF_8)) }
            vcardFiles[digest] = file
            return file
        }
    }

    private fun copyMedia(rel: String): String? {
        val input = runCatching { media?.open(rel) }.getOrNull()
        if (input == null) { mediaMissing++; return null }
        val target = "media/" + rel.removePrefix("Media/")
        val compressible = target.substringAfterLast('.').lowercase() in setOf("txt", "vcf", "pdf", "doc", "docx", "csv", "json", "xml", "html")
        input.use { inp -> sink.write(target, compressible) { inp.copyTo(it, 256 * 1024) } }
        mediaCopied++
        return target
    }

    private fun exportCalls(): Int {
        val pseudo = ChatInfo(-1, "calls", "Calls", ChatKind.OTHER, 0, null, null)
        val writers = mutableListOf<ChatWriter>()
        var n = 0
        try {
            n = wa.calls { call ->
                if (writers.isEmpty()) {
                    if (options.html) writers += HtmlChatWriter(tempDir, "calls", pseudo, times, options.htmlPageSize, folder = "", up = "")
                    if (options.json) writers += JsonChatWriter(tempDir, "calls.json", pseudo, times)
                    if (options.txt) writers += TxtChatWriter(tempDir, "calls.txt", pseudo, times)
                }
                writers.forEach { it.message(call) }
            }
            // The call log sits at the top level, next to index.html.
            writers.flatMap { it.finish() }.forEach(::moveIntoSink)
        } catch (e: Throwable) {
            writers.forEach { it.abort() }
            throw e
        }
        return n
    }

    private fun writeIndex(chats: List<ExportedChat>, calls: Int) {
        sink.write("index.html") { os ->
            val w = os.bufferedWriter(Charsets.UTF_8)
            w.write(Html.pageStart("WhatsApp chats", "${chats.size} chats · exported ${times.txt(generatedAt.toEpochMilli())}", null))
            w.write("<main class=\"list\">")
            if (calls > 0 && options.html) {
                w.write("<a class=\"chat\" href=\"calls.html\">\uD83D\uDCDE Calls<div class=\"n\">$calls calls</div></a>")
            }
            for (c in chats) {
                val info = c.info
                val target = when {
                    options.html -> "html/${Html.href(c.fileBase)}.html"
                    options.txt -> "txt/${Html.href(c.fileBase)}.txt"
                    else -> "json/${Html.href(c.fileBase)}.json"
                }
                w.write("<a class=\"chat\" href=\"$target\">${Html.esc(info.name)}<div class=\"n\">")
                w.write("${c.exportedMessages} messages")
                info.lastTimestamp?.let { w.write(" · last ${times.date(it)}") }
                if (info.kind == ChatKind.GROUP) w.write(" · group")
                w.write("</div></a>")
                val alts = buildList {
                    if (options.json) add("<a href=\"json/${Html.href(c.fileBase)}.json\">JSON</a>")
                    if (options.txt) add("<a href=\"txt/${Html.href(c.fileBase)}.txt\">TXT</a>")
                }
                if (alts.isNotEmpty()) w.write("<div class=\"alt\">${alts.joinToString(" · ")}</div>")
            }
            w.write("</main>")
            w.write(Html.pageEnd())
            w.flush()
        }
    }

    private fun writeChatsJson(chats: List<ExportedChat>, calls: Int) {
        sink.write("chats.json") { os ->
            val w = os.bufferedWriter(Charsets.UTF_8)
            val j = JsonOut(w)
            j.beginObject()
            j.name("format").value("whatsapp-exporter/1")
            j.name("exported_at").value(times.iso(generatedAt.toEpochMilli()))
            j.name("note").value(Html.PRIVACY)
            j.name("calls").value(calls.toLong())
            if (calls > 0 && options.html) j.name("calls_html").value("calls.html")
            j.name("chats").beginArray()
            for (c in chats) {
                j.beginObject()
                j.name("name").value(c.info.name)
                j.name("jid").value(c.info.jid)
                j.name("type").value(c.info.kind.label)
                j.name("messages").value(c.exportedMessages)
                j.field("first", c.info.firstTimestamp)
                j.field("last", c.info.lastTimestamp)
                if (options.html) { j.name("html").value("html/${c.fileBase}.html"); j.name("html_pages").value(c.htmlPages.toLong()) }
                if (options.json) j.name("json").value("json/${c.fileBase}.json")
                if (options.txt) j.name("txt").value("txt/${c.fileBase}.txt")
                j.endObject()
            }
            j.endArray()
            j.endObject()
            w.flush()
        }
    }

    private fun writeReadme(chats: List<ExportedChat>, calls: Int) {
        sink.write("README.txt") { os ->
            val w = os.bufferedWriter(Charsets.UTF_8)
            w.write(
                """
                WhatsApp chat export
                ====================

                ${Html.PRIVACY}

                Exported ${times.txt(generatedAt.toEpochMilli())}: ${chats.size} chats, ${chats.sumOf { it.exportedMessages }} messages${if (calls > 0) ", $calls calls" else ""}.

                index.html   open in a browser: list of chats, each in html/ (long chats are split into pages)
                json/        one JSON file per chat (chats.json lists them)
                txt/         one plain-text file per chat
                media/       ${if (options.copyMedia) "photos, videos, voice notes and documents ($mediaCopied copied, $mediaMissing not found on the phone)" else "not included in this export"}

                Times are in ${times.zone.id}. Chats with no saved name show the phone number:
                WhatsApp's message database holds no contact names.

                ${Html.UNOFFICIAL}
                """.trimIndent()
            )
            w.write("\n")
            w.flush()
        }
    }
}
