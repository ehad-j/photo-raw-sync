package com.eddboy.photorawsync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.io.IOException
import java.util.Locale

internal class ImportHistory(context: Context) :
    SQLiteOpenHelper(context, "import_history.db", null, 6) {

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
        createReplacements(db)
        createFileFingerprints(db)
        createUnverifiedStages(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE imports ADD COLUMN imported INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE imports SET imported = 1 WHERE staging_name IS NULL")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE imports ADD COLUMN skip_missing INTEGER NOT NULL DEFAULT 1")
        }
        if (oldVersion < 4) createReplacements(db)
        if (oldVersion < 5) {
            createFileFingerprints(db)
        } else if (oldVersion < 6) {
            db.execSQL("ALTER TABLE source_fingerprints RENAME TO file_fingerprints")
        }
        if (oldVersion < 6) createUnverifiedStages(db)
    }

    private fun createFileFingerprints(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE file_fingerprints (
                destination TEXT NOT NULL,
                uri TEXT NOT NULL,
                size INTEGER NOT NULL,
                modified INTEGER NOT NULL,
                digest TEXT NOT NULL,
                PRIMARY KEY (destination, uri)
            )
            """.trimIndent()
        )
    }

    fun fingerprint(destination: String, file: MediaDocument): String? {
        val size = file.size ?: return null
        if (file.modified <= 0) return null
        return readableDatabase.rawQuery(
            """
            SELECT digest FROM file_fingerprints
            WHERE destination = ? AND uri = ? AND size = ? AND modified = ?
            """.trimIndent(),
            arrayOf(destination, file.uri.toString(), size.toString(), file.modified.toString())
        ).use { if (it.moveToFirst()) it.getString(0) else null }
    }

    fun rememberFingerprint(destination: String, file: MediaDocument, digest: String) {
        val size = file.size ?: return
        if (file.modified <= 0) return
        writableDatabase.replaceOrThrow("file_fingerprints", null, ContentValues().apply {
            put("destination", destination)
            put("uri", file.uri.toString())
            put("size", size)
            put("modified", file.modified)
            put("digest", digest)
        })
    }

    fun forgetFingerprint(destination: String, file: MediaDocument) {
        writableDatabase.delete(
            "file_fingerprints", "destination = ? AND uri = ?", arrayOf(destination, file.uri.toString())
        )
    }

    private fun createUnverifiedStages(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE unverified_stages (
                destination TEXT NOT NULL,
                staging_name TEXT NOT NULL,
                PRIMARY KEY (destination, staging_name)
            )
            """.trimIndent()
        )
    }

    fun unverifiedStages(destination: String): List<String> = readableDatabase.rawQuery(
        "SELECT staging_name FROM unverified_stages WHERE destination = ?", arrayOf(destination)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.getString(0))
        }
    }

    fun recordUnverifiedStage(destination: String, stagingName: String) {
        writableDatabase.insertOrThrow("unverified_stages", null, ContentValues().apply {
            put("destination", destination)
            put("staging_name", stagingName)
        })
    }

    fun removeUnverifiedStage(destination: String, stagingName: String) {
        writableDatabase.delete(
            "unverified_stages", "destination = ? AND staging_name = ?", arrayOf(destination, stagingName)
        )
    }

    fun commitVerifiedStage(destination: String, file: MediaDocument, entry: PendingImport) =
        writableDatabase.transaction {
            begin(destination, entry)
            markReady(destination, entry.digest)
            rememberFingerprint(destination, file, entry.digest)
            removeUnverifiedStage(destination, entry.stagingName)
        }

    private fun createReplacements(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE replacements (
                destination TEXT NOT NULL,
                original_digest TEXT NOT NULL,
                edited_digest TEXT NOT NULL,
                edited_size INTEGER NOT NULL,
                PRIMARY KEY (destination, edited_digest, original_digest)
            )
            """.trimIndent()
        )
    }

    fun replacements(destination: String): Map<String, List<EditedImport>> = readableDatabase.rawQuery(
        "SELECT original_digest, edited_digest, edited_size FROM replacements WHERE destination = ?",
        arrayOf(destination)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.getString(1) to EditedImport(cursor.getString(0), cursor.getLong(2)))
        }.groupBy({ it.first }, { it.second })
    }

    fun rememberReplacement(destination: String, name: String, original: String, edited: String, size: Long) {
        if (original == edited) return
        writableDatabase.transaction {
            insertWithOnConflict("imports", null, ContentValues().apply {
                put("destination", destination)
                put("digest", original)
                put("original_name", name)
                put("imported", 1)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            execSQL(
                """
                INSERT OR IGNORE INTO replacements (destination, original_digest, edited_digest, edited_size)
                SELECT destination, original_digest, ?, ? FROM replacements
                WHERE destination = ? AND edited_digest = ? AND original_digest != ?
                """.trimIndent(),
                arrayOf<Any>(edited, size, destination, original, edited)
            )
            execSQL(
                "INSERT OR IGNORE INTO replacements VALUES (?, ?, ?, ?)",
                arrayOf<Any>(destination, original, edited, size)
            )
        }
    }

    fun contains(destination: String, digest: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM imports WHERE destination = ? AND digest = ? AND imported = 1",
            arrayOf(destination, digest)
        ).use { it.moveToFirst() }

    fun suppressedNames(destination: String): Set<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT original_name FROM imports WHERE destination = ? AND imported = 1 AND skip_missing = 1",
        arrayOf(destination)
    ).use { cursor ->
        buildSet {
            while (cursor.moveToNext()) add(cursor.getString(0).lowercase(Locale.ROOT))
        }
    }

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

internal data class EditedImport(val originalDigest: String, val size: Long)

internal data class PendingImport(
    val digest: String,
    val originalName: String,
    val stagingName: String,
    val ready: Boolean = false
)
