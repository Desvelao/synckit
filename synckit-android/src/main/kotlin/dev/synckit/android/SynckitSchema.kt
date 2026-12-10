package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * synckit's tables, created inside the app's own database so that a local change and its outbox row
 * commit together. Call [create] from the app's Room `onCreate`/migration (or a callback, or at start-up:
 * it is idempotent and upgrades tables of older synckit versions), and [metadataColumns] for every synced
 * table.
 *
 * Version 2 (multi-server): outbox and state rows carry `server_id` (a [ServerRef] id); rows of version 1
 * become the [ServerRef.DEFAULT_ID] connection's. `synckit_file_upload` records which server has which file.
 */
object SynckitSchema {
    const val VERSION = 2

    private const val OUTBOX = """CREATE TABLE IF NOT EXISTS synckit_outbox (
            server_id TEXT NOT NULL DEFAULT '${ServerRef.DEFAULT_ID}',
            type TEXT NOT NULL,
            id TEXT NOT NULL,
            space_id TEXT NOT NULL,
            base_seq INTEGER NOT NULL,
            fields TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0,
            attachments TEXT,
            version INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY (server_id, type, id)
        )"""

    private const val STATE = """CREATE TABLE IF NOT EXISTS synckit_state (
            server_id TEXT NOT NULL DEFAULT '${ServerRef.DEFAULT_ID}',
            key TEXT NOT NULL,
            value TEXT NOT NULL,
            PRIMARY KEY (server_id, key)
        )"""

    val statements: List<String> = listOf(
        // One pending change per record and server; `fields` is a JSON object of the changed fields.
        OUTBOX,
        // Pull cursor and other sync state per server, updated in the same transaction as pulled records.
        STATE,
        // Local files by SHA-256: own files waiting for upload, and downloaded ones (cache).
        """CREATE TABLE IF NOT EXISTS synckit_files (
            sha256 TEXT PRIMARY KEY NOT NULL,
            size INTEGER NOT NULL,
            mime_type TEXT NOT NULL,
            state TEXT NOT NULL,
            last_access INTEGER NOT NULL
        )""",
        // Which server stores which file (uploaded there, or downloaded from there).
        """CREATE TABLE IF NOT EXISTS synckit_file_upload (
            server_id TEXT NOT NULL,
            sha256 TEXT NOT NULL,
            PRIMARY KEY (server_id, sha256)
        )""",
    )

    fun create(db: SupportSQLiteDatabase) = db.inTransaction {
        upgradeFromV1(this)
        statements.forEach(::execSQL)
    }

    /** Version 1 tables had no server: rebuild them keyed by server, moving every row to the default connection. */
    private fun upgradeFromV1(db: SupportSQLiteDatabase) {
        val d = ServerRef.DEFAULT_ID
        if (exists(db, "synckit_outbox") && !hasColumn(db, "synckit_outbox", "server_id")) {
            db.execSQL("ALTER TABLE synckit_outbox RENAME TO synckit_outbox_v1")
            db.execSQL(OUTBOX)
            db.execSQL(
                """INSERT INTO synckit_outbox (server_id, type, id, space_id, base_seq, fields, deleted, attachments, version)
                   SELECT '$d', type, id, space_id, base_seq, fields, deleted, attachments, version FROM synckit_outbox_v1 ORDER BY rowid""",
            )
            db.execSQL("DROP TABLE synckit_outbox_v1")
        }
        if (exists(db, "synckit_state") && !hasColumn(db, "synckit_state", "server_id")) {
            db.execSQL("ALTER TABLE synckit_state RENAME TO synckit_state_v1")
            db.execSQL(STATE)
            db.execSQL("INSERT INTO synckit_state (server_id, key, value) SELECT '$d', key, value FROM synckit_state_v1")
            db.execSQL("DROP TABLE synckit_state_v1")
        }
        if (exists(db, "synckit_files") && !exists(db, "synckit_file_upload")) {
            db.execSQL("CREATE TABLE synckit_file_upload (server_id TEXT NOT NULL, sha256 TEXT NOT NULL, PRIMARY KEY (server_id, sha256))")
            // Files that were uploaded or downloaded are on the one server version 1 knew.
            db.execSQL("INSERT INTO synckit_file_upload (server_id, sha256) SELECT '$d', sha256 FROM synckit_files WHERE state <> 'pending'")
        }
    }

    private fun exists(db: SupportSQLiteDatabase, table: String) =
        db.rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?", table) { it.str("name") }.isNotEmpty()

    private fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String) =
        db.rows("PRAGMA table_info($table)") { it.str("name") }.contains(column)

    /**
     * Columns every synced table needs: `server_seq` (0 until first synced), `space_id`, `deleted`
     * (if the app keeps soft deletes). Add them in the app's own schema or with these statements.
     */
    fun metadataColumns(table: String): List<String> = listOf(
        "ALTER TABLE $table ADD COLUMN server_seq INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE $table ADD COLUMN space_id TEXT",
    )
}
