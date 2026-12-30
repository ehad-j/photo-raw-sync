package com.eddboy.photorawsync

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

internal class GalleryImages(private val context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)
    private val fullResolutionByteLimit =
        (context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128) * 1024L * 1024 * 2 / 3
    private val thumbnails = object : LruCache<MediaDocument, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: MediaDocument, value: Bitmap): Int = value.allocationByteCount
    }

    suspend fun list(folder: Uri): List<GalleryItem> = withContext(Dispatchers.IO) {
        FujiPairSave(context).listConsistently(folder) {
            val root = documents.children(folder)
            val active = groupGalleryItems(root.filter(MediaDocument::isGalleryMedia))
            val filed = GalleryFolder.entries.filter { it != GalleryFolder.ACTIVE }.flatMap { location ->
                val directory = root.cullingDirectory(location) ?: return@flatMap emptyList()
                val id = DocumentsContract.getDocumentId(directory.uri)
                val files = documents.children(folder, id).filter(MediaDocument::isGalleryMedia)
                groupGalleryItems(files.map { it.copy(galleryFolder = location) })
                    .map { it.withCulling(it.cullingState.inFolder(location)) }
            }
            (active + filed).sortedWith(galleryOrder)
        }
    }

    suspend fun thumbnail(media: MediaDocument): Bitmap? = withContext(Dispatchers.IO) {
        thumbnails.get(media) ?: thumbnailSlots.withPermit {
            val bitmap = if (media.isVideo) videoThumbnail(media.uri) else decode(media, THUMBNAIL_EDGE)
            bitmap?.also { thumbnails.put(media, it) }
        }
    }

    private fun videoThumbnail(uri: Uri): Bitmap? =
        providerPreview(uri, THUMBNAIL_EDGE) ?: try {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, uri)
                retriever.getScaledFrameAtTime(
                    -1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMBNAIL_EDGE, THUMBNAIL_EDGE
                )
            }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            // MediaMetadataRetriever can reject inaccessible files or unsupported codecs.
            null
        }

    suspend fun preview(photo: MediaDocument): Bitmap? = withContext(Dispatchers.IO) {
        previewSlot.withPermit { decode(photo, PREVIEW_EDGE) }
    }

    suspend fun fullResolution(photo: MediaDocument): Bitmap? = decodeFullResolution {
        val embedded = if (photo.name.endsWith(".raf", ignoreCase = true)) {
            decodeRafPreview(photo.uri, edge = null)
        } else {
            null
        }
        embedded ?: decodeImage(photo.uri, edge = null)
    }

    suspend fun fullResolution(jpeg: File): Bitmap? = decodeFullResolution {
        previewOrNull { decodeImage(ImageDecoder.createSource(jpeg), edge = null) }
    }

    private suspend fun decodeFullResolution(decode: () -> Bitmap?): Bitmap? = withContext(Dispatchers.IO) {
        previewSlot.withPermit {
            try {
                decode()
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    private fun decodeRafPreview(uri: Uri, edge: Int?): Bitmap? = previewOrNull {
        resolver.openFileDescriptor(uri, "r")?.let { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                RafPreview.read(input.channel)
            }?.let { jpeg ->
                decodeImage(ImageDecoder.createSource(jpeg), edge)
            }
        }
    }

    private fun decode(photo: MediaDocument, edge: Int): Bitmap? {
        if (photo.name.endsWith(".raf", ignoreCase = true)) {
            decodeRafPreview(photo.uri, edge)?.let { return it }
        }
        return if (photo.isRaw) {
            providerPreview(photo.uri, edge) ?: decodeImage(photo.uri, edge)
        } else {
            // The provider can return a smaller EXIF thumbnail with padding already in its pixels.
            decodeImage(photo.uri, edge) ?: providerPreview(photo.uri, edge)
        }
    }

    private fun providerPreview(uri: Uri, edge: Int): Bitmap? = previewOrNull {
        resolver.loadThumbnail(uri, Size(edge, edge), null)
    }

    private fun decodeImage(uri: Uri, edge: Int?): Bitmap? = previewOrNull {
        decodeImage(ImageDecoder.createSource(resolver, uri), edge)
    }

    private fun decodeImage(source: ImageDecoder.Source, edge: Int?): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = info.size
            if (edge == null) {
                val bytesPerPixel = if (info.colorSpace?.isWideGamut == true) 8 else 4
                val pixels = size.width.toLong() * size.height
                if (pixels > fullResolutionByteLimit / bytesPerPixel) {
                    throw IOException("Full-resolution image exceeds the viewer's memory budget")
                }
            } else {
                val scale = edge.toFloat() / maxOf(size.width, size.height)
                if (scale < 1f) {
                    decoder.setTargetSize(
                        (size.width * scale).roundToInt().coerceAtLeast(1),
                        (size.height * scale).roundToInt().coerceAtLeast(1)
                    )
                }
            }
        }

    private inline fun previewOrNull(block: () -> Bitmap?): Bitmap? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        private const val THUMBNAIL_EDGE = 640
        private const val PREVIEW_EDGE = 2560
        private val thumbnailSlots = Semaphore(2)
        private val previewSlot = Semaphore(1)
    }
}
