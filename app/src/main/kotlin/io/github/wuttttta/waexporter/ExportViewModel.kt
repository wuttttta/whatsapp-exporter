package io.github.wuttttta.waexporter

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.wuttttta.waexporter.crypto.BackupException
import io.github.wuttttta.waexporter.crypto.BackupKey
import io.github.wuttttta.waexporter.crypto.Crypt15
import io.github.wuttttta.waexporter.export.ExportCancelledException
import io.github.wuttttta.waexporter.export.ExportOptions
import io.github.wuttttta.waexporter.export.ExportProgress
import io.github.wuttttta.waexporter.export.Exporter
import io.github.wuttttta.waexporter.export.Phase
import io.github.wuttttta.waexporter.export.WaDatabase
import io.github.wuttttta.waexporter.export.ZipSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class OutputKind { FOLDER, ZIP }

data class BrowseChat(val name: String, val kind: String, val messages: Long, val last: Long?, val html: String?)

data class DoneInfo(
    val chats: Int,
    val messages: Long,
    val mediaCopied: Int,
    val mediaMissing: Int,
    val calls: Int,
    val location: String,
    val tempDeleted: Boolean,
)

data class BrowseState(val title: String, val chats: List<BrowseChat>, val callsHtml: String?, val openPath: String? = null)

data class UiState(
    val folder: WhatsAppFolder? = null,
    val singleFile: BackupFile? = null,
    val selected: Int = 0,
    val scanning: Boolean = false,
    val sourceNote: String? = null,
    val keyText: String = "",
    val keyFromVault: Boolean = false,
    val remember: Boolean = false,
    val html: Boolean = true,
    val json: Boolean = true,
    val txt: Boolean = true,
    val copyMedia: Boolean = false,
    val useContacts: Boolean = false,
    val output: OutputKind = OutputKind.FOLDER,
    val running: Boolean = false,
    val progress: ExportProgress? = null,
    val done: DoneInfo? = null,
    val error: String? = null,
    val browse: BrowseState? = null,
    val lastExport: Pair<Uri, String>? = null,
) {
    val backup: BackupFile? get() = singleFile ?: folder?.backups?.getOrNull(selected)
    val keyValid: Boolean get() = BackupKey.parseHex(keyText) != null
    val canCopyMedia: Boolean get() = singleFile == null && folder?.mediaDirId != null
    val canStart: Boolean get() = backup != null && keyValid && (html || json || txt) && !running
}

class ExportViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state
    private val cancel = AtomicBoolean(false)

    init {
        // Only pointers to folders are remembered, never chat content. The key only if asked.
        val saved = KeyVault.load(app)
        _state.update {
            it.copy(
                keyText = saved?.let(BackupKey::toHex) ?: "",
                keyFromVault = saved != null,
                remember = saved != null,
                lastExport = prefs.getString("last_export_tree", null)?.let { t ->
                    prefs.getString("last_export_dir", null)?.let { d -> Uri.parse(t) to d }
                },
            )
        }
        prefs.getString("whatsapp_tree", null)?.let { tree ->
            val uri = Uri.parse(tree)
            if (ctx.contentResolver.persistedUriPermissions.any { p -> p.uri == uri && p.isReadPermission }) scanFolder(uri, quiet = true)
        }
    }

    fun update(f: (UiState) -> UiState) = _state.update(f)

    fun folderPicked(tree: Uri) {
        runCatching { ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putString("whatsapp_tree", tree.toString()).apply()
        scanFolder(tree, quiet = false)
    }

    private fun scanFolder(tree: Uri, quiet: Boolean) {
        _state.update { it.copy(scanning = true, sourceNote = null, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val found = runCatching { Backups.find(Saf(ctx.contentResolver), tree) }.getOrNull()
            _state.update { s ->
                when {
                    found == null -> s.copy(scanning = false, sourceNote = if (quiet) null else "Could not read that folder. Pick it again.")
                    found.backups.isEmpty() -> s.copy(scanning = false, folder = null,
                        sourceNote = if (quiet) null else "No msgstore.db.crypt15 found there. Pick Android › media › com.whatsapp › WhatsApp, or its Databases folder.")
                    else -> s.copy(scanning = false, folder = found, singleFile = null, selected = 0,
                        copyMedia = s.copyMedia && found.mediaDirId != null,
                        sourceNote = if (found.mediaDirId == null) "Media can't be copied from this pick: choose the WhatsApp folder itself to include photos and videos." else null)
                }
            }
        }
    }

    fun filePicked(uri: Uri) {
        val f = runCatching { Backups.describeFile(ctx, uri) }.getOrNull() ?: return
        _state.update {
            it.copy(singleFile = f, folder = null, copyMedia = false, error = null,
                sourceNote = if (!f.name.endsWith(".crypt15")) "This doesn't look like a .crypt15 backup, but you can try." else "Media can't be copied when you pick only the backup file.")
        }
    }

    fun keyFilePicked(uri: Uri) {
        val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        val key = bytes?.let(BackupKey::fromKeyFile)
        _state.update {
            if (key == null) it.copy(error = "No 64-digit key found in that file.")
            else it.copy(keyText = BackupKey.toHex(key), keyFromVault = false, error = null)
        }
    }

    fun forgetSavedKey() {
        KeyVault.clear(ctx)
        _state.update { it.copy(keyFromVault = false, remember = false, keyText = "") }
    }

    fun cancel() = cancel.set(true)

    fun reset() = _state.update { it.copy(done = null, error = null, progress = null) }

    fun start(output: Uri) {
        val s = _state.value
        val backup = s.backup ?: return
        val key = BackupKey.parseHex(s.keyText) ?: return
        cancel.set(false)
        _state.update { it.copy(running = true, progress = ExportProgress(Phase.DECRYPTING, 0, backup.size), error = null, done = null) }
        viewModelScope.launch(Dispatchers.IO) { run(s, backup, key, output) }
    }

    private fun progress(p: ExportProgress) = _state.update { it.copy(progress = p) }

    private fun run(s: UiState, backup: BackupFile, key: ByteArray, output: Uri) {
        val cr = ctx.contentResolver
        val work = WorkDir.get(ctx)
        var exportDirId: String? = null
        var outputCreated = false
        var location = ""
        try {
            WorkDir.clear(ctx)
            work.mkdirs()
            if (backup.size > 0) {
                val free = StatFs(work.path).availableBytes
                if (free < backup.size * 3) throw IOException("ENOSPC: need about ${(backup.size * 4) shr 20} MB free, have ${free shr 20} MB")
            }

            // 1. Decrypt into the app's private storage (never on shared storage).
            val dbFile = File(work, "msgstore.db")
            val input = cr.openInputStream(backup.uri) ?: throw IOException("Could not open the backup file")
            input.use { inp ->
                BufferedOutputStream(FileOutputStream(dbFile), 1 shl 20).use { out ->
                    Crypt15.decrypt(inp, key, out,
                        onProgress = { progress(ExportProgress(Phase.DECRYPTING, it, backup.size)) },
                        isCancelled = { cancel.get() })
                }
            }
            // The key works: keep it only if asked to.
            // A Keystore problem must not cost the export: then the key is just not remembered.
            val saved = if (s.remember) runCatching { KeyVault.save(ctx, key) }.isSuccess else { KeyVault.clear(ctx); false }
            _state.update { it.copy(keyFromVault = saved, remember = saved) }

            // 2. Read and export.
            progress(ExportProgress(Phase.READING, 0, 0))
            AndroidDb.open(dbFile).use { sqlite ->
                val names: (String) -> String? =
                    if (s.useContacts && ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
                        runCatching { PhoneContacts.load(ctx) }.getOrElse { { _: String -> null } }
                    else { _: String -> null }
                val wa = WaDatabase(AndroidDb(sqlite), names)
                val media = if (s.copyMedia) s.folder?.let { f -> f.mediaDirId?.let { SafMediaSource(cr, f.tree, it) } } else null
                val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())
                val sink = when (s.output) {
                    OutputKind.FOLDER -> {
                        val name = "WhatsApp export $stamp"
                        exportDirId = SafTreeSink.createExportFolder(cr, output, name)
                        outputCreated = true
                        location = describeLocation(exportDirId!!)
                        SafTreeSink(cr, output, exportDirId!!)
                    }
                    OutputKind.ZIP -> {
                        outputCreated = true
                        location = Backups.describeFile(ctx, output).name
                        ZipSink(cr.openOutputStream(output, "w") ?: throw IOException("Could not write the ZIP file"))
                    }
                }
                val options = ExportOptions(html = s.html, json = s.json, txt = s.txt, copyMedia = media != null)
                val result = sink.use {
                    Exporter(wa, it, options, File(work, "tmp"), ZoneId.systemDefault(), media,
                        progress = ::progress, isCancelled = { cancel.get() }).run()
                }
                if (s.output == OutputKind.FOLDER) {
                    prefs.edit().putString("last_export_tree", output.toString()).putString("last_export_dir", exportDirId).apply()
                }
                _state.update {
                    it.copy(
                        lastExport = if (s.output == OutputKind.FOLDER) output to exportDirId!! else it.lastExport,
                        done = DoneInfo(result.chats.size, result.messages, result.mediaCopied, result.mediaMissing, result.calls, location, tempDeleted = false),
                    )
                }
            }
        } catch (e: Throwable) {
            // The ZIP document exists from the moment it was picked, so it goes even if nothing was written.
            if (outputCreated || s.output == OutputKind.ZIP) deletePartialOutput(s.output, output, exportDirId)
            _state.update { it.copy(error = messageFor(e, outputCreated), done = null) }
        } finally {
            val clean = WorkDir.clear(ctx)
            _state.update { st -> st.copy(running = false, progress = null, done = st.done?.copy(tempDeleted = clean)) }
        }
    }

    /** A half-written export holds private messages too: remove it. */
    private fun deletePartialOutput(kind: OutputKind, output: Uri, exportDirId: String?) {
        runCatching {
            val uri = when (kind) {
                OutputKind.FOLDER -> exportDirId?.let { DocumentsContract.buildDocumentUriUsingTree(output, it) }
                OutputKind.ZIP -> output
            }
            if (uri != null) DocumentsContract.deleteDocument(ctx.contentResolver, uri)
        }
    }

    private fun messageFor(e: Throwable, removedOutput: Boolean): String {
        val removed = if (removedOutput) " The unfinished export was deleted." else ""
        return when (e) {
            is ExportCancelledException, is InterruptedException -> "Export cancelled.$removed"
            is BackupException -> e.message ?: "The backup could not be read."
            is SQLiteException -> "The backup decrypted, but its database could not be read (${e.javaClass.simpleName}).$removed"
            is SecurityException -> "The app lost access to a folder. Pick it again.$removed"
            is OutOfMemoryError -> "The phone ran out of memory.$removed"
            is IOException -> if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space", true) == true)
                "Not enough free storage. Decrypting needs about three times the backup's size free. (${e.message?.substringAfter("ENOSPC: ", "")?.take(80)})$removed"
            else "Could not read or write a file: ${e.message?.take(120)}.$removed"
            else -> "Something went wrong (${e.javaClass.simpleName}).$removed"
        }
    }

    // --- Browsing an export folder

    fun openBrowse(tree: Uri, dirId: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val id = dirId ?: DocumentsContract.getTreeDocumentId(tree)
            val root = ExportRoot(ctx, tree, id)
            val text = runCatching { root.readText("chats.json") }.getOrNull()
            if (text == null) {
                _state.update { it.copy(error = "That folder is not an export made by this app (no chats.json in it).") }
                return@launch
            }
            val parsed = runCatching {
                val j = JSONObject(text)
                val arr = j.getJSONArray("chats")
                val chats = (0 until arr.length()).map { i ->
                    val c = arr.getJSONObject(i)
                    BrowseChat(c.optString("name"), c.optString("type"), c.optLong("messages"),
                        if (c.has("last")) c.getLong("last") else null, c.optString("html").takeIf { it.isNotEmpty() })
                }
                BrowseState(j.optString("exported_at").take(16).replace('T', ' '), chats, j.optString("calls_html").takeIf { it.isNotEmpty() })
            }.getOrNull()
            if (parsed == null) {
                _state.update { it.copy(error = "Could not read that export's chats.json.") }
                return@launch
            }
            ExportFilesProvider.root = root
            _state.update { it.copy(browse = parsed, error = null) }
        }
    }

    fun browsePicked(tree: Uri) {
        runCatching { ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        openBrowse(tree, null)
    }

    fun openChat(path: String?) = _state.update { s -> s.copy(browse = s.browse?.copy(openPath = path)) }

    fun closeBrowse() {
        ExportFilesProvider.root = null
        _state.update { it.copy(browse = null) }
    }
}
