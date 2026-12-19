package io.github.wuttttta.waexporter.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class Crypt15Test {
    private fun resource(name: String): ByteArray =
        javaClass.getResourceAsStream("/$name")!!.use { it.readBytes() }

    private val keyHex = String(resource("test_key.txt")).trim()
    private val key = BackupKey.parseHex(keyHex)!!

    private fun decrypt(file: ByteArray, k: ByteArray = key, input: InputStream = ByteArrayInputStream(file)): ByteArray {
        val out = ByteArrayOutputStream()
        Crypt15.decrypt(input, k, out)
        return out.toByteArray()
    }

    @Test
    fun decryptsTheFixtureToTheOriginalDatabase() {
        val plain = decrypt(resource("msgstore.db.crypt15"))
        assertArrayEquals(resource("msgstore.db"), plain)
    }

    @Test
    fun readsTheHeader() {
        val h = Crypt15.readHeader(ByteArrayInputStream(resource("msgstore.db.crypt15")))
        assertEquals("2.26.34.7", h.appVersion)
        assertEquals(3, h.keyType)
        assertArrayEquals(ByteArray(16) { (0x10 + it).toByte() }, h.iv)
    }

    @Test
    fun survivesReadsOfAnySize() {
        // Reads of 1..13 bytes put the held-back tail across every possible boundary.
        val file = resource("msgstore.db.crypt15")
        val rnd = Random(7)
        val trickle = object : FilterInputStream(ByteArrayInputStream(file)) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1 + rnd.nextInt(13)))
        }
        assertArrayEquals(resource("msgstore.db"), decrypt(file, input = trickle))
    }

    @Test
    fun multiFileStyleBackupWithoutMd5Decrypts() {
        val file = resource("msgstore.db.crypt15")
        assertArrayEquals(resource("msgstore.db"), decrypt(file.copyOf(file.size - 16)))
    }

    @Test(expected = WrongKeyException::class)
    fun wrongKeyIsReportedAsSuch() {
        val wrong = key.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
        decrypt(resource("msgstore.db.crypt15"), wrong)
    }

    @Test(expected = CorruptBackupException::class)
    fun truncatedBackupIsCorrupt() {
        val file = resource("msgstore.db.crypt15")
        decrypt(file.copyOf(file.size / 2))
    }

    @Test
    fun flippedByteFailsAuthentication() {
        val file = resource("msgstore.db.crypt15").clone()
        file[file.size / 2] = (file[file.size / 2].toInt() xor 0x40).toByte()
        try {
            decrypt(file)
            fail("expected an error")
        } catch (e: CorruptBackupException) {
            // either the inflater or the GCM tag notices
        }
    }

    @Test
    fun crypt14HeaderIsExplained() {
        val header = byteArrayOf(0x08, 0x00) + field(2, field(3, ByteArray(16)))
        try {
            decrypt(byteArrayOf(header.size.toByte()) + header + ByteArray(64))
            fail("expected an error")
        } catch (e: UnsupportedBackupException) {
            assertTrue(e.message!!.contains("crypt14"))
        }
    }

    @Test
    fun passwordBackupIsExplained() {
        val header = field(3, field(1, ByteArray(16))) + byteArrayOf(0x30, 0x02)
        try {
            decrypt(byteArrayOf(header.size.toByte()) + header + ByteArray(64))
            fail("expected an error")
        } catch (e: UnsupportedBackupException) {
            assertTrue(e.message!!.contains("password"))
        }
    }

    /**
     * Several MB through a second, independent encryptor (the JDK's own AES-GCM), with a header
     * over 127 bytes so its size takes a two-byte varint, read in small odd-sized pieces.
     */
    @Test
    fun largeStreamRoundTrip() {
        val rnd = Random(42)
        val plain = ByteArrayOutputStream().apply {
            write("SQLite format 3\u0000".toByteArray())
            val words = listOf("ciao ", "hello ", "\uD83D\uDE00 ", "message ", "photo ", "2026 ")
            repeat(600_000) { write(words[rnd.nextInt(words.size)].toByteArray()) }
            write(ByteArray(300_000).also { rnd.nextBytes(it) })
        }.toByteArray()
        val compressed = ByteArrayOutputStream().also { bos ->
            DeflaterOutputStream(bos, Deflater(1)).use { it.write(plain) }
        }.toByteArray()
        val iv = ByteArray(16).also { rnd.nextBytes(it) }
        val root = ByteArray(32).also { rnd.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(BackupKey.backupEncryptionKey(root), "AES"), GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(compressed)
        val metadata = field(1, "2.26.34.7".toByteArray()) + field(2, ByteArray(120) { 'x'.code.toByte() })
        val header = field(3, field(1, iv)) + field(4, metadata) + byteArrayOf(0x30, 0x03)
        assertTrue(header.size > 127)
        val body = varint(header.size) + header + sealed
        val file = body + MessageDigest.getInstance("MD5").digest(body)

        val trickle = object : FilterInputStream(ByteArrayInputStream(file)) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 65_537))
        }
        var lastProgress = 0L
        val out = ByteArrayOutputStream()
        Crypt15.decrypt(trickle, root, out, onProgress = { lastProgress = it })
        assertArrayEquals(plain, out.toByteArray())
        assertEquals((file.size - varint(header.size).size - header.size).toLong(), lastProgress) // counts bytes after the header
    }

    @Test
    fun parsesKeysAsTypedOrStored() {
        val grouped = keyHex.chunked(4).joinToString(" ").uppercase()
        assertArrayEquals(key, BackupKey.parseHex(grouped))
        assertArrayEquals(key, BackupKey.parseHex("\n$keyHex\n"))
        assertNull(BackupKey.parseHex(keyHex.dropLast(1)))
        assertNull(BackupKey.parseHex(keyHex.dropLast(1) + "g"))
        assertArrayEquals(key, BackupKey.fromKeyFile(resource("encrypted_backup.key")))
        assertArrayEquals(key, BackupKey.fromKeyFile("My WhatsApp key:\n$grouped\n".toByteArray()))
        assertNull(BackupKey.fromKeyFile("no key here".toByteArray()))
    }

    private fun varint(v: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var n = v
        while (true) {
            if (n < 0x80) { out.write(n); return out.toByteArray() }
            out.write((n and 0x7F) or 0x80); n = n ushr 7
        }
    }

    private fun field(num: Int, bytes: ByteArray) = varint((num shl 3) or 2) + varint(bytes.size) + bytes
}
