package io.github.wuttttta.waexporter.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Why a backup could not be decrypted, in words meant for the person using the app. */
sealed class BackupException(message: String, cause: Throwable? = null) : IOException(message, cause)
class WrongKeyException : BackupException("This key does not open this backup. Check the 64 digits, or pick the backup made after you set this key.")
class UnsupportedBackupException(message: String) : BackupException(message)
class CorruptBackupException(message: String, cause: Throwable? = null) : BackupException(message, cause)

/** What the unencrypted header of a crypt15 file says. None of it is secret. */
data class BackupHeader(
    val iv: ByteArray,
    /** WhatsApp version that wrote the backup, e.g. "2.26.34.7". */
    val appVersion: String?,
    /** BackupPrefix.key_type_new: 3 = the 64-digit key; 2 = password; 4 = passkey. */
    val keyType: Int?,
)

/**
 * Reads and decrypts msgstore.db.crypt15, following the format as wa-crypt-tools implements it
 * (src/wa_crypt_tools/lib/db/dbfactory.py, db15.py and wadecrypt.chunked_decrypt):
 *
 * ```
 * varint  n                    size of the header, a protobuf varint
 * n bytes BackupPrefix         protobuf; field 3 (e2ee_key_data) holds field 1, the 16-byte IV
 * ...     ciphertext           AES-256-GCM of the zlib-compressed SQLite file
 * 16      GCM tag
 * 16      MD5 of every byte before it (absent in multi-file backups, where the file ends at the tag)
 * ```
 *
 * Everything is streamed: memory use does not depend on the size of the backup.
 */
object Crypt15 {
    private const val CHUNK = 256 * 1024
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /**
     * Decrypts [input] (positioned at the start of the file) and writes the SQLite database to
     * [out]. [onProgress] gets the number of encrypted bytes read so far. If this throws, what
     * was written to [out] is incomplete and must be discarded.
     */
    fun decrypt(
        input: InputStream,
        rootKey: ByteArray,
        out: OutputStream,
        onProgress: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): BackupHeader {
        val md5 = MessageDigest.getInstance("MD5")
        val header = readHeader(input, md5)

        val gcm = GCMBlockCipher.newInstance(AESEngine.newInstance())
        gcm.init(false, AEADParameters(KeyParameter(BackupKey.backupEncryptionKey(rootKey)), 128, header.iv))
        val sink = PlaintextSink(out)
        val plain = ByteArray(CHUNK + 64)
        try {
            // The last 32 bytes are the tag and (usually) the MD5; which is which is only known at
            // the end, so they are always held back.
            val buf = ByteArray(CHUNK + 32)
            var have = 0
            var read = 0L
            while (true) {
                val n = input.read(buf, have, buf.size - have)
                if (n < 0) break
                have += n
                read += n
                if (have > 32) {
                    val len = have - 32
                    md5.update(buf, 0, len)
                    sink.write(plain, gcm.processBytes(buf, 0, len, plain, 0))
                    System.arraycopy(buf, len, buf, 0, 32)
                    have = 32
                    onProgress(read)
                    if (isCancelled()) throw InterruptedException("Cancelled")
                }
            }
            if (have < 32) throw CorruptBackupException("The backup file is too short: it was probably cut off while copying.")

            md5.update(buf, 0, 16)
            val singleFile = md5.digest().contentEquals(buf.copyOfRange(16, 32))
            // Single file: the first 16 held-back bytes are the tag. Multi-file: no MD5, so all 32
            // are data and the tag is the last 16. Either way GCM sees the tag last.
            sink.write(plain, gcm.processBytes(buf, 0, if (singleFile) 16 else 32, plain, 0))
            val finalLen = try {
                gcm.doFinal(plain, 0)
            } catch (e: InvalidCipherTextException) {
                if (!sink.sawValidStart) throw WrongKeyException()
                throw CorruptBackupException("The backup is damaged (its authentication check failed). Make a new backup in WhatsApp and try again.", e)
            }
            sink.write(plain, finalLen)
            sink.finish()
            onProgress(read)
            return header
        } finally {
            sink.close()
        }
    }

    /** Reads the varint-prefixed protobuf header, feeding its bytes to [md5]. */
    fun readHeader(input: InputStream, md5: MessageDigest? = null): BackupHeader {
        var size = 0
        var shift = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw CorruptBackupException("The backup file is empty or cut off.")
            md5?.update(b.toByte())
            size = size or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 28) throw UnsupportedBackupException("This is not a crypt15 backup (bad header).")
        }
        if (size <= 0 || size > 64 * 1024) throw UnsupportedBackupException("This is not a crypt15 backup (header size $size).")
        val raw = input.readNBytesCompat(size)
        if (raw.size != size) throw CorruptBackupException("The backup file is cut off in its header.")
        md5?.update(raw)
        return parsePrefix(raw)
    }

    private fun parsePrefix(raw: ByteArray): BackupHeader {
        val fields = try {
            Proto.parse(raw)
        } catch (e: IllegalArgumentException) {
            throw UnsupportedBackupException("This is not a crypt15 backup. Older crypt12 backups are not supported.")
        }
        val keyType = fields[6]?.firstOrNull() as? Long
        val e2ee = fields[3]?.firstOrNull() as? ByteArray
        val iv = e2ee?.let { Proto.parse(it)[1]?.firstOrNull() as? ByteArray }
        if (iv == null) {
            if (fields.containsKey(2)) throw UnsupportedBackupException(
                "This is a crypt14 backup, which is not end-to-end encrypted: its key stays in WhatsApp's private storage and can't be read without root. " +
                    "Turn on end-to-end encrypted backup with the 64-digit key and back up again."
            )
            throw UnsupportedBackupException("This file is not a crypt15 backup.")
        }
        when (keyType?.toInt()) {
            2 -> throw UnsupportedBackupException("This backup is protected by a password, not a 64-digit key. In WhatsApp, turn end-to-end encrypted backup off and on again, choose the 64-digit key, and back up again.")
            4 -> throw UnsupportedBackupException("This backup is protected by a passkey, not a 64-digit key. In WhatsApp, switch end-to-end encrypted backup to the 64-digit key and back up again.")
        }
        if (iv.size != 16) throw CorruptBackupException("The backup header is damaged (IV is ${iv.size} bytes).")
        val metadata = fields[4]?.firstOrNull() as? ByteArray
        val version = metadata?.let { m -> (Proto.parse(m)[1]?.firstOrNull() as? ByteArray)?.toString(Charsets.UTF_8) }
        return BackupHeader(iv, version, keyType?.toInt())
    }

    /** Inflates the zlib stream as it arrives and checks early that it is what we expect. */
    private class PlaintextSink(private val out: OutputStream) {
        private val inflater = Inflater()
        private val inflated = ByteArray(CHUNK)
        private val start = ByteArray(2)
        private var startLen = 0
        private var checkedSqlite = false
        var sawValidStart = false
            private set

        fun write(data: ByteArray, len: Int) {
            if (len <= 0) return
            var off = 0
            if (startLen < 2) {
                while (startLen < 2 && off < len) start[startLen++] = data[off++]
                if (startLen < 2) return
                checkZlibHeader()
                inflate(start, 0, 2)
            }
            if (off < len) inflate(data, off, len - off)
        }

        private fun checkZlibHeader() {
            val b0 = start[0].toInt() and 0xFF
            val b1 = start[1].toInt() and 0xFF
            if (b0 == 'P'.code && b1 == 'K'.code) throw UnsupportedBackupException("This backup is a multi-file archive, not a message database. Pick msgstore.db.crypt15.")
            // zlib: CM = 8 (deflate), and the 16-bit header is a multiple of 31.
            if (b0 and 0x0F != 8 || (b0 * 256 + b1) % 31 != 0) throw WrongKeyException()
        }

        private fun inflate(data: ByteArray, off: Int, len: Int) {
            if (inflater.finished()) return
            inflater.setInput(data, off, len)
            try {
                while (true) {
                    val n = inflater.inflate(inflated)
                    if (n > 0) {
                        if (!checkedSqlite) checkSqlite(n)
                        out.write(inflated, 0, n)
                    } else if (inflater.finished() || inflater.needsInput()) {
                        break
                    } else if (inflater.needsDictionary()) {
                        throw WrongKeyException()
                    }
                }
            } catch (e: DataFormatException) {
                if (!sawValidStart) throw WrongKeyException()
                throw CorruptBackupException("The backup is damaged (it does not decompress).", e)
            }
        }

        private val head = ByteArray(SQLITE_MAGIC.size)
        private var headLen = 0

        /** Collects the first 16 bytes of the database, however the inflater splits them, and checks them. */
        private fun checkSqlite(n: Int) {
            val take = minOf(n, head.size - headLen)
            System.arraycopy(inflated, 0, head, headLen, take)
            headLen += take
            if (headLen >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
                throw UnsupportedBackupException("This backup is a multi-file archive, not a message database. Pick msgstore.db.crypt15.")
            }
            if (headLen < head.size) return
            checkedSqlite = true
            if (!head.contentEquals(SQLITE_MAGIC)) {
                throw UnsupportedBackupException("The backup decrypted, but it is not a message database. Pick msgstore.db.crypt15.")
            }
            sawValidStart = true
        }

        fun finish() {
            if (startLen < 2 || !inflater.finished()) throw CorruptBackupException("The backup is incomplete (the data ends early). It may have been cut off while copying.")
        }

        fun close() = inflater.end()
    }
}

private fun InputStream.readNBytesCompat(n: Int): ByteArray {
    val out = ByteArray(n)
    var off = 0
    while (off < n) {
        val r = read(out, off, n - off)
        if (r < 0) break
        off += r
    }
    return if (off == n) out else out.copyOf(off)
}

/** Just enough protobuf to read the backup header: field number -> values (Long or ByteArray). */
internal object Proto {
    fun parse(bytes: ByteArray): Map<Int, List<Any>> {
        val out = HashMap<Int, MutableList<Any>>()
        var p = 0
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(p < bytes.size) { "truncated varint" }
                val b = bytes[p++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                require(shift < 64) { "varint too long" }
            }
        }
        while (p < bytes.size) {
            val tag = varint()
            val field = (tag ushr 3).toInt()
            require(field > 0) { "bad field number" }
            val value: Any = when ((tag and 7).toInt()) {
                0 -> varint()
                1 -> { require(p + 8 <= bytes.size) { "truncated" }; p += 8; 0L }
                2 -> {
                    val len = varint()
                    require(len >= 0 && p + len <= bytes.size) { "truncated" }
                    bytes.copyOfRange(p, p + len.toInt()).also { p += len.toInt() }
                }
                5 -> { require(p + 4 <= bytes.size) { "truncated" }; p += 4; 0L }
                else -> throw IllegalArgumentException("unsupported wire type")
            }
            out.getOrPut(field) { ArrayList() }.add(value)
        }
        return out
    }
}
