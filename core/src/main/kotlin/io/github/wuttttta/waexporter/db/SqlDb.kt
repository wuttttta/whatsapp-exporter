package io.github.wuttttta.waexporter.db

/**
 * The little the exporter needs from SQLite. The app implements it on android.database.sqlite,
 * the tests on JDBC, so the same queries run in both.
 *
 * Queries never take bound arguments: every value spliced in is a number read from the
 * database itself (row ids), so there is nothing to inject.
 */
interface SqlDb {
    fun query(sql: String, onRow: (SqlRow) -> Unit)

    /** Runs a statement that returns nothing. Only used to add indexes to our private copy. */
    fun execute(sql: String) {}
}

interface SqlRow {
    fun isNull(column: String): Boolean
    fun long(column: String): Long?
    fun double(column: String): Double?
    /** Text, or null. A BLOB in a text column comes back as null; see [isBlob]. */
    fun text(column: String): String?
    fun isBlob(column: String): Boolean
}

/** Table and column names, read once, so queries can leave out what an older schema lacks. */
class Schema(private val db: SqlDb) {
    val tables: Set<String> = buildSet {
        db.query("SELECT name FROM sqlite_master WHERE type IN ('table','view')") { add(it.text("name")!!.lowercase()) }
    }
    private val columnCache = HashMap<String, Set<String>>()

    fun has(table: String) = table.lowercase() in tables

    fun columns(table: String): Set<String> = columnCache.getOrPut(table.lowercase()) {
        if (!has(table)) emptySet() else buildSet {
            db.query("PRAGMA table_info(\"$table\")") { add(it.text("name")!!.lowercase()) }
        }
    }

    fun has(table: String, column: String) = column.lowercase() in columns(table)

    /** `table.column AS alias`, or `NULL AS alias` if the column is not there. */
    fun col(table: String, column: String, alias: String, tableAlias: String = table) =
        if (has(table, column)) "$tableAlias.$column AS $alias" else "NULL AS $alias"
}

/** First row's column `v`: callers alias their single column as v. */
fun SqlDb.queryLong(sql: String): Long? {
    var v: Long? = null
    var seen = false
    query(sql) { if (!seen) { seen = true; v = it.long("v") } }
    return v
}
