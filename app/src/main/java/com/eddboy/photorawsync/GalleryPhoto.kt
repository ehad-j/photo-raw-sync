package com.eddboy.photorawsync

import android.net.Uri
import java.util.Locale

internal data class GalleryPhoto(
    val primary: MediaDocument,
    val rawAlternative: MediaDocument? = null
) {
    val modified: Long
        get() = maxOf(primary.modified, rawAlternative?.modified ?: primary.modified)

    fun variant(preferRaw: Boolean): MediaDocument =
        if (preferRaw) rawAlternative ?: primary else primary

    fun contains(uri: Uri): Boolean = primary.uri == uri || rawAlternative?.uri == uri
}

internal fun groupGalleryPhotos(documents: List<MediaDocument>): List<GalleryPhoto> =
    documents.groupBy { it.name.substringBeforeLast('.').lowercase(Locale.ROOT) }
        .values
        .flatMap { files ->
            // Pair only when there is exactly one JPEG and one RAW with this name.
            val jpeg = files.singleOrNull(MediaDocument::isJpeg)
            val raw = files.singleOrNull(MediaDocument::isRaw)
            if (jpeg == null || raw == null) {
                files.map { GalleryPhoto(it) }
            } else {
                files.filterNot { it == raw }.map { file ->
                    GalleryPhoto(file, if (file == jpeg) raw else null)
                }
            }
        }
        .sortedWith(compareByDescending<GalleryPhoto> { it.modified }
            .thenBy { it.primary.name }
            .thenBy { it.primary.uri.toString() })
