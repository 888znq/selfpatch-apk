package com.selfpatch.app.odonata

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Task 2 (ODONATA / t2-3): Incremental POSIX inode + mtime + size change detector
 * backed by SQLite WAL so unchanged files skip re-hashing on subsequent scans.
 */
class OdonataInodeIndex(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "odonata_inode_index.db"
        private const val DB_VERSION = 1
        private const val TABLE = "file_index"
    }

    data class IndexedEntry(
        val path: String,
        val inode: Long,
        val dev: Long,
        val mtimeSec: Long,
        val sizeBytes: Long,
        val sha256: String,
        val entropy: Double,
        val flags: Int,
        val lastSeenRun: Long,
    )

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                path TEXT PRIMARY KEY,
                inode INTEGER NOT NULL,
                dev INTEGER NOT NULL,
                mtime_sec INTEGER NOT NULL,
                size_bytes INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                entropy REAL NOT NULL,
                flags INTEGER NOT NULL DEFAULT 0,
                last_seen_run INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_odonata_run ON $TABLE(last_seen_run)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        onCreate(db)
    }

    fun getEntry(path: String): IndexedEntry? {
        val db = readableDatabase
        db.query(
            TABLE,
            arrayOf("path", "inode", "dev", "mtime_sec", "size_bytes", "sha256", "entropy", "flags", "last_seen_run"),
            "path = ?",
            arrayOf(path),
            null,
            null,
            null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            return IndexedEntry(
                path = c.getString(0),
                inode = c.getLong(1),
                dev = c.getLong(2),
                mtimeSec = c.getLong(3),
                sizeBytes = c.getLong(4),
                sha256 = c.getString(5),
                entropy = c.getDouble(6),
                flags = c.getInt(7),
                lastSeenRun = c.getLong(8),
            )
        }
    }

    fun markSeen(path: String, runId: Long) {
        val cv = ContentValues().apply { put("last_seen_run", runId) }
        writableDatabase.update(TABLE, cv, "path = ?", arrayOf(path))
    }

    fun upsert(entry: IndexedEntry) {
        val cv = ContentValues().apply {
            put("path", entry.path)
            put("inode", entry.inode)
            put("dev", entry.dev)
            put("mtime_sec", entry.mtimeSec)
            put("size_bytes", entry.sizeBytes)
            put("sha256", entry.sha256)
            put("entropy", entry.entropy)
            put("flags", entry.flags)
            put("last_seen_run", entry.lastSeenRun)
        }
        writableDatabase.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Removes entries not seen under scannedRoots during runId and returns deleted paths. */
    fun pruneDeletedUnder(scannedRoots: List<String>, runId: Long): List<String> {
        val db = writableDatabase
        val deleted = mutableListOf<String>()
        db.query(
            TABLE,
            arrayOf("path"),
            "last_seen_run < ?",
            arrayOf(runId.toString()),
            null,
            null,
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                if (scannedRoots.any { root -> p == root || p.startsWith("$root/") }) {
                    deleted.add(p)
                }
            }
        }
        deleted.forEach { p ->
            db.delete(TABLE, "path = ?", arrayOf(p))
        }
        return deleted
    }

    fun allSortedDigests(limit: Int = 2000): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        readableDatabase.query(
            TABLE,
            arrayOf("path", "sha256"),
            null,
            null,
            null,
            null,
            "path ASC",
            limit.toString(),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(c.getString(0) to c.getString(1))
            }
        }
        return out
    }

    fun totalCount(): Long {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }
}
