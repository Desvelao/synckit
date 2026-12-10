package dev.synckit.android

import android.content.ContentValues
import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase

/** Runs [block] in a transaction (joins the caller's when one is open, as Room does). */
inline fun <T> SupportSQLiteDatabase.inTransaction(block: SupportSQLiteDatabase.() -> T): T {
    beginTransaction()
    try {
        return block().also { setTransactionSuccessful() }
    } finally {
        endTransaction()
    }
}

internal inline fun <T> SupportSQLiteDatabase.rows(sql: String, vararg args: Any?, read: (Cursor) -> T): List<T> =
    query(sql, args).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

internal fun Cursor.str(col: String): String? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
internal fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))

internal fun values(vararg pairs: Pair<String, Any?>) = ContentValues().apply {
    pairs.forEach { (k, v) ->
        when (v) {
            null -> putNull(k)
            is String -> put(k, v)
            is Long -> put(k, v)
            is Int -> put(k, v)
            is Boolean -> put(k, if (v) 1 else 0)
            else -> error("unsupported $v")
        }
    }
}
