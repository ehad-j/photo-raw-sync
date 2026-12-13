package com.eddboy.photorawsync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import androidx.core.database.sqlite.transaction

internal data class RatedDocument(
    val ratingId: Long,
    val stars: Int,
    val uri: String,
    val size: Long?,
    val modified: Long,
    val digest: String?
) {
    fun matches(file: MediaDocument): Boolean =
        uri == file.uri.toString() && size == file.size && modified == file.modified
}

internal class GalleryRatingStore(context: Context) :
    SQLiteOpenHelper(context, "media_ratings.db", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE ratings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                folder TEXT NOT NULL,
                stars INTEGER NOT NULL CHECK (stars BETWEEN 1 AND 5)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX ratings_folder ON ratings (folder)")
        db.execSQL(
            """
            CREATE TABLE rated_documents (
                rating_id INTEGER NOT NULL REFERENCES ratings(id) ON DELETE CASCADE,
                uri TEXT NOT NULL,
                size INTEGER,
                modified INTEGER NOT NULL,
                digest TEXT,
                PRIMARY KEY (rating_id, uri)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun read(folder: Uri): List<RatedDocument> = readableDatabase.rawQuery(
        """
        SELECT ratings.id, ratings.stars, rated_documents.uri, size, modified, digest
        FROM ratings JOIN rated_documents ON rated_documents.rating_id = ratings.id
        WHERE ratings.folder = ?
        ORDER BY ratings.id DESC
        """.trimIndent(),
        arrayOf(folder.toString())
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    RatedDocument(
                        cursor.getLong(0), cursor.getInt(1), cursor.getString(2),
                        if (cursor.isNull(3)) null else cursor.getLong(3),
                        cursor.getLong(4), cursor.getString(5)
                    )
                )
            }
        }
    }

    fun set(folder: Uri, files: List<MediaDocument>, stars: Int?): List<RatedDocument> =
        writableDatabase.transaction {
            require(stars == null || stars in 1..5)
            val records = read(folder)
            val ids = records.filter { record -> files.any(record::matches) }
                .mapTo(mutableSetOf(), RatedDocument::ratingId)
            val saved = if (stars == null) emptyList() else {
                val ratingId = insertOrThrow("ratings", null, ContentValues().apply {
                    put("folder", folder.toString())
                    put("stars", stars)
                })
                // Keep both variants attached when one is temporarily absent.
                val previous = records.filter { it.ratingId in ids }.distinctBy { it.uri }
                val current = files.map { file ->
                    val digest = records.firstOrNull { it.digest != null && it.matches(file) }?.digest
                    file.record(ratingId, stars, digest)
                }
                val all = current + previous.filter { old -> current.none { it.uri == old.uri } }
                    .map { it.copy(ratingId = ratingId, stars = stars) }
                all.forEach { writeDocument(it) }
                current
            }
            for (id in ids) delete("ratings", "id = ?", arrayOf(id.toString()))
            saved
        }

    fun rememberDigest(folder: Uri, record: RatedDocument, digest: String) =
        writableDatabase.transaction {
            // A newer edit can carry this same document to a new rating row while hashing.
            val current = read(folder).firstOrNull {
                it.uri == record.uri && it.size == record.size && it.modified == record.modified
            }
            if (current != null && current.digest == null) writeDocument(current.copy(digest = digest))
        }

    fun attach(folder: Uri, additions: List<Pair<RatedDocument, MediaDocument>>, renamed: Boolean): Boolean =
        writableDatabase.transaction {
            val records = read(folder).toMutableList()
            var changed = false
            for ((old, file) in additions) {
                if (old !in records || records.any { it.matches(file) }) continue
                val replacement = file.record(old.ratingId, old.stars, old.digest.takeIf { renamed })
                writeDocument(replacement)
                if (renamed && replacement.uri != old.uri) {
                    delete("rated_documents", "rating_id = ? AND uri = ?", arrayOf(old.ratingId.toString(), old.uri))
                    records.remove(old)
                }
                records.add(replacement)
                changed = true
            }
            changed
        }

    private fun MediaDocument.record(id: Long, stars: Int, digest: String?) =
        RatedDocument(id, stars, uri.toString(), size, modified, digest)

    private fun SQLiteDatabase.writeDocument(record: RatedDocument) {
        insertWithOnConflict("rated_documents", null, ContentValues().apply {
            put("rating_id", record.ratingId)
            put("uri", record.uri)
            put("size", record.size)
            put("modified", record.modified)
            put("digest", record.digest)
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
    }
}
