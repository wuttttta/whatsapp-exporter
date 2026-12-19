package io.github.wuttttta.waexporter

import io.github.wuttttta.waexporter.db.SqlDb
import io.github.wuttttta.waexporter.db.SqlRow
import java.io.Closeable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** The test stand-in for the app's android.database.sqlite implementation. */
class JdbcDb(file: File) : SqlDb, Closeable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")

    override fun query(sql: String, onRow: (SqlRow) -> Unit) {
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val meta = rs.metaData
                val index = (1..meta.columnCount).associateBy { meta.getColumnLabel(it).lowercase() }
                val row = Row(rs, index)
                while (rs.next()) onRow(row)
            }
        }
    }

    override fun execute(sql: String) {
        conn.createStatement().use { it.execute(sql) }
    }

    private class Row(private val rs: ResultSet, private val index: Map<String, Int>) : SqlRow {
        private fun obj(c: String): Any? = rs.getObject(index[c.lowercase()] ?: error("No column $c"))
        override fun isNull(column: String) = obj(column) == null
        override fun long(column: String): Long? = when (val o = obj(column)) {
            null -> null
            is Number -> o.toLong()
            is String -> o.toLongOrNull()
            else -> null
        }
        override fun double(column: String): Double? = (obj(column) as? Number)?.toDouble()
        override fun text(column: String): String? = when (val o = obj(column)) {
            null, is ByteArray -> null
            else -> o.toString()
        }
        override fun isBlob(column: String) = obj(column) is ByteArray
    }

    override fun close() = conn.close()
}
