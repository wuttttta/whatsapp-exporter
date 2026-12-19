package io.github.wuttttta.waexporter

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import io.github.wuttttta.waexporter.export.ExportSink
import io.github.wuttttta.waexporter.export.MediaSource
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Storage Access Framework helpers. Everything here goes through document ids under a tree the
 * person picked in the system folder picker; the app has no storage permission.
 */
data class Doc(val id: String, val name: String, val mime: String, val size: Long, val modified: Long) {
    val isDir get() = mime == Document.MIME_TYPE_DIR
}

class Saf(private val cr: ContentResolver) {
    fun children(tree: Uri, docId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
        val out = ArrayList<Doc>()
        cr.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out += Doc(
                    c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "",
                    if (c.isNull(3)) 0 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4),
                )
            }
        }
        return out
    }

    fun docUri(tree: Uri, docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)

    /** Follows [path] (names) down from [docId]; null if a step is missing. */
    fun walk(tree: Uri, docId: String, path: List<String>): Doc? {
        var id = docId
        var doc: Doc? = null
        for (name in path) {
            doc = children(tree, id).firstOrNull { it.name == name } ?: return null
            id = doc.id
        }
        return doc
    }
}

data class BackupFile(val uri: Uri, val name: String, val size: Long, val modified: Long)

/** What was found in the folder the person picked. */
data class WhatsAppFolder(
    val tree: Uri,
    val backups: List<BackupFile>,
    /** The WhatsApp folder's "Media" directory, if the pick reaches it. */
    val mediaDirId: String?,
)

object Backups {
    private val BACKUP_NAME = Regex("^msgstore(-\\d{4}-\\d{2}-\\d{2}\\.\\d+)?\\.db\\.crypt15$")

    /** Initial folder for the picker: WhatsApp's own folder on Android 11+ (Android/media is allowed; Android/data is not). */
    fun initialUri(business: Boolean): Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        if (business) "primary:Android/media/com.whatsapp.w4b/WhatsApp Business" else "primary:Android/media/com.whatsapp/WhatsApp",
    )

    /**
     * Looks for Databases/ at the places a person may plausibly have picked: the WhatsApp folder
     * itself, Databases, com.whatsapp, Android/media, or (Android 10 and older) the storage root.
     */
    fun find(saf: Saf, tree: Uri): WhatsAppFolder {
        val root = DocumentsContract.getTreeDocumentId(tree)
        val rootChildren = saf.children(tree, root)
        // The picked folder is Databases itself.
        if (rootChildren.any { !it.isDir && BACKUP_NAME.matches(it.name) }) {
            return WhatsAppFolder(tree, backupsIn(saf, tree, rootChildren), null)
        }
        val layouts = listOf(
            listOf(),
            listOf("WhatsApp"), listOf("WhatsApp Business"),
            listOf("com.whatsapp", "WhatsApp"), listOf("com.whatsapp.w4b", "WhatsApp Business"),
            listOf("media", "com.whatsapp", "WhatsApp"), listOf("media", "com.whatsapp.w4b", "WhatsApp Business"),
            listOf("Android", "media", "com.whatsapp", "WhatsApp"),
        )
        for (layout in layouts) {
            val waId = if (layout.isEmpty()) root else saf.walk(tree, root, layout)?.id ?: continue
            val waChildren = if (layout.isEmpty()) rootChildren else saf.children(tree, waId)
            val databases = waChildren.firstOrNull { it.isDir && it.name == "Databases" } ?: continue
            val backups = backupsIn(saf, tree, saf.children(tree, databases.id))
            if (backups.isEmpty()) continue
            val media = waChildren.firstOrNull { it.isDir && it.name == "Media" }
            return WhatsAppFolder(tree, backups, media?.id)
        }
        return WhatsAppFolder(tree, emptyList(), null)
    }

    private fun backupsIn(saf: Saf, tree: Uri, docs: List<Doc>): List<BackupFile> =
        docs.filter { !it.isDir && BACKUP_NAME.matches(it.name) }
            // msgstore.db.crypt15 is always the newest; dated ones are older copies.
            .sortedWith(compareByDescending<Doc> { it.name == "msgstore.db.crypt15" }.thenByDescending { it.modified })
            .map { BackupFile(saf.docUri(tree, it.id), it.name, it.size, it.modified) }

    fun describeFile(ctx: Context, uri: Uri): BackupFile {
        var name = uri.lastPathSegment ?: "backup"
        var size = -1L
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        return BackupFile(uri, name, size, 0)
    }
}

/**
 * WhatsApp's media, looked up by path relative to the WhatsApp folder ("Media/WhatsApp Images/…").
 * Each folder is listed once, when first needed, so there is no up-front scan.
 */
class SafMediaSource(private val cr: ContentResolver, private val tree: Uri, private val mediaDirId: String) : MediaSource {
    private val saf = Saf(cr)
    private val listings = HashMap<String, Map<String, Doc>>()

    private fun list(dirId: String) = listings.getOrPut(dirId) { saf.children(tree, dirId).associateBy { it.name } }

    override fun open(relativePath: String): InputStream? {
        val parts = relativePath.split('/')
        if (parts.size < 2 || parts[0] != "Media") return null
        var id = mediaDirId
        for ((i, name) in parts.drop(1).withIndex()) {
            val doc = list(id)[name] ?: return null
            if (i == parts.size - 2) return if (doc.isDir) null else cr.openInputStream(saf.docUri(tree, doc.id))
            if (!doc.isDir) return null
            id = doc.id
        }
        return null
    }
}

/** Writes the export into a folder (a new sub-folder of the one picked) through SAF. */
class SafTreeSink(private val cr: ContentResolver, private val tree: Uri, private val rootId: String) : ExportSink {
    private val dirs = HashMap<String, String>().apply { put("", rootId) }

    private fun dir(path: String): String = dirs.getOrPut(path) {
        val parent = dir(path.substringBeforeLast('/', ""))
        val name = path.substringAfterLast('/')
        val uri = DocumentsContract.createDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, parent), Document.MIME_TYPE_DIR, name)
            ?: throw IOException("Could not create the folder $name")
        DocumentsContract.getDocumentId(uri)
    }

    override fun write(path: String, compressible: Boolean, block: (OutputStream) -> Unit) {
        val parent = dir(path.substringBeforeLast('/', ""))
        val name = path.substringAfterLast('/')
        // octet-stream: the storage provider then keeps the name exactly as given, instead of
        // adding an extension it prefers (".opus" becoming ".opus.ogg").
        val uri = DocumentsContract.createDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, parent), "application/octet-stream", name)
            ?: throw IOException("Could not create $name")
        val out = cr.openOutputStream(uri, "w") ?: throw IOException("Could not write $name")
        BufferedOutputStream(out, 256 * 1024).use(block)
    }

    override fun close() {}

    companion object {
        /** Creates "<name>" inside the picked folder and returns its document id. */
        fun createExportFolder(cr: ContentResolver, tree: Uri, name: String): String {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val uri = DocumentsContract.createDocument(cr, parent, Document.MIME_TYPE_DIR, name)
                ?: throw IOException("Could not create a folder in the place you picked")
            return DocumentsContract.getDocumentId(uri)
        }
    }
}

/** "Internal storage/Documents/…" from a tree document id like "primary:Documents/…", for messages. */
fun describeLocation(docId: String): String {
    val volume = docId.substringBefore(':')
    val path = docId.substringAfter(':', "")
    val base = if (volume == "primary") "Internal storage" else "SD card"
    return if (path.isEmpty()) base else "$base/$path"
}
