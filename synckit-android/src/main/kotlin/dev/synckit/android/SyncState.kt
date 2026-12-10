package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.synckit.protocol.SynckitJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** Sync bookkeeping of one server in `synckit_state`, written in the same transaction as the data it describes. */
internal object SyncState {
    private const val CURSOR = "cursor"
    private const val KNOWN_SPACES = "known_spaces"
    private const val INITIAL_UPLOAD = "initial_upload_done"
    private const val PUBLIC_FEEDS = "public_feeds"
    private const val FEED_CURSOR = "feed_cursor:"
    private val strings = ListSerializer(String.serializer())

    fun cursor(db: SupportSQLiteDatabase, server: String = ServerRef.DEFAULT_ID): Long = get(db, server, CURSOR)?.toLongOrNull() ?: 0
    fun setCursor(db: SupportSQLiteDatabase, v: Long, server: String = ServerRef.DEFAULT_ID) = put(db, server, CURSOR, v.toString())

    fun knownSpaces(db: SupportSQLiteDatabase, server: String = ServerRef.DEFAULT_ID): Set<String> = getSet(db, server, KNOWN_SPACES)
    fun setKnownSpaces(db: SupportSQLiteDatabase, v: Set<String>, server: String = ServerRef.DEFAULT_ID) = putSet(db, server, KNOWN_SPACES, v)

    fun initialUploadDone(db: SupportSQLiteDatabase, server: String = ServerRef.DEFAULT_ID): Boolean = get(db, server, INITIAL_UPLOAD) == "true"
    fun setInitialUploadDone(db: SupportSQLiteDatabase, server: String = ServerRef.DEFAULT_ID) = put(db, server, INITIAL_UPLOAD, "true")

    /** Public feeds a [ConnectionMode.PUBLIC] connection follows (kept on the phone: following needs no account). */
    fun publicFeeds(db: SupportSQLiteDatabase, server: String): Set<String> = getSet(db, server, PUBLIC_FEEDS)
    fun setPublicFeeds(db: SupportSQLiteDatabase, server: String, v: Set<String>) = putSet(db, server, PUBLIC_FEEDS, v)

    fun feedCursor(db: SupportSQLiteDatabase, server: String, feed: String): Long = get(db, server, FEED_CURSOR + feed)?.toLongOrNull() ?: 0
    fun setFeedCursor(db: SupportSQLiteDatabase, server: String, feed: String, v: Long) = put(db, server, FEED_CURSOR + feed, v.toString())
    fun dropFeedCursor(db: SupportSQLiteDatabase, server: String, feed: String) {
        db.delete("synckit_state", "server_id = ? AND key = ?", arrayOf(server, FEED_CURSOR + feed))
    }

    /** Forgets cursor and spaces of [server] (sign-out); local data, the outbox and public follows stay. */
    fun reset(db: SupportSQLiteDatabase, server: String = ServerRef.DEFAULT_ID) {
        db.delete("synckit_state", "server_id = ? AND key IN (?, ?, ?)", arrayOf(server, CURSOR, KNOWN_SPACES, INITIAL_UPLOAD))
    }

    /** Forgets everything about [server] (the connection was removed). */
    fun forget(db: SupportSQLiteDatabase, server: String) {
        db.delete("synckit_state", "server_id = ?", arrayOf(server))
    }

    private fun getSet(db: SupportSQLiteDatabase, server: String, key: String): Set<String> =
        get(db, server, key)?.let { SynckitJson.decodeFromString(strings, it).toSet() } ?: emptySet()

    private fun putSet(db: SupportSQLiteDatabase, server: String, key: String, v: Set<String>) =
        put(db, server, key, SynckitJson.encodeToString(strings, v.sorted()))

    private fun get(db: SupportSQLiteDatabase, server: String, key: String): String? =
        db.rows("SELECT value FROM synckit_state WHERE server_id = ? AND key = ?", server, key) { it.str("value") }.firstOrNull()

    private fun put(db: SupportSQLiteDatabase, server: String, key: String, value: String) {
        db.insert("synckit_state", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE, values("server_id" to server, "key" to key, "value" to value))
    }
}
