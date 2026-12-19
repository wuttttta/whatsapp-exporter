package io.github.wuttttta.waexporter

import android.app.Application
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.provider.ContactsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.wuttttta.waexporter.db.SqlDb
import io.github.wuttttta.waexporter.db.SqlRow
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // A run killed half-way (app swiped away, phone restarted) leaves a decrypted database
        // behind: remove it first thing.
        WorkDir.clear(this)
    }
}

/** Where the decrypted database and temporary chat files live while an export runs. */
object WorkDir {
    fun get(ctx: Context) = File(ctx.noBackupFilesDir, "work")

    /** Deletes everything in it; true if nothing is left. */
    fun clear(ctx: Context): Boolean {
        val dir = get(ctx)
        dir.deleteRecursively()
        return !dir.exists()
    }
}

/** [SqlDb] on the platform SQLite. Every query the exporter runs returns at most a few hundred rows. */
class AndroidDb(private val db: SQLiteDatabase) : SqlDb {
    override fun query(sql: String, onRow: (SqlRow) -> Unit) {
        db.rawQuery(sql, null).use { c ->
            val index = HashMap<String, Int>(c.columnCount * 2)
            for (i in 0 until c.columnCount) index[c.getColumnName(i).lowercase()] = i
            val row = CursorRow(c, index)
            while (c.moveToNext()) onRow(row)
        }
    }

    override fun execute(sql: String) = db.execSQL(sql)

    private class CursorRow(private val c: Cursor, private val index: Map<String, Int>) : SqlRow {
        private fun i(column: String) = index[column.lowercase()] ?: throw IllegalArgumentException("No column $column")
        override fun isNull(column: String) = c.isNull(i(column))
        override fun long(column: String): Long? {
            val i = i(column)
            return when (c.getType(i)) {
                Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> c.getLong(i)
                Cursor.FIELD_TYPE_STRING -> c.getString(i).toLongOrNull()
                else -> null
            }
        }
        override fun double(column: String): Double? {
            val i = i(column)
            return when (c.getType(i)) {
                Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                Cursor.FIELD_TYPE_STRING -> c.getString(i).toDoubleOrNull()
                else -> null
            }
        }
        override fun text(column: String): String? {
            val i = i(column)
            return when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL, Cursor.FIELD_TYPE_BLOB -> null
                else -> c.getString(i)
            }
        }
        override fun isBlob(column: String) = c.getType(i(column)) == Cursor.FIELD_TYPE_BLOB
    }

    companion object {
        /**
         * Opens the decrypted copy. A database saved in WAL mode is switched to the classic
         * rollback journal first (bytes 18 and 19 of the header), so SQLite needs no -wal/-shm
         * files next to it. This only touches our own temporary copy.
         */
        fun open(file: File): SQLiteDatabase {
            RandomAccessFile(file, "rw").use { f ->
                f.seek(18)
                val write = f.read()
                val read = f.read()
                if (write == 2 || read == 2) {
                    f.seek(18); f.write(1); f.write(1)
                }
            }
            return SQLiteDatabase.openDatabase(
                file.path, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
        }
    }
}

/**
 * Keeps the 64-digit key only if you ask: wrapped with an AES-256-GCM key that lives in the
 * Android Keystore (it never leaves the secure hardware, where the phone has it), so the file in
 * the app's private storage is useless on its own. App backups are off.
 */
object KeyVault {
    private const val ALIAS = "backup_key_wrap"
    private const val PREFS = "vault"

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun wrappingKey(): SecretKey {
        (keyStore().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun save(ctx: Context, key: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val sealed = cipher.doFinal(key)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("key", Base64.encodeToString(sealed, Base64.NO_WRAP))
            .apply()
    }

    fun has(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains("key")

    fun load(ctx: Context): ByteArray? = runCatching {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val iv = Base64.decode(prefs.getString("iv", null) ?: return null, Base64.NO_WRAP)
        val sealed = Base64.decode(prefs.getString("key", null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, iv))
        cipher.doFinal(sealed)
    }.getOrNull()

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        runCatching { keyStore().deleteEntry(ALIAS) }
    }
}

/** Phone number (digits, with country code) -> name, from the phone's own contacts. */
object PhoneContacts {
    fun load(ctx: Context): (String) -> String? {
        val exact = HashMap<String, String>()
        val byTail = HashMap<String, String>()
        val ambiguous = HashSet<String>()
        val cols = arrayOf(
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
        )
        ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(2)?.takeIf { it.isNotBlank() } ?: continue
                val normalized = c.getString(1)
                val digits = (normalized ?: c.getString(0) ?: continue).filter { it.isDigit() }
                if (digits.length < 6) continue
                if (normalized != null) exact.putIfAbsent(digits, name)
                // Numbers saved without a country code still match on their last 9 digits.
                val tail = digits.takeLast(9)
                val prev = byTail.putIfAbsent(tail, name)
                if (prev != null && prev != name) ambiguous += tail
            }
        }
        return { number ->
            exact[number] ?: number.takeLast(9).takeIf { number.length >= 9 && it !in ambiguous }?.let { byTail[it] }
        }
    }
}
