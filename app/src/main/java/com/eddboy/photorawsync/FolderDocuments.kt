package com.eddboy.photorawsync

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.util.Locale

internal class FolderDocuments(private val resolver: ContentResolver) {
    fun children(tree: Uri, parentId: String = DocumentsContract.getTreeDocumentId(tree)): List<MediaDocument> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return resolver.query(uri, PROJECTION, null, null)?.use { cursor ->
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                cursor.extras.getString(DocumentsContract.EXTRA_ERROR) != null
            ) {
                throw IOException("Folder listing unavailable")
            }
            buildList {
                while (cursor.moveToNext()) add(cursor.mediaDocument(tree))
            }
        } ?: throw IOException("Could not read the folder")
    }

    fun document(tree: Uri, uri: Uri): MediaDocument =
        documentOrNull(tree, uri) ?: throw IOException("Could not read the document")

    fun documentOrNull(tree: Uri, uri: Uri): MediaDocument? {
        val scoped = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(uri))
        return resolver.query(scoped, PROJECTION, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.mediaDocument(tree) else null
        }
    }

    private fun Cursor.mediaDocument(tree: Uri): MediaDocument {
        val modifiedColumn = getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        val flagsColumn = getColumnIndex(Document.COLUMN_FLAGS)
        return MediaDocument(
            uri = DocumentsContract.buildDocumentUriUsingTree(tree, getString(0)),
            name = getString(1),
            mime = getString(2).orEmpty(),
            size = if (isNull(3)) null else getLong(3).takeIf { it >= 0 },
            modified = if (modifiedColumn < 0 || isNull(modifiedColumn)) 0L else getLong(modifiedColumn),
            flags = if (flagsColumn < 0 || isNull(flagsColumn)) 0 else getInt(flagsColumn)
        )
    }

    companion object {
        private val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
        )
    }
}

internal data class MediaDocument(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long?,
    val modified: Long = 0,
    val flags: Int = 0,
    val galleryFolder: GalleryFolder = GalleryFolder.ACTIVE
) {
    private val extension get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    val isRaw get() = extension in RAW_EXTENSIONS
    val isJpeg get() = extension == "jpg" || extension == "jpeg"
    val isVideo get() = mime.startsWith("video/") || extension in VIDEO_EXTENSIONS
    val isTemporary get() = name.startsWith(IMPORT_STAGING_PREFIX) || MEDIA_STORE_TEMP_NAME.matches(name)

    fun isMedia(): Boolean = mime.startsWith("image/") || isVideo || extension in CAMERA_IMAGE_EXTENSIONS

    fun isGalleryMedia(): Boolean = mime != Document.MIME_TYPE_DIR && !isTemporary &&
        (isVideo || mime.startsWith("image/") || extension in PHOTO_EXTENSIONS || isRaw)

    companion object {
        private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "heic", "heif", "png", "webp", "gif", "bmp", "avif")
        private val RAW_EXTENSIONS = setOf("raf", "dng", "arw", "cr2", "cr3", "nef", "nrw", "rw2", "orf", "pef", "srw")
        private val CAMERA_IMAGE_EXTENSIONS = setOf("raf", "jpg", "jpeg", "heif", "heic")
        private val VIDEO_EXTENSIONS = setOf("mov", "mp4")
        // A provider can list MediaStore trash and pending files beside the active copies.
        private val MEDIA_STORE_TEMP_NAME = Regex("""\.(pending|trashed)-\d+-.+""", RegexOption.IGNORE_CASE)
    }
}

internal enum class GalleryFolder(val directoryName: String? = null) {
    ACTIVE, SELECTED("_selected"), REJECTED("_rejected");

    companion object {
        fun fromName(name: String?, fallback: GalleryFolder = ACTIVE): GalleryFolder =
            entries.firstOrNull { it.name == name } ?: fallback
    }
}

internal fun Collection<MediaDocument>.cullingDirectory(folder: GalleryFolder): MediaDocument? =
    singleOrNull { it.name == folder.directoryName && it.mime == Document.MIME_TYPE_DIR }

internal const val IMPORT_STAGING_PREFIX = ".photorawsync-"

internal fun availableDocumentName(name: String, existingNames: Set<String>): String {
    if (name.lowercase(Locale.ROOT) !in existingNames) return name
    val stem = name.substringBeforeLast('.', name)
    val suffix = name.removePrefix(stem)
    var number = 2
    while (true) {
        val candidate = "$stem ($number)$suffix"
        if (candidate.lowercase(Locale.ROOT) !in existingNames) return candidate
        number++
    }
}
