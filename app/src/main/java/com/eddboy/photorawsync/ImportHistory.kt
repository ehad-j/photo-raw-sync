package com.eddboy.photorawsync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.io.IOException

internal class ImportHistory(context: Context) :
    SQLiteOpenHelper(context, "import_history.db", null, 3) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE imports (
                destination TEXT NOT NULL,
                digest TEXT NOT NULL,
                original_name TEXT NOT NULL,
                staging_name TEXT,
                ready INTEGER NOT NULL DEFAULT 0,
                imported INTEGER NOT NULL DEFAULT 0,
                skip_missing INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY (destination, digest)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE imports ADD COLUMN imported INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE imports SET imported = 1 WHERE staging_name IS NULL")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE imports ADD COLUMN skip_missing INTEGER NOT NULL DEFAULT 1")
        }
    }

    fun contains(destination: String, digest: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM imports WHERE destination = ? AND digest = ? AND imported = 1",
            arrayOf(destination, digest)
        ).use { it.moveToFirst() }

    fun clearedDigests(destination: String): Set<String> =
        readableDatabase.rawQuery(
            "SELECT digest FROM imports WHERE destination = ? AND imported = 1 AND skip_missing = 0",
            arrayOf(destination)
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }

    fun clearDeletedHistory() {
        // Keep the copy journal so existing imports can be recognized on the next sync.
        writableDatabase.execSQL("UPDATE imports SET skip_missing = 0 WHERE skip_missing = 1")
    }

    fun rememberPresentCopy(destination: String, digest: String) {
        writableDatabase.update(
            "imports", ContentValues().apply { put("skip_missing", 1) },
            "destination = ? AND digest = ? AND imported = 1", arrayOf(destination, digest)
        )
    }

    fun rememberArchivedCopy(destination: String, digest: String, name: String) =
        writableDatabase.transaction {
            insertWithOnConflict("imports", null, ContentValues().apply {
                put("destination", destination)
                put("digest", digest)
                put("original_name", name)
                put("imported", 1)
            }, SQLiteDatabase.CONFLICT_IGNORE)

            val updated = update(
                "imports", ContentValues().apply { put("skip_missing", 1) },
                "destination = ? AND digest = ? AND imported = 1 AND staging_name IS NULL",
                arrayOf(destination, digest)
            )
            if (updated == 0) throw IOException("The copy journal still has a pending import for this file")
        }

    fun pending(destination: String): List<PendingImport> =
        readableDatabase.rawQuery(
            """
            SELECT digest, original_name, staging_name, ready FROM imports
            WHERE destination = ? AND staging_name IS NOT NULL
            """.trimIndent(),
            arrayOf(destination)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(PendingImport(
                        cursor.getString(0), cursor.getString(1),
                        cursor.getString(2), cursor.getInt(3) != 0
                    ))
                }
            }
        }

    fun begin(destination: String, entry: PendingImport) {
        val db = writableDatabase
        val staging = ContentValues().apply {
            put("original_name", entry.originalName)
            put("staging_name", entry.stagingName)
            put("ready", 0)
        }
        // Restoring a missing file stages a new copy alongside its existing import record.
        val updated = db.update(
            "imports", staging, "destination = ? AND digest = ?", arrayOf(destination, entry.digest)
        )
        if (updated == 0) {
            staging.put("destination", destination)
            staging.put("digest", entry.digest)
            db.insertOrThrow("imports", null, staging)
        }
    }

    fun markReady(destination: String, digest: String) {
        writableDatabase.update(
            "imports", ContentValues().apply { put("ready", 1) },
            "destination = ? AND digest = ?", arrayOf(destination, digest)
        )
    }

    fun finish(destination: String, digest: String, published: Boolean = true) {
        // Completed rows also stand for imports the user has since deleted from the phone.
        writableDatabase.update(
            "imports", ContentValues().apply {
                putNull("staging_name")
                put("ready", 0)
                put("imported", 1)
                if (published) put("skip_missing", 1)
            },
            "destination = ? AND digest = ?", arrayOf(destination, digest)
        )
    }

    fun discard(destination: String, digest: String) {
        val db = writableDatabase
        val key = arrayOf(destination, digest)
        db.update(
            "imports", ContentValues().apply {
                putNull("staging_name")
                put("ready", 0)
            },
            "destination = ? AND digest = ? AND imported = 1", key
        )
        db.delete("imports", "destination = ? AND digest = ? AND imported = 0", key)
    }
}

internal data class PendingImport(
    val digest: String,
    val originalName: String,
    val stagingName: String,
    val ready: Boolean = false
)
