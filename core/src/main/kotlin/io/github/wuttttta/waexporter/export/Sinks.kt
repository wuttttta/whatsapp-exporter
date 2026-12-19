package io.github.wuttttta.waexporter.export

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Where the export goes. Files are written one at a time, start to finish, so a ZIP stream
 * works as well as a folder.
 */
interface ExportSink : Closeable {
    /** Creates [path] (with "/" separators) and lets [block] write it. */
    fun write(path: String, compressible: Boolean = true, block: (OutputStream) -> Unit)
}

/** Reads WhatsApp's media files, by path relative to the WhatsApp folder ("Media/…"). */
fun interface MediaSource {
    fun open(relativePath: String): InputStream?
}

class ZipSink(out: OutputStream) : ExportSink {
    private val zip = ZipOutputStream(BufferedOutputStream(out, 256 * 1024))
    private val names = HashSet<String>()

    override fun write(path: String, compressible: Boolean, block: (OutputStream) -> Unit) {
        require(names.add(path)) { "Duplicate export path" }
        // Photos and videos are already compressed: store them (level 0) so the ZIP is fast.
        zip.setLevel(if (compressible) Deflater.DEFAULT_COMPRESSION else Deflater.NO_COMPRESSION)
        zip.putNextEntry(ZipEntry(path))
        block(object : OutputStream() {
            override fun write(b: Int) = zip.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = zip.write(b, off, len)
            override fun close() {}
        })
        zip.closeEntry()
    }

    override fun close() = zip.close()
}

/** A plain folder on a file system (used by tests; the app writes through the Storage Access Framework). */
class DirSink(private val root: File) : ExportSink {
    override fun write(path: String, compressible: Boolean, block: (OutputStream) -> Unit) {
        val f = File(root, path)
        f.parentFile?.mkdirs()
        BufferedOutputStream(f.outputStream()).use(block)
    }

    override fun close() {}
}

object PathNames {
    private val UNSAFE = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")

    /** A file name made from a chat name: keeps letters of any script, drops what file systems reject. */
    fun safe(name: String, fallback: String): String {
        val cleaned = UNSAFE.replace(name, "_").trim().trim('.').replace(Regex("\\s+"), " ")
        val cut = if (cleaned.length > 60) cleaned.take(60).trim() else cleaned
        return cut.ifEmpty { fallback }
    }

    /** Media path relative to the WhatsApp folder, from what message_media.file_path holds. */
    fun mediaRelative(filePath: String): String? {
        val p = filePath.replace('\\', '/')
        val i = p.indexOf("Media/")
        val rel = if (i >= 0) p.substring(i) else p.trimStart('/')
        if (rel.isEmpty() || rel.split('/').any { it == ".." || it == "." }) return null
        return rel
    }
}
