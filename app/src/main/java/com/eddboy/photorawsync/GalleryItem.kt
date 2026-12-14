package com.eddboy.photorawsync

import android.net.Uri
import java.util.Locale

internal data class GalleryItem(
    val primary: MediaDocument,
    val rawAlternative: MediaDocument? = null,
    val rating: Int? = null,
    val rejected: Boolean = false
) {
    val cullingState: CullingState get() = CullingState(rating, rejected)

    val files: List<MediaDocument>
        get() = listOfNotNull(primary, rawAlternative)

    val hasArchivedFiles: Boolean get() = files.any(MediaDocument::inRejectedFolder)
    val archived: Boolean get() = files.all(MediaDocument::inRejectedFolder)

    val modified: Long
        get() = maxOf(primary.modified, rawAlternative?.modified ?: primary.modified)

    fun variant(preferRaw: Boolean): MediaDocument =
        if (preferRaw) rawAlternative ?: primary else primary

    fun contains(uri: Uri): Boolean = primary.uri == uri || rawAlternative?.uri == uri
}

private val MediaDocument.galleryStem get() = name.substringBeforeLast('.').lowercase(Locale.ROOT)

internal fun availableStandaloneJpegName(name: String, documents: Collection<MediaDocument>): String {
    val reserved = buildSet {
        documents.forEach { add(it.name.lowercase(Locale.ROOT)) }
        // A JPEG copy with an existing RAW stem could become that RAW's paired JPEG.
        documents.filter { it.isRaw && it.isGalleryMedia() }.forEach { add("${it.galleryStem}.jpg") }
    }
    return availableDocumentName(name, reserved)
}

internal fun groupGalleryItems(documents: List<MediaDocument>): List<GalleryItem> =
    documents.groupBy { it.galleryStem }
        .values
        .flatMap { files ->
            // Pair only when there is exactly one JPEG and one RAW with this name.
            val jpeg = files.singleOrNull(MediaDocument::isJpeg)
            val raw = files.singleOrNull(MediaDocument::isRaw)
            if (jpeg == null || raw == null) {
                files.map { GalleryItem(it) }
            } else {
                files.filterNot { it == raw }.map { file ->
                    GalleryItem(file, if (file == jpeg) raw else null)
                }
            }
        }
        .sortedWith(galleryOrder)

internal val galleryOrder = compareByDescending<GalleryItem> { it.modified }
    .thenBy { it.primary.name }
    .thenBy { it.primary.uri.toString() }
