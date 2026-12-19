package io.github.wuttttta.waexporter.export

import io.github.wuttttta.waexporter.JdbcDb
import io.github.wuttttta.waexporter.crypto.BackupKey
import io.github.wuttttta.waexporter.crypto.Crypt15
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipInputStream

class ExportTest {
    private lateinit var work: File
    private lateinit var dbFile: File
    private lateinit var db: JdbcDb
    private lateinit var mediaRoot: File

    private val contacts = mapOf("447700900123" to "Bob Example", "393330000001" to "Alice Example")

    @Before
    fun setUp() {
        work = Files.createTempDirectory("export-test").toFile()
        // Decrypt the synthetic backup, as the app does, rather than reading msgstore.db directly.
        val key = BackupKey.parseHex(javaClass.getResourceAsStream("/test_key.txt")!!.reader().readText())!!
        dbFile = File(work, "msgstore.db")
        javaClass.getResourceAsStream("/msgstore.db.crypt15")!!.use { inp ->
            dbFile.outputStream().use { Crypt15.decrypt(inp, key, it) }
        }
        db = JdbcDb(dbFile)
        mediaRoot = File(work, "WhatsApp").apply {
            File(this, "Media/WhatsApp Images").mkdirs()
            File(this, "Media/WhatsApp Images/IMG-20260101-WA0001.jpg").writeText("fake jpeg")
            File(this, "Media/WhatsApp Documents").mkdirs()
            File(this, "Media/WhatsApp Documents/Trip plan.pdf").writeText("fake pdf")
            // the voice note and the sticker are deliberately absent
        }
    }

    @After
    fun tearDown() {
        db.close()
        work.deleteRecursively()
    }

    private fun export(
        out: File,
        options: ExportOptions = ExportOptions(copyMedia = true, htmlPageSize = 1000),
        cancelAfter: Int = Int.MAX_VALUE,
        temp: File = File(work, "tmp"),
    ): ExportResult {
        var calls = 0
        return Exporter(
            WaDatabase(db) { contacts[it] },
            DirSink(out),
            options,
            temp,
            ZoneOffset.UTC,
            media = { rel -> File(mediaRoot, rel).takeIf { it.isFile }?.inputStream() },
            isCancelled = { ++calls > cancelAfter },
            generatedAt = Instant.parse("2026-12-19T12:00:00Z"),
        ).run()
    }

    @Test
    fun exportsEveryChatInAllFormats() {
        val out = File(work, "out")
        val temp = File(work, "tmp")
        val result = export(out, temp = temp)
        // For looking at the pages by hand: WAE_KEEP_EXPORT=/some/dir ./gradlew -PcoreOnly :core:test
        System.getenv("WAE_KEEP_EXPORT")?.let { out.copyRecursively(File(it), overwrite = true) }

        assertEquals(listOf("Bob Example", "Hiking club \uD83C\uDFD4", "Alice Example"), result.chats.map { it.info.name })
        assertEquals(2, result.calls)
        assertEquals(2, result.mediaCopied)
        assertTrue("temporary files left behind", temp.listFiles().isNullOrEmpty())

        // The LID chat is filed under Bob's phone number, and is long enough for three pages.
        val bob = result.chats[0]
        assertEquals("447700900123@s.whatsapp.net", bob.info.jid)
        assertEquals(2346L, bob.exportedMessages)
        assertEquals(3, bob.htmlPages)
        assertTrue(File(out, "html/Bob Example-3.html").isFile)
        val bobTxt = File(out, "txt/Bob Example.txt").readLines()
        assertTrue(bobTxt[3].endsWith("Bob Example: Earliest message, inserted last"))
        assertEquals(2346, JSONObject(File(out, "json/Bob Example.json").readText()).getJSONArray("messages").length())
        val page2 = File(out, "html/Bob Example-2.html").readText()
        assertTrue(page2.contains("href=\"Bob%20Example.html\">&larr; Older"))
        assertTrue(page2.contains("href=\"Bob%20Example-3.html\">Newer"))

        val txt = File(out, "txt/Alice Example.txt").readText()
        assertTrue(txt.contains("2026-01-01 10:00 - Messages in this chat are end-to-end encrypted"))
        assertTrue(txt.contains("Alice Example: Hi! <b>bold?</b> & \"quotes\"\nsecond line \uD83D\uDE00 [\u2764\uFE0F You]"))
        assertTrue(txt.contains("<Image: IMG-20260101-WA0001.jpg> (media/WhatsApp Images/IMG-20260101-WA0001.jpg) Sunset at the lake"))
        assertTrue(txt.contains("You: <Audio PTT-20260101-WA0002.opus: file not found on the phone> \u201Csee you at eight\u201D"))
        assertTrue(txt.contains("<Document: Trip plan.pdf> (media/WhatsApp Documents/Trip plan.pdf)"))
        assertTrue(txt.contains("<Video: not downloaded on the phone> never downloaded"))
        assertTrue(txt.contains("Alice Example: This message was deleted"))
        assertTrue(txt.contains("You: Location: 45.4642, 9.19"))
        assertTrue(txt.contains("You: [reply to: Sunset at the lake] Yes, it was!"))
        assertTrue(txt.contains("<Contact: Dr. Example (vcards/Dr. Example.vcf)> Contact card: Dr. Example"))
        assertTrue(txt.contains("2026-01-01 10:12 - Missed voice call"))
        assertTrue(txt.contains("Alice Example: (binary data)"))
        assertTrue(File(out, "vcards/Dr. Example.vcf").readText().contains("FN:Dr. Example"))
        assertEquals("fake jpeg", File(out, "media/WhatsApp Images/IMG-20260101-WA0001.jpg").readText())

        val html = File(out, "html/Alice Example.html").readText()
        assertTrue(html.contains("Hi! &lt;b&gt;bold?&lt;/b&gt; &amp; &quot;quotes&quot;<br>second line"))
        assertFalse(html.contains("<b>bold?</b>"))
        assertTrue(html.contains("<a href=\"https://example.org/path?a=1&amp;b=2\" rel=\"noreferrer\">https://example.org/path?a=1&amp;b=2</a>."))
        assertTrue(html.contains("<img src=\"../media/WhatsApp%20Images/IMG-20260101-WA0001.jpg\" loading=\"lazy\" alt=\"IMG-20260101-WA0001.jpg\">"))
        assertTrue(html.contains("\uD83D\uDCCE Audio PTT-20260101-WA0002.opus: file not found on the phone</div>"))
        assertTrue(html.contains("href=\"geo:45.4642,9.19?q=45.4642,9.19\""))
        assertTrue(html.contains("Thursday 1 January 2026"))
        assertTrue(html.contains("Friday 2 January 2026"))
        assertTrue(html.contains(Html.esc(Html.PRIVACY)))
        assertFalse("no external resources", Regex("(src|href)=\"(https?:)?//").containsMatchIn(html.replace("href=\"https://example.org", "")))

        val group = File(out, "txt/Hiking club \uD83C\uDFD4.txt").readText()
        assertTrue(group.contains("Alice Example created the group \u201CHiking club \uD83C\uDFD4\u201D"))
        assertTrue(group.contains("Bob Example: Works for me"))
        assertTrue(group.contains("You: @Bob Example bring the map"))
        assertTrue(group.contains("15550000001 changed their number to 15550000002"))
        assertTrue(group.contains("+15550000002 left the group"))
        assertTrue(group.contains("<Sticker STK-20260103-WA0003.webp: file not found on the phone> [\uD83D\uDE02 Bob Example]"))
        assertTrue(File(out, "html/Hiking club \uD83C\uDFD4.html").readText().contains("<div class=\"sender\">Bob Example</div>"))

        val calls = File(out, "calls.txt").readText()
        assertTrue(calls.contains("Voice call to Alice Example: lasted 2:05"))
        assertTrue(calls.contains("Video call from Bob Example: missed"))
        assertTrue(File(out, "calls.html").readText().contains("href=\"index.html\""))

        val aliceJson = JSONObject(File(out, "json/Alice Example.json").readText())
        assertEquals("private", aliceJson.getString("type"))
        val msgs = aliceJson.getJSONArray("messages")
        val image = (0 until msgs.length()).map { msgs.getJSONObject(it) }.first { it.optString("type") == "image" }
        assertEquals("Sunset at the lake", image.getString("caption"))
        assertEquals("media/WhatsApp Images/IMG-20260101-WA0001.jpg", image.getJSONObject("media").getString("file"))
        assertEquals("2026-01-01T10:03:00Z", image.getString("time"))

        val index = JSONObject(File(out, "chats.json").readText())
        val chats: JSONArray = index.getJSONArray("chats")
        assertEquals(3, chats.length())
        assertEquals("html/Bob Example.html", chats.getJSONObject(0).getString("html"))
        assertEquals(3, chats.getJSONObject(0).getInt("html_pages"))
        assertTrue(File(out, "index.html").readText().contains("href=\"html/Hiking%20club%20%F0%9F%8F%94.html\""))
        assertTrue(File(out, "README.txt").readText().contains("2 copied, 2 not found"))

        // Per-message lines in the chat JSON, and the daily counts.
        val lines = File(out, "json/Alice Example.json").readLines()
        assertTrue(lines[0].endsWith("\"messages\":["))
        assertTrue(lines[1].startsWith("{\"id\":1,"))
        assertTrue(lines[2].startsWith(",{\"id\":2,"))
        assertEquals("]}", lines.last())
        val daily = JSONObject(File(out, "stats/daily.json").readText())
        assertEquals("whatsapp-exporter-daily/1", daily.getString("format"))
        assertEquals("Z", daily.getString("time_zone"))
        val days = daily.getJSONObject("days")
        assertEquals(setOf("2026-01-01", "2026-01-02", "2026-01-03", "2026-01-04"), days.keySet())
        val raw = File(out, "stats/daily.json").readText().substringAfter("\"days\":").substringBefore("}},")
        val order = Regex("\"(\\d{4}-\\d{2}-\\d{2})\"").findAll(raw).map { it.groupValues[1] }.toList()
        assertEquals(listOf("2026-01-01", "2026-01-02", "2026-01-03", "2026-01-04"), order) // ascending in the file
        fun JSONObject.counts(day: String) = getJSONObject(day).let { it.getLong("sent") to it.getLong("received") }
        assertEquals(4L to 6L, days.counts("2026-01-01"))   // system lines (encryption notice, missed call) left out
        assertEquals(0L to 2L, days.counts("2026-01-02"))
        assertEquals(1L to 3L, days.counts("2026-01-03"))
        assertEquals(782L to 1564L, days.counts("2026-01-04"))
        val bobDaily = daily.getJSONArray("chats").getJSONObject(0)
        assertEquals("Bob Example", bobDaily.getString("file"))
        assertEquals(782L to 1564L, bobDaily.getJSONObject("days").counts("2026-01-04"))
        assertFalse(File(out, "stats/daily.json").readText().contains("Hi!"))

        // The private copy got the lookup indexes.
        val indexes = HashSet<String>()
        db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'wae_%'") { indexes += it.text("name")!! }
        assertEquals(setOf("wae_message_chat_time", "wae_add_on_parent", "wae_missed_call_message", "wae_vcard_message"), indexes)
    }

    @Test
    fun withoutMediaNothingIsCopied() {
        val out = File(work, "out")
        val result = export(out, ExportOptions(copyMedia = false, json = false))
        assertEquals(0, result.mediaCopied)
        assertFalse(File(out, "media").exists())
        assertFalse(File(out, "json").exists())
        assertTrue(File(out, "txt/Alice Example.txt").readText().contains("<Image IMG-20260101-WA0001.jpg: not included>"))
    }

    @Test
    fun zipSinkHoldsTheSameFiles() {
        val bytes = ByteArrayOutputStream()
        ZipSink(bytes).use { sink ->
            Exporter(WaDatabase(db) { contacts[it] }, sink, ExportOptions(copyMedia = true), File(work, "tmp"), ZoneOffset.UTC,
                media = { rel -> File(mediaRoot, rel).takeIf { it.isFile }?.inputStream() }).run()
        }
        val names = ArrayList<String>()
        ZipInputStream(bytes.toByteArray().inputStream()).use { z ->
            while (true) { names += (z.nextEntry ?: break).name }
        }
        assertTrue(names.containsAll(listOf("index.html", "chats.json", "README.txt", "calls.html",
            "html/Alice Example.html", "json/Alice Example.json", "txt/Alice Example.txt",
            "media/WhatsApp Images/IMG-20260101-WA0001.jpg", "vcards/Dr. Example.vcf")))
    }

    @Test
    fun cancellingStopsAndCleansUp() {
        val temp = File(work, "tmp")
        try {
            export(File(work, "out"), cancelAfter = 2, temp = temp)
            fail("expected cancellation")
        } catch (e: ExportCancelledException) {
            // expected
        }
        assertTrue("temporary files left behind", temp.listFiles().isNullOrEmpty())
    }
}
