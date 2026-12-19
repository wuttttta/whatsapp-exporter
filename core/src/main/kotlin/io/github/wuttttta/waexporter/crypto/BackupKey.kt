package io.github.wuttttta.waexporter.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The 64-digit key WhatsApp shows when you turn on end-to-end encrypted backups with the
 * "use a 64-digit encryption key instead" option. It is the 32-byte root key, in hex.
 *
 * The key that actually encrypts msgstore.db.crypt15 is derived from it (wa-crypt-tools,
 * Key15.get / utils.encryptionloop): HMAC-SHA256 with an all-zero 32-byte key over the root
 * gives a private key, then HMAC-SHA256(private key, "backup encryption" || 0x01).
 */
object BackupKey {
    private val HEX_RUN = Regex("[0-9a-fA-F]{64,}")

    /** Parses what a person typed or pasted: spaces, dashes and line breaks are ignored. */
    fun parseHex(input: String): ByteArray? {
        val hex = input.filter { !it.isWhitespace() && it != '-' && it != ':' }
        if (hex.length != 64 || !hex.all { it.isHexDigit() }) return null
        return hexToBytes(hex)
    }

    /**
     * A key file: either text holding the 64 hex digits (WhatsApp shows them in groups of four),
     * or WhatsApp's own `encrypted_backup.key`, a Java-serialized byte[32].
     */
    fun fromKeyFile(bytes: ByteArray): ByteArray? {
        javaSerializedKey(bytes)?.let { return it }
        if (bytes.size > 64 * 1024) return null
        val text = String(bytes, Charsets.UTF_8).filter { !it.isWhitespace() && it != '-' && it != ':' }
        val runs = HEX_RUN.findAll(text).map { it.value }.filter { it.length == 64 }.toList()
        return if (runs.size == 1) hexToBytes(runs[0]) else null
    }

    // ObjectOutputStream of a byte[32]: stream magic, TC_ARRAY, class desc "[B" with its fixed
    // serialVersionUID, TC_ENDBLOCKDATA, TC_NULL, then the length (0x20) and the 32 bytes.
    private val JAVA_BYTE_ARRAY_PREFIX = byteArrayOf(
        0xAC.toByte(), 0xED.toByte(), 0x00, 0x05, 0x75, 0x72, 0x00, 0x02, 0x5B, 0x42,
    )

    private fun javaSerializedKey(bytes: ByteArray): ByteArray? {
        if (bytes.size < JAVA_BYTE_ARRAY_PREFIX.size + 36) return null
        for (i in JAVA_BYTE_ARRAY_PREFIX.indices) if (bytes[i] != JAVA_BYTE_ARRAY_PREFIX[i]) return null
        val lenAt = bytes.size - 36
        if (bytes[lenAt] != 0.toByte() || bytes[lenAt + 1] != 0.toByte() ||
            bytes[lenAt + 2] != 0.toByte() || bytes[lenAt + 3] != 32.toByte()
        ) return null
        return bytes.copyOfRange(bytes.size - 32, bytes.size)
    }

    /** The AES-256 key for the backup file itself. */
    fun backupEncryptionKey(rootKey: ByteArray): ByteArray {
        require(rootKey.size == 32) { "The key must be 32 bytes" }
        val privateKey = hmacSha256(ByteArray(32), rootKey)
        return hmacSha256(privateKey, "backup encryption".toByteArray(Charsets.US_ASCII) + byteArrayOf(1))
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun hexToBytes(hex: String) = ByteArray(hex.length / 2) {
        ((Character.digit(hex[2 * it], 16) shl 4) or Character.digit(hex[2 * it + 1], 16)).toByte()
    }
}
