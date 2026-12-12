package com.eddboy.photorawsync

import android.content.ContentResolver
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
            val modifiedColumn = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1)
                    val mime = cursor.getString(2).orEmpty()
                    val size = if (cursor.isNull(3)) null else cursor.getLong(3).takeIf { it >= 0 }
                    val modified = if (modifiedColumn < 0 || cursor.isNull(modifiedColumn)) 0L
                    else cursor.getLong(modifiedColumn)
                    add(MediaDocument(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime, size, modified))
                }
            }
        } ?: throw IOException("Could not read the folder")
    }

    companion object {
        private val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
        )
    }
}

internal data class MediaDocument(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long?,
    val modified: Long = 0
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

internal const val IMPORT_STAGING_PREFIX = ".photorawsync-"
