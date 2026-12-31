package com.eddboy.photorawsync

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class JpegExportTooLarge : IOException("JPEG exceeds the export memory budget")
internal class JpegSourceChanged : IOException("The source JPEG changed")
internal class JpegReplaceUnsupported : IOException("The phone folder does not support replacing the JPEG")

internal data class JpegEditTarget(val uri: Uri, val name: String, val location: GalleryFolder)
internal data class JpegEditPreview(val bitmap: Bitmap, val digest: String)

internal fun jpegRotation(quarterTurns: Int): Matrix = Matrix().apply { setRotate(quarterTurns * 90f) }

internal fun ImageDecoder.configureJpegEditorDecode(info: ImageDecoder.ImageInfo) {
    if (info.mimeType != "image/jpeg") throw IOException("Expected a JPEG")
    setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
}

internal class JpegEditExport(private val context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)
    private val memoryBudget = minOf(
        (context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128) * MIB * 4 / 5,
        256 * MIB
    )

    suspend fun preview(folder: Uri, uri: Uri): JpegEditPreview? = withContext(Dispatchers.IO) {
        try {
            withSnapshot(jpegDocument(folder, uri)) { file, digest ->
                GalleryImages(context).jpegEditorPreview(file)?.let { JpegEditPreview(it, digest) }
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    suspend fun saveCopy(folder: Uri, uri: Uri, quarterTurns: Int, expectedDigest: String? = null): String =
        withContext(Dispatchers.IO) {
            destinationOperations.withLock {
                GalleryFileReplacement(context).recoverLocked(folder)
                val source = jpegDocument(folder, uri)
                withRendered(source, quarterTurns, expectedDigest) { rendered, _ ->
                    val parent = DocumentsContract.getTreeDocumentId(folder)
                    val desired = "${source.name.substringBeforeLast('.')}-edited.jpg"
                    val name = availableStandaloneJpegName(desired, documents.children(folder, parent))
                    publishStandaloneJpeg(resolver, folder, parent, name, rendered)
                }
            }
        }

    suspend fun replace(
        folder: Uri,
        target: JpegEditTarget,
        quarterTurns: Int,
        expectedDigest: String
    ): MediaDocument = withContext(Dispatchers.IO) {
        destinationOperations.withLock {
            val replacement = GalleryFileReplacement(context)
            replacement.recoverLocked(folder)
            val root = DocumentsContract.getTreeDocumentId(folder)
            val parent = if (target.location == GalleryFolder.ACTIVE) {
                root
            } else {
                val archive = documents.children(folder, root).cullingDirectory(target.location)
                    ?: throw JpegSourceChanged()
                DocumentsContract.getDocumentId(archive.uri)
            }
            val source = documents.children(folder, parent).singleOrNull { it.name == target.name }
                ?.takeIf { it.uri == target.uri && it.canEditJpeg } ?: throw JpegSourceChanged()
            val requiredFlags = Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_DELETE
            if (source.flags and requiredFlags != requiredFlags) throw JpegReplaceUnsupported()

            withRendered(source, quarterTurns, expectedDigest) { rendered, digest ->
                val file = GalleryFileReplacement.Replacement("jpeg", source.name, source, digest, "image/jpeg") { output ->
                    rendered.inputStream().use { it.copyTo(output) }
                }
                replacement.replaceLocked(folder, parent, listOf(file)).single().copy(galleryFolder = target.location)
            }
        }
    }

    private fun jpegDocument(folder: Uri, uri: Uri): MediaDocument =
        documents.document(folder, uri).takeIf { it.canEditJpeg } ?: throw JpegSourceChanged()

    private suspend fun <T> withRendered(
        source: MediaDocument,
        quarterTurns: Int,
        expectedDigest: String?,
        use: suspend (File, String) -> T
    ): T = withSnapshot(source) { original, digest ->
        if (expectedDigest != null && expectedDigest != digest) throw JpegSourceChanged()
        val rendered = File.createTempFile("jpeg-edit-", ".jpg", context.cacheDir)
        try {
            render(original, quarterTurns, rendered)
            use(rendered, digest)
        } finally {
            rendered.delete()
        }
    }

    private suspend fun <T> withSnapshot(source: MediaDocument, use: suspend (File, String) -> T): T {
        val original = File.createTempFile("jpeg-source-", ".jpg", context.cacheDir)
        try {
            val digest = original.outputStream().buffered().use { fingerprintMedia(resolver, source, it) }
            return use(original, digest)
        } finally {
            original.delete()
        }
    }

    private suspend fun render(original: File, quarterTurns: Int, target: File) {
        try {
            val source = ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, info, _ ->
                decoder.configureJpegEditorDecode(info)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                // Allow for a full-size source and a second buffer during orientation or rotation.
                val pixels = info.size.width.toLong() * info.size.height
                if (pixels > memoryBudget / 8) throw JpegExportTooLarge()
            }
            val result = try {
                currentCoroutineContext().ensureActive()
                Bitmap.createBitmap(source, 0, 0, source.width, source.height, jpegRotation(quarterTurns), false)
            } catch (error: Throwable) {
                source.recycle()
                throw error
            }
            if (result !== source) source.recycle()
            val width = result.width
            val height = result.height
            try {
                val encoded = target.outputStream().buffered().use { result.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                if (!encoded) throw IOException("Could not encode the JPEG")
            } finally {
                result.recycle()
            }

            currentCoroutineContext().ensureActive()
            writeCaptureMetadata(original, target, width, height)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(target.absolutePath, bounds)
            if (bounds.outMimeType != "image/jpeg" || bounds.outWidth != width || bounds.outHeight != height) {
                throw IOException("The rendered JPEG could not be verified")
            }
        } catch (_: OutOfMemoryError) {
            throw JpegExportTooLarge()
        }
    }

    private fun writeCaptureMetadata(original: File, target: File, width: Int, height: Int) {
        val source = try {
            ExifInterface(original)
        } catch (_: IOException) {
            // A decodable JPEG can have missing or unreadable EXIF.
            null
        }
        val output = ExifInterface(target)
        if (source != null) {
            for (tag in captureTags) {
                source.getAttribute(tag)?.let { output.setAttribute(tag, it) }
            }
        }
        output.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        output.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
        output.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
        output.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
        output.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
        output.setAttribute(ExifInterface.TAG_COLOR_SPACE, "1") // sRGB
        output.saveAttributes()
    }

    private companion object {
        const val MIB = 1024L * 1024
        val captureTags = listOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
            ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_SHUTTER_SPEED_VALUE,
            ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX,
            ExifInterface.TAG_ISO_SPEED, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF
        )
    }
}
