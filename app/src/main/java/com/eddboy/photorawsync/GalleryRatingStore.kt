package com.eddboy.photorawsync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import androidx.core.database.sqlite.transaction
import java.io.IOException

internal data class CullingState(
    val stars: Int? = null,
    val rejected: Boolean = false,
    val selected: Boolean = false
) {
    val folder: GalleryFolder get() = when {
        rejected -> GalleryFolder.REJECTED
        selected -> GalleryFolder.SELECTED
        else -> GalleryFolder.ACTIVE
    }

    fun inFolder(folder: GalleryFolder): CullingState =
        copy(rejected = folder == GalleryFolder.REJECTED, selected = folder == GalleryFolder.SELECTED)
}

internal data class RatedDocument(
    val ratingId: Long,
    val state: CullingState,
    val uri: String,
    val size: Long?,
    val modified: Long,
    val digest: String?
) {
    fun matches(file: MediaDocument): Boolean =
        uri == file.uri.toString() && size == file.size && modified == file.modified
}

internal class GalleryRatingStore(context: Context) :
    SQLiteOpenHelper(context, "media_ratings.db", null, 3) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE ratings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                folder TEXT NOT NULL,
                stars INTEGER CHECK (stars BETWEEN 1 AND 5),
                rejected INTEGER NOT NULL DEFAULT 0 CHECK (rejected IN (0, 1)),
                selected INTEGER NOT NULL DEFAULT 0 CHECK (selected IN (0, 1))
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 1) {
            // Rebuild both tables because the original stars column cannot store unrated rejects.
            db.execSQL("CREATE TEMP TABLE ratings_v1 AS SELECT id, folder, stars FROM ratings")
            db.execSQL("CREATE TEMP TABLE rated_documents_v1 AS SELECT * FROM rated_documents")
            db.execSQL("DROP TABLE rated_documents")
            db.execSQL("DROP TABLE ratings")
            onCreate(db)
            db.execSQL("INSERT INTO ratings (id, folder, stars) SELECT id, folder, stars FROM ratings_v1")
            db.execSQL("INSERT INTO rated_documents SELECT * FROM rated_documents_v1")
            db.execSQL("DROP TABLE rated_documents_v1")
            db.execSQL("DROP TABLE ratings_v1")
        } else if (oldVersion == 2) {
            db.execSQL("ALTER TABLE ratings ADD COLUMN selected INTEGER NOT NULL DEFAULT 0 CHECK (selected IN (0, 1))")
        }
    }

    fun read(folder: Uri): List<RatedDocument> = readableDatabase.rawQuery(
        """
        SELECT ratings.id, ratings.stars, ratings.rejected, ratings.selected, rated_documents.uri, size, modified, digest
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
                        cursor.getLong(0),
                        CullingState(
                            if (cursor.isNull(1)) null else cursor.getInt(1),
                            cursor.getInt(2) != 0,
                            cursor.getInt(3) != 0
                        ),
                        cursor.getString(4),
                        if (cursor.isNull(5)) null else cursor.getLong(5),
                        cursor.getLong(6), cursor.getString(7)
                    )
                )
            }
        }
    }

    fun update(
        folder: Uri,
        files: List<MediaDocument>,
        transform: (CullingState) -> CullingState
    ): List<RatedDocument> =
        writableDatabase.transaction {
            val records = read(folder)
            val matches = records.filter { record -> files.any(record::matches) }
            val state = transform(matches.cullingState())
            require(state.stars == null || state.stars in 1..5)
            val ids = matches.mapTo(mutableSetOf(), RatedDocument::ratingId)
            val saved = if (state.stars == null && state.folder == GalleryFolder.ACTIVE) emptyList() else {
                val ratingId = insertOrThrow("ratings", null, ContentValues().apply {
                    put("folder", folder.toString())
                    put("stars", state.stars)
                    put("rejected", state.rejected)
                    put("selected", state.selected)
                })
                // Keep both variants attached when one is temporarily absent.
                val previous = records.filter { it.ratingId in ids }.distinctBy { it.uri }
                val current = files.map { file ->
                    val digest = records.firstOrNull { it.digest != null && it.matches(file) }?.digest
                    file.record(ratingId, state, digest)
                }
                val all = current + previous.filter { old -> current.none { it.uri == old.uri } }
                    .map { it.copy(ratingId = ratingId, state = state) }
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
                val replacement = file.record(old.ratingId, old.state, old.digest.takeIf { renamed })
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

    fun forgetDeleted(folder: Uri, file: MediaDocument) = writableDatabase.transaction {
        execSQL(
            """
            DELETE FROM rated_documents
            WHERE uri = ? AND size IS ? AND modified = ?
                AND rating_id IN (SELECT id FROM ratings WHERE folder = ?)
            """.trimIndent(),
            arrayOf<Any?>(file.uri.toString(), file.size, file.modified, folder.toString())
        )
        execSQL(
            """
            DELETE FROM ratings
            WHERE folder = ? AND NOT EXISTS (
                SELECT 1 FROM rated_documents WHERE rating_id = ratings.id
            )
            """.trimIndent(),
            arrayOf(folder.toString())
        )
    }

    fun relocate(folder: Uri, previous: List<MediaDocument>, current: MediaDocument) =
        writableDatabase.transaction {
            val record = read(folder).firstOrNull { entry -> previous.any(entry::matches) }
                ?: throw IOException("No culling record for moved document")
            writeDocument(current.record(record.ratingId, record.state, record.digest))
            if (record.uri != current.uri.toString()) {
                delete("rated_documents", "rating_id = ? AND uri = ?", arrayOf(record.ratingId.toString(), record.uri))
            }
        }

    fun replaceDocuments(
        folder: Uri,
        previous: List<MediaDocument>,
        updated: Map<MediaDocument, String>
    ): Boolean = writableDatabase.transaction {
        val records = read(folder).filter { record -> previous.any(record::matches) }
        val record = records.firstOrNull() ?: return@transaction false
        for (old in records) {
            delete("rated_documents", "rating_id = ? AND uri = ?", arrayOf(old.ratingId.toString(), old.uri))
        }
        for ((file, digest) in updated) writeDocument(file.record(record.ratingId, record.state, digest))
        true
    }

    private fun MediaDocument.record(id: Long, state: CullingState, digest: String?) =
        RatedDocument(id, state, uri.toString(), size, modified, digest)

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

internal fun List<RatedDocument>.cullingState(): CullingState = CullingState(
    stars = maxByOrNull(RatedDocument::ratingId)?.state?.stars,
    rejected = any { it.state.rejected },
    selected = any { it.state.selected }
)
