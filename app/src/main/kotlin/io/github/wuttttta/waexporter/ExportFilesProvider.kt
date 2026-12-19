package io.github.wuttttta.waexporter

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException

/** An export folder the person picked, as a tree URI and the folder's document id. */
class ExportRoot(private val ctx: Context, val tree: Uri, val dirId: String) {
    private val saf = Saf(ctx.contentResolver)
    private val listings = HashMap<String, Map<String, Doc>>()

    @Synchronized
    private fun list(id: String) = listings.getOrPut(id) { saf.children(tree, id).associateBy { it.name } }

    /** Document id for a path inside the export, or null. */
    fun resolve(path: List<String>): String? {
        var id = dirId
        for (name in path) {
            if (name == ".." || name == "." || name.isEmpty()) return null
            id = list(id)[name]?.id ?: return null
        }
        return id
    }

    fun readText(path: String): String? {
        val id = resolve(path.split('/')) ?: return null
        return ctx.contentResolver.openInputStream(saf.docUri(tree, id))?.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    fun docUri(id: String) = saf.docUri(tree, id)
}

/**
 * Serves the open export to the in-app WebView as content://<app>.exportfiles/<path>, so the
 * exported pages, their relative links and media work as they do in a browser. Content URLs need
 * no network, which matters because this app has no INTERNET permission. Not exported.
 */
class ExportFilesProvider : ContentProvider() {
    companion object {
        @Volatile
        var root: ExportRoot? = null

        fun uri(ctx: Context, path: String): Uri = Uri.Builder()
            .scheme("content").authority("${ctx.packageName}.exportfiles")
            .apply { path.split('/').forEach { appendPath(it) } }
            .build()

        fun mimeFor(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "html" -> "text/html"
                "json" -> "application/json"
                "txt" -> "text/plain"
                "vcf" -> "text/x-vcard"
                "opus" -> "audio/ogg"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
        }
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw FileNotFoundException("read only")
        val r = root ?: throw FileNotFoundException("no export open")
        val id = r.resolve(uri.pathSegments) ?: throw FileNotFoundException("not in the export")
        return context!!.contentResolver.openFileDescriptor(r.docUri(id), "r")
    }

    override fun getType(uri: Uri): String = mimeFor(uri.lastPathSegment ?: "")

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
