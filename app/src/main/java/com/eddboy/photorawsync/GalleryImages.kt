package com.eddboy.photorawsync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

internal class GalleryImages(context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)
    private val thumbnails = object : LruCache<MediaDocument, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: MediaDocument, value: Bitmap): Int = value.allocationByteCount
    }

    suspend fun list(folder: Uri): List<MediaDocument> = withContext(Dispatchers.IO) {
        documents.children(folder)
            .filter(MediaDocument::isGalleryImage)
            .sortedWith(compareByDescending<MediaDocument> { it.modified }.thenBy { it.name }.thenBy { it.uri.toString() })
    }

    suspend fun thumbnail(photo: MediaDocument): Bitmap? = withContext(Dispatchers.IO) {
        thumbnails.get(photo) ?: decodeSlots.withPermit {
            decode(photo, THUMBNAIL_EDGE, thumbnailFirst = true)?.also { thumbnails.put(photo, it) }
        }
    }

    suspend fun preview(photo: MediaDocument): Bitmap? = withContext(Dispatchers.IO) {
        decodeSlots.withPermit { decode(photo, PREVIEW_EDGE, thumbnailFirst = photo.isRaw) }
    }

    private fun decode(photo: MediaDocument, edge: Int, thumbnailFirst: Boolean): Bitmap? {
        return if (thumbnailFirst) {
            providerPreview(photo.uri, edge) ?: decodeImage(photo.uri, edge)
        } else {
            decodeImage(photo.uri, edge) ?: providerPreview(photo.uri, edge)
        }
    }

    private fun providerPreview(uri: Uri, edge: Int): Bitmap? = previewOrNull {
        resolver.loadThumbnail(uri, Size(edge, edge), null)
    }

    private fun decodeImage(uri: Uri, edge: Int): Bitmap? = previewOrNull {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            val size = info.size
            val scale = edge.toFloat() / maxOf(size.width, size.height)
            if (scale < 1f) {
                decoder.setTargetSize(
                    (size.width * scale).roundToInt().coerceAtLeast(1),
                    (size.height * scale).roundToInt().coerceAtLeast(1)
                )
            }
        }
    }

    private inline fun previewOrNull(block: () -> Bitmap): Bitmap? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        private const val THUMBNAIL_EDGE = 448
        private const val PREVIEW_EDGE = 2560
        private val decodeSlots = Semaphore(2)
    }
}
