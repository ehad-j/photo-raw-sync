package com.eddboy.photorawsync

import android.net.Uri
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.awt.image.BufferedImage
import java.time.LocalDateTime
import java.time.ZoneOffset
import javax.imageio.ImageIO

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class MediaInfoReaderTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun readsCameraLensExposureAndCaptureTimeFromExif() = runBlocking {
        val photo = files.newFile("photo.jpg")
        ImageIO.write(BufferedImage(64, 32, BufferedImage.TYPE_INT_RGB), "jpeg", photo)
        ExifInterface(photo.absolutePath).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Test Camera")
            setAttribute(ExifInterface.TAG_MODEL, "Model A")
            setAttribute(ExifInterface.TAG_LENS_MODEL, "35mm Prime")
            setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "35/1")
            setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.004")
            setAttribute(ExifInterface.TAG_F_NUMBER, "2.8")
            setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "400")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:08:09 12:34:56")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+02:00")
            saveAttributes()
        }

        val info = MediaInfoReader(RuntimeEnvironment.getApplication())
            .read(MediaDocument(Uri.fromFile(photo), photo.name, "image/jpeg", photo.length()))

        assertEquals("Test Camera Model A", info.body)
        assertEquals("35mm Prime", info.lens)
        assertEquals(35.0, requireNotNull(info.focalLengthMm), 0.0001)
        assertEquals(0.004, requireNotNull(info.shutterSeconds), 0.00001)
        assertEquals(2.8, requireNotNull(info.aperture), 0.0001)
        assertEquals(400, info.iso)
        assertEquals(
            MediaCaptureTime(LocalDateTime.of(2026, 8, 9, 12, 34, 56), ZoneOffset.ofHours(2)),
            info.captured
        )
    }

    @Test
    fun captureTimePreservesCameraWallTimeAndAcceptsContainerDates() {
        val time = LocalDateTime.of(2026, 8, 9, 12, 34, 56)
        assertEquals(MediaCaptureTime(time, null), parseExifCaptureTime("2026:08:09 12:34:56", null))
        assertEquals(MediaCaptureTime(time, ZoneOffset.UTC), parseVideoCaptureTime("20260809T123456.000Z"))
        assertEquals(
            MediaCaptureTime(time, ZoneOffset.ofHours(-5)), parseVideoCaptureTime("2026-08-09T12:34:56-05:00")
        )
        assertNull(parseExifCaptureTime("0000:00:00 00:00:00", null))
        assertNull(parseVideoCaptureTime("unknown"))
    }

    @Test
    fun dimensionValuesFollowDisplayOrientationAndRejectMissingBounds() {
        assertEquals(Size(6240, 4160), orientedSize(6240, 4160))
        assertEquals(Size(4160, 6240), orientedSize(6240, 4160, 90))
        assertEquals(Size(4160, 6240), orientedSize(6240, 4160, 270))
        assertNull(orientedSize(0, 4160))
    }
}
