package io.github.wuttttta.waexporter.export

import java.io.BufferedWriter
import java.io.File
import java.io.Writer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A finished file: its place in the export, and the temporary file holding it. */
class TempOutput(val path: String, val file: File)

/** Writes one chat in one format. Messages arrive in order; output goes to temporary files. */
interface ChatWriter {
    fun message(m: ChatMessage)
    /** Closes everything and says which files to put in the export. */
    fun finish(): List<TempOutput>
    /** Closes and deletes the temporary files (on error or cancel). */
    fun abort()
}

class Times(zone: ZoneId) {
    val zone: ZoneId = zone
    private val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(zone)
    private val txt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH).withZone(zone)
    private val hm = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).withZone(zone)
    private val day = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH).withZone(zone)
    private val dayKey = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ENGLISH).withZone(zone)
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ENGLISH).withZone(zone)
    fun iso(ms: Long): String = iso.format(Instant.ofEpochMilli(ms))
    fun txt(ms: Long): String = txt.format(Instant.ofEpochMilli(ms))
    fun hm(ms: Long): String = hm.format(Instant.ofEpochMilli(ms))
    fun day(ms: Long): String = day.format(Instant.ofEpochMilli(ms))
    fun dayKey(ms: Long): String = dayKey.format(Instant.ofEpochMilli(ms))
    fun date(ms: Long): String = date.format(Instant.ofEpochMilli(ms))
}

private fun openTemp(dir: File, prefix: String): Pair<File, BufferedWriter> {
    val f = File.createTempFile(prefix, ".tmp", dir)
    return f to f.bufferedWriter(Charsets.UTF_8)
}

/** A human-readable line for media, used by TXT and as the HTML fallback. */
internal fun mediaLine(m: ChatMessage): String? {
    val media = m.media ?: return null
    val what = when (m.typeLabel) {
        "image" -> "Image"; "audio" -> "Audio"; "video" -> "Video"; "document" -> "Document"
        "gif" -> "GIF"; "sticker" -> "Sticker"; "view_once_image" -> "View-once photo"; "view_once_video" -> "View-once video"
        else -> "Media"
    }
    val name = media.fileName?.let { " $it" } ?: ""
    return when {
        media.exportedPath != null -> "<$what:$name> (${media.exportedPath})"
        media.originalPath == null -> "<$what$name: not downloaded on the phone>"
        media.missing -> "<$what$name: file not found on the phone>"
        else -> "<$what$name: not included>"
    }
}

class TxtChatWriter(dir: File, private val path: String, chat: ChatInfo, private val times: Times) : ChatWriter {
    private val temp: File
    private val w: BufferedWriter

    init {
        val (f, bw) = openTemp(dir, "txt")
        temp = f; w = bw
        w.write("${chat.name}\n${Html.PRIVACY}\n\n")
    }

    override fun message(m: ChatMessage) {
        w.write(times.txt(m.timestamp))
        w.write(" - ")
        if (m.system) {
            w.write(m.text ?: ""); w.write("\n"); return
        }
        w.write(if (m.fromMe) "You" else m.sender ?: "Them")
        w.write(": ")
        val parts = ArrayList<String>()
        m.quoted?.let { q -> parts += "[reply to: ${q.text?.replace('\n', ' ') ?: "a message"}]" }
        mediaLine(m)?.let { parts += it }
        if (m.latitude != null && m.longitude != null) parts += "Location: ${m.latitude}, ${m.longitude}"
        m.vcards.forEach { parts += "<Contact: ${it.name}${it.exportedPath?.let { p -> " ($p)" } ?: ""}>" }
        m.text?.let { parts += it }
        m.caption?.let { parts += it }
        w.write(parts.joinToString(" "))
        if (m.reactions.isNotEmpty()) w.write(" [" + m.reactions.joinToString(", ") { "${it.emoji} ${it.sender}" } + "]")
        w.write("\n")
    }

    override fun finish(): List<TempOutput> { w.close(); return listOf(TempOutput(path, temp)) }
    override fun abort() { runCatching { w.close() }; temp.delete() }
}

/** Minimal streaming JSON. */
class JsonOut(private val w: Writer) {
    /** Per open container: whether it already holds an element (so the next needs a comma). */
    private val hasElement = ArrayList<Boolean>()
    private var afterName = false

    private fun before() {
        if (afterName) { afterName = false; return }
        if (hasElement.isEmpty()) return
        if (hasElement.last()) w.write(",") else hasElement[hasElement.size - 1] = true
    }

    fun beginObject(): JsonOut { before(); w.write("{"); hasElement += false; return this }
    fun endObject(): JsonOut { hasElement.removeAt(hasElement.size - 1); w.write("}"); return this }
    fun beginArray(): JsonOut { before(); w.write("["); hasElement += false; return this }
    fun endArray(): JsonOut { hasElement.removeAt(hasElement.size - 1); w.write("]"); return this }
    fun obj() = beginObject()
    fun arr() = beginArray()
    fun name(n: String): JsonOut { before(); str(n); w.write(":"); afterName = true; return this }

    fun value(s: String?): JsonOut { before(); if (s == null) w.write("null") else str(s); return this }
    fun value(n: Long?): JsonOut { before(); w.write(n?.toString() ?: "null"); return this }
    fun value(n: Int): JsonOut = value(n.toLong())
    fun value(d: Double?): JsonOut { before(); w.write(d?.takeIf { it.isFinite() }?.toString() ?: "null"); return this }
    fun value(b: Boolean): JsonOut { before(); w.write(if (b) "true" else "false"); return this }

    fun field(n: String, s: String?) { if (s != null) name(n).value(s) }
    fun field(n: String, v: Long?) { if (v != null) name(n).value(v) }

    private fun str(s: String) {
        w.write("\"")
        for (c in s) when {
            c == '"' -> w.write("\\\"")
            c == '\\' -> w.write("\\\\")
            c == '\n' -> w.write("\\n")
            c == '\r' -> w.write("\\r")
            c == '\t' -> w.write("\\t")
            c < ' ' || c == '\u2028' || c == '\u2029' -> w.write("\\u%04x".format(c.code))
            else -> w.write(c.code)
        }
        w.write("\"")
    }
}

class JsonChatWriter(dir: File, private val path: String, chat: ChatInfo, private val times: Times) : ChatWriter {
    private val temp: File
    private val w: BufferedWriter
    private val j: JsonOut

    init {
        val (f, bw) = openTemp(dir, "json")
        temp = f; w = bw; j = JsonOut(w)
        j.beginObject()
        j.name("name").value(chat.name)
        j.name("jid").value(chat.jid)
        j.name("type").value(chat.kind.label)
        j.name("note").value(Html.PRIVACY)
        j.name("messages").arr()
        // Layout (a valid JSON document either way, but easy to read line by line too):
        // line 1 is the header up to "messages":[, then one message object per line (from the
        // second on, preceded by a comma), and the last line is ]}.
        w.write("\n")
    }

    override fun message(m: ChatMessage) {
        j.beginObject()
        j.name("id").value(m.id)
        j.field("key_id", m.keyId)
        j.name("timestamp").value(m.timestamp)
        j.name("time").value(times.iso(m.timestamp))
        j.name("from_me").value(m.fromMe)
        j.field("sender", if (m.fromMe) "You" else m.sender)
        j.field("sender_jid", m.senderJid)
        j.name("type").value(m.typeLabel)
        if (m.system) j.name("system").value(true)
        if (m.deleted) j.name("deleted").value(true)
        j.field("text", m.text)
        j.field("caption", m.caption)
        m.media?.let { media ->
            j.name("media").obj()
            j.field("file", media.exportedPath)
            j.field("original_path", media.originalPath)
            j.field("file_name", media.fileName)
            j.field("mime", media.mime)
            j.field("size", media.size)
            j.name("included").value(media.exportedPath != null)
            if (media.missing) j.name("missing").value(true)
            j.endObject()
        }
        m.quoted?.let { q ->
            j.name("quoted").obj(); j.field("key_id", q.keyId); j.field("text", q.text); j.endObject()
        }
        if (m.latitude != null && m.longitude != null) {
            j.name("location").obj(); j.name("latitude").value(m.latitude); j.name("longitude").value(m.longitude); j.endObject()
        }
        if (m.reactions.isNotEmpty()) {
            j.name("reactions").arr()
            m.reactions.forEach { r -> j.beginObject(); j.name("sender").value(r.sender); j.name("emoji").value(r.emoji); j.endObject() }
            j.endArray()
        }
        if (m.vcards.isNotEmpty()) {
            j.name("vcards").arr()
            m.vcards.forEach { v -> j.beginObject(); j.name("name").value(v.name); j.field("file", v.exportedPath); j.endObject() }
            j.endArray()
        }
        j.endObject()
        w.write("\n")
    }

    override fun finish(): List<TempOutput> {
        j.endArray(); j.endObject(); w.write("\n"); w.close()
        return listOf(TempOutput(path, temp))
    }

    override fun abort() { runCatching { w.close() }; temp.delete() }
}

/**
 * HTML, split into pages of [pageSize] messages: html/<base>.html, html/<base>-2.html, …
 * Pages link to each other; media and vCards are referenced relative to html/.
 */
class HtmlChatWriter(
    private val dir: File,
    private val base: String,
    private val chat: ChatInfo,
    private val times: Times,
    private val pageSize: Int,
    /** Folder of the pages inside the export, and the way back up from it to the top. */
    private val folder: String = "html/",
    private val up: String = "../",
) : ChatWriter {
    private val pages = ArrayList<File>()
    private var w: BufferedWriter? = null
    private var onPage = 0
    private var lastDay: String? = null
    private val group = chat.kind == ChatKind.GROUP || chat.kind == ChatKind.CHANNEL

    val pageCount get() = pages.size

    private fun pagePath(n: Int) = if (n == 1) "$base.html" else "$base-$n.html"

    private fun startPage() {
        val n = pages.size + 1
        val (f, bw) = openTemp(dir, "html")
        pages += f
        w = bw
        onPage = 0
        lastDay = null
        val subtitle = buildString {
            append(chat.messageCount).append(" messages")
            if (chat.firstTimestamp != null && chat.lastTimestamp != null) {
                append(" · ").append(times.date(chat.firstTimestamp)).append(" – ").append(times.date(chat.lastTimestamp))
            }
            if (n > 1) append(" · page ").append(n)
        }
        bw.write(Html.pageStart(chat.name, subtitle, "${up}index.html"))
        bw.write(Html.nav(if (n > 1) pagePath(n - 1) else null, null))
        bw.write("<main>")
    }

    private fun endPage(hasNext: Boolean) {
        val bw = w ?: return
        val n = pages.size
        bw.write("</main>")
        bw.write(Html.nav(if (n > 1) pagePath(n - 1) else null, if (hasNext) pagePath(n + 1) else null))
        bw.write(Html.pageEnd())
        bw.close()
        w = null
    }

    override fun message(m: ChatMessage) {
        if (w == null) startPage() else if (onPage >= pageSize) { endPage(true); startPage() }
        val bw = w!!
        onPage++
        val dk = times.dayKey(m.timestamp)
        if (dk != lastDay) {
            lastDay = dk
            bw.write("<div class=\"day\"><span>${Html.esc(times.day(m.timestamp))}</span></div>")
        }
        val cls = when { m.system -> "sys"; m.fromMe -> "me"; else -> "them" }
        bw.write("<div class=\"row $cls\" id=\"m${m.id}\"><div class=\"bubble\">")
        if (m.system) {
            bw.write(Html.text(m.text ?: ""))
            bw.write("<div class=\"meta\">${times.hm(m.timestamp)}</div></div></div>")
            return
        }
        if (group && !m.fromMe && m.sender != null) bw.write("<div class=\"sender\">${Html.esc(m.sender)}</div>")
        m.quoted?.let { q -> bw.write("<div class=\"quote\">${Html.text(q.text ?: "(a message)")}</div>") }
        m.media?.let { writeMedia(bw, m, it) }
        if (m.latitude != null && m.longitude != null) {
            val ll = "${m.latitude},${m.longitude}"
            bw.write("<div><a href=\"geo:$ll?q=$ll\">\uD83D\uDCCD Location: ${m.latitude}, ${m.longitude}</a></div>")
        }
        m.vcards.forEach { v ->
            if (v.exportedPath != null) bw.write("<div><a href=\"$up${Html.href(v.exportedPath)}\">\uD83D\uDC64 ${Html.esc(v.name)}</a></div>")
            else bw.write("<div>\uD83D\uDC64 ${Html.esc(v.name)}</div>")
        }
        m.text?.let { bw.write(if (m.deleted) "<div class=\"deleted\">${Html.esc(it)}</div>" else "<div>${Html.text(it)}</div>") }
        m.caption?.let { bw.write("<div>${Html.text(it)}</div>") }
        bw.write("<div class=\"meta\">${times.hm(m.timestamp)}</div>")
        if (m.reactions.isNotEmpty()) {
            bw.write("<div class=\"reactions\">")
            bw.write(m.reactions.joinToString(" · ") { Html.esc("${it.emoji} ${it.sender}") })
            bw.write("</div>")
        }
        bw.write("</div></div>")
    }

    private fun writeMedia(bw: BufferedWriter, m: ChatMessage, media: MediaRef) {
        val p = media.exportedPath
        if (p == null) {
            bw.write("<div class=\"file\">\uD83D\uDCCE ${Html.esc(mediaLine(m)?.removePrefix("<")?.removeSuffix(">") ?: "")}</div>")
            return
        }
        val src = up + Html.href(p)
        val mime = media.mime ?: ""
        bw.write("<div class=\"media\">")
        when {
            mime.startsWith("image/") || m.typeLabel in setOf("image", "sticker", "view_once_image") ->
                bw.write("<a href=\"$src\"><img src=\"$src\" loading=\"lazy\" alt=\"${Html.esc(media.fileName ?: "photo")}\"></a>")
            mime.startsWith("video/") || m.typeLabel in setOf("video", "gif", "view_once_video") ->
                bw.write("<video controls preload=\"none\" src=\"$src\"></video>")
            mime.startsWith("audio/") || m.typeLabel == "audio" ->
                bw.write("<audio controls preload=\"none\" src=\"$src\"></audio>")
            else -> bw.write("<a class=\"file\" href=\"$src\">\uD83D\uDCC4 ${Html.esc(media.fileName ?: p.substringAfterLast('/'))}</a>")
        }
        bw.write("</div>")
    }

    override fun finish(): List<TempOutput> {
        if (pages.isEmpty()) startPage()
        endPage(false)
        return pages.mapIndexed { i, f -> TempOutput(folder + pagePath(i + 1), f) }
    }

    override fun abort() {
        runCatching { w?.close() }
        pages.forEach { it.delete() }
    }
}
