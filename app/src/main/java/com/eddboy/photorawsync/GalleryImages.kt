package com.eddboy.photorawsync

import android.app.ActivityManager
import android.content.Context
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val thumbnails = GalleryThumbnailCache.get(context)

    suspend fun list(folder: Uri): List<GalleryItem> = withContext(Dispatchers.IO) {
        FujiPairSave(context).listConsistently(folder) {
            val root = documents.children(folder)
            val active = activeItems(root)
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

    private fun activeItems(root: List<MediaDocument>): List<GalleryItem> =
        groupGalleryItems(root.filter(MediaDocument::isGalleryMedia))

    suspend fun thumbnail(media: MediaDocument, size: GalleryThumbnailSize): Bitmap? = withContext(Dispatchers.IO) {
        val key = GalleryThumbnailKey(media, size)
        thumbnails.get(key) ?: thumbnailSlots.withPermit { loadThumbnail(media, key) }
    }

    suspend fun prebuildFirstRows(folder: Uri) = withContext(Dispatchers.IO) {
        val items = FujiPairSave(context).listConsistently(folder) { activeItems(documents.children(folder)) }
        val rated = try {
            GalleryRatings.get(context).applyTo(folder, items)
        } catch (_: SQLiteException) {
            items
        }
        for (item in GallerySelection().applyTo(rated).take(PREBUILD_ITEM_COUNT)) {
            currentCoroutineContext().ensureActive()
            val media = item.primary
            val wide = GalleryThumbnailKey(media, GalleryThumbnailSize.WIDE)
            val compact = GalleryThumbnailKey(media, GalleryThumbnailSize.COMPACT)
            if (wide.diskName() == null || (thumbnails.hasStored(wide) && thumbnails.hasStored(compact))) continue

            thumbnailSlots.withPermit {
                val revision = thumbnails.revision()
                val larger = loadThumbnail(media, wide) ?: return@withPermit
                if (!thumbnails.hasStored(wide)) thumbnails.put(wide, larger, revision)
                if (!thumbnails.hasStored(compact)) {
                    currentCoroutineContext().ensureActive()
                    val edge = minOf(compact.variant.edge, larger.width)
                    val smaller = if (edge == larger.width) larger else Bitmap.createScaledBitmap(larger, edge, edge, true)
                    thumbnails.put(compact, smaller, revision)
                }
            }
        }
    }

    private suspend fun loadThumbnail(media: MediaDocument, key: GalleryThumbnailKey): Bitmap? {
        thumbnails.get(key)?.let { return it }
        val revision = thumbnails.revision()
        val edge = key.variant.edge
        val decoded = if (media.isVideo) videoThumbnail(media.uri, edge) else decode(media, edge, croppedThumbnail = true)
        val bitmap = decoded?.let { squareThumbnail(it, edge) } ?: return null
        currentCoroutineContext().ensureActive()
        return bitmap.takeIf { thumbnails.put(key, it, revision) }
    }

    private fun squareThumbnail(bitmap: Bitmap, edge: Int): Bitmap? {
        val side = minOf(bitmap.width, bitmap.height)
        val size = minOf(side, edge)
        val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else {
            bitmap
        }
        val crop = Bitmap.createBitmap(source, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        return if (size == side) crop else Bitmap.createScaledBitmap(crop, size, size, true)
    }

    private fun videoThumbnail(uri: Uri, edge: Int): Bitmap? =
        providerPreview(uri, edge) ?: try {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, uri)
                retriever.getScaledFrameAtTime(
                    -1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge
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

    suspend fun jpegEditorPreview(uri: Uri): Bitmap? = decodeWithMemoryGuard {
        previewOrNull {
            decodeImage(ImageDecoder.createSource(resolver, uri), PREVIEW_EDGE, jpegOnly = true)
        }
    }

    suspend fun fullResolution(photo: MediaDocument): Bitmap? = decodeWithMemoryGuard {
        val embedded = if (photo.name.endsWith(".raf", ignoreCase = true)) {
            decodeRafPreview(photo.uri, edge = null)
        } else {
            null
        }
        embedded ?: decodeImage(photo.uri, edge = null)
    }

    suspend fun fullResolution(jpeg: File): Bitmap? = decodeWithMemoryGuard {
        previewOrNull { decodeImage(ImageDecoder.createSource(jpeg), edge = null) }
    }

    private suspend fun decodeWithMemoryGuard(decode: () -> Bitmap?): Bitmap? = withContext(Dispatchers.IO) {
        previewSlot.withPermit {
            try {
                decode()
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    private fun decodeRafPreview(uri: Uri, edge: Int?, croppedThumbnail: Boolean = false): Bitmap? = previewOrNull {
        resolver.openFileDescriptor(uri, "r")?.let { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                RafPreview.read(input.channel)
            }?.let { jpeg ->
                decodeImage(ImageDecoder.createSource(jpeg), edge, croppedThumbnail)
            }
        }
    }

    private fun decode(photo: MediaDocument, edge: Int, croppedThumbnail: Boolean = false): Bitmap? {
        if (photo.name.endsWith(".raf", ignoreCase = true)) {
            decodeRafPreview(photo.uri, edge, croppedThumbnail)?.let { return it }
        }
        return if (photo.isRaw) {
            providerPreview(photo.uri, edge) ?: decodeImage(photo.uri, edge, croppedThumbnail)
        } else {
            // The provider can return a smaller EXIF thumbnail with padding already in its pixels.
            decodeImage(photo.uri, edge, croppedThumbnail) ?: providerPreview(photo.uri, edge)
        }
    }

    private fun providerPreview(uri: Uri, edge: Int): Bitmap? = previewOrNull {
        resolver.loadThumbnail(uri, Size(edge, edge), null)
    }

    private fun decodeImage(uri: Uri, edge: Int?, croppedThumbnail: Boolean = false): Bitmap? = previewOrNull {
        decodeImage(ImageDecoder.createSource(resolver, uri), edge, croppedThumbnail)
    }

    private fun decodeImage(
        source: ImageDecoder.Source,
        edge: Int?,
        croppedThumbnail: Boolean = false,
        jpegOnly: Boolean = false
    ): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            if (jpegOnly && info.mimeType != "image/jpeg") throw IOException("Expected a JPEG")
            val size = info.size
            if (edge == null) {
                val bytesPerPixel = if (info.colorSpace?.isWideGamut == true) 8 else 4
                val pixels = size.width.toLong() * size.height
                if (pixels > fullResolutionByteLimit / bytesPerPixel) {
                    throw IOException("Full-resolution image exceeds the viewer's memory budget")
                }
            } else {
                val longest = maxOf(size.width, size.height)
                val scale = if (croppedThumbnail) {
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val shortest = minOf(size.width, size.height)
                    minOf(edge.toFloat() / shortest, MAX_THUMBNAIL_DECODE_EDGE.toFloat() / longest)
                } else {
                    edge.toFloat() / longest
                }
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
        private const val MAX_THUMBNAIL_DECODE_EDGE = 768
        private const val PREBUILD_ITEM_COUNT = 12
        private const val PREVIEW_EDGE = 2560
        private val thumbnailSlots = Semaphore(2)
        private val previewSlot = Semaphore(1)
    }
}
