package com.eddboy.photorawsync

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale
import kotlin.math.pow

internal data class MediaInfo(
    val body: String? = null,
    val lens: String? = null,
    val focalLengthMm: Double? = null,
    val shutterSeconds: Double? = null,
    val aperture: Double? = null,
    val iso: Int? = null,
    val originalSize: Size? = null,
    val captured: MediaCaptureTime? = null
)

internal data class MediaCaptureTime(val localTime: LocalDateTime, val offset: ZoneOffset?)

internal class MediaInfoReader(private val context: Context) {
    private val resolver = context.contentResolver

    suspend fun read(media: MediaDocument): MediaInfo = withContext(Dispatchers.IO) {
        if (media.isVideo) readVideo(media) else readPhoto(media)
    }

    private fun readPhoto(media: MediaDocument): MediaInfo {
        val exif = readOrNull {
            try {
                resolver.openInputStream(media.uri)?.use { ExifInterface(it) }
            } catch (_: OutOfMemoryError) {
                // Some RAW metadata readers buffer an embedded preview.
                null
            }
        }
        val rotation = exif?.rotationDegrees ?: 0
        val exifSize = exif?.let {
            orientedSize(
                it.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0),
                it.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0),
                rotation
            )
        }
        // For RAW files the container can report dimensions larger than the rendered JPEG.
        val originalSize = if (media.isRaw) exifSize else readOrNull {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(media.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            orientedSize(bounds.outWidth, bounds.outHeight, rotation)
        } ?: exifSize

        if (exif == null) return MediaInfo(originalSize = originalSize)
        val shutter = exif.positive(ExifInterface.TAG_EXPOSURE_TIME)
            ?: exif.number(ExifInterface.TAG_SHUTTER_SPEED_VALUE)?.let { 2.0.pow(-it) }?.positive()
        val aperture = exif.positive(ExifInterface.TAG_F_NUMBER)
            ?: exif.number(ExifInterface.TAG_APERTURE_VALUE)?.let { 2.0.pow(it / 2) }?.positive()
        val iso = sequenceOf(
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX,
            ExifInterface.TAG_ISO_SPEED
        ).map { exif.getAttributeInt(it, 0) }.firstOrNull { it > 0 }

        return MediaInfo(
            body = makeAndModel(exif.text(ExifInterface.TAG_MAKE), exif.text(ExifInterface.TAG_MODEL)),
            lens = makeAndModel(exif.text(ExifInterface.TAG_LENS_MAKE), exif.text(ExifInterface.TAG_LENS_MODEL)),
            focalLengthMm = exif.positive(ExifInterface.TAG_FOCAL_LENGTH),
            shutterSeconds = shutter,
            aperture = aperture,
            iso = iso,
            originalSize = originalSize,
            captured = parseExifCaptureTime(
                exif.text(ExifInterface.TAG_DATETIME_ORIGINAL),
                exif.text(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
            ) ?: parseExifCaptureTime(
                exif.text(ExifInterface.TAG_DATETIME_DIGITIZED),
                exif.text(ExifInterface.TAG_OFFSET_TIME_DIGITIZED)
            )
        )
    }

    private fun readVideo(media: MediaDocument): MediaInfo = readOrNull {
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(context, media.uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            MediaInfo(
                originalSize = orientedSize(width, height, rotation),
                captured = parseVideoCaptureTime(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
            )
        }
    } ?: MediaInfo()

    private fun ExifInterface.text(tag: String): String? =
        getAttribute(tag)?.trim { it <= ' ' }?.takeIf { it.isNotEmpty() }

    private fun ExifInterface.number(tag: String): Double? = getAttributeDouble(tag, Double.NaN).takeIf(Double::isFinite)

    private fun ExifInterface.positive(tag: String): Double? = number(tag)?.positive()

    private fun Double.positive(): Double? = takeIf { it.isFinite() && it > 0 }

    private fun makeAndModel(make: String?, model: String?): String? = when {
        model == null -> make
        make == null || model.startsWith(make, ignoreCase = true) -> model
        else -> "$make $model"
    }

    private inline fun <T> readOrNull(read: () -> T): T? = try {
        read()
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // A storage provider or metadata parser can reject unavailable and unsupported files.
        null
    }
}

internal fun orientedSize(width: Int, height: Int, rotation: Int = 0): Size? {
    if (width <= 0 || height <= 0) return null
    return if (rotation == 90 || rotation == 270) Size(height, width) else Size(width, height)
}

private val exifDateFormat = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

private val videoDateFormat = DateTimeFormatterBuilder()
    .appendPattern("uuuuMMdd'T'HHmmss")
    .optionalStart()
    .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
    .optionalEnd()
    .appendOffset("+HHMM", "Z")
    .toFormatter(Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

internal fun parseExifCaptureTime(date: String?, offset: String?): MediaCaptureTime? {
    if (date == null) return null
    val localTime = try {
        LocalDateTime.parse(date, exifDateFormat)
    } catch (_: DateTimeParseException) {
        return null
    }
    if (localTime.year <= 0) return null
    val zoneOffset = offset?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
    return MediaCaptureTime(localTime, zoneOffset)
}

internal fun parseVideoCaptureTime(date: String?): MediaCaptureTime? {
    if (date.isNullOrBlank()) return null
    val value = date.trim()
    for (formatter in listOf(DateTimeFormatter.ISO_OFFSET_DATE_TIME, videoDateFormat)) {
        try {
            val parsed = OffsetDateTime.parse(value, formatter)
            if (parsed.year <= 0) return null
            return MediaCaptureTime(parsed.toLocalDateTime(), parsed.offset)
        } catch (_: DateTimeParseException) {
            // Video containers can store an ISO date or a compact timestamp with a UTC offset.
        }
    }
    return null
}
