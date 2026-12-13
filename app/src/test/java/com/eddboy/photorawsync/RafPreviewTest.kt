package com.eddboy.photorawsync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class RafPreviewTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun readsOnlyTheEmbeddedJpegRangeInALargeRawFile() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3)
        val offset = 8 * 1024 * 1024
        RandomAccessFile(temporaryFolder.newFile(), "rw").use { file ->
            file.setLength(128L * 1024 * 1024)
            file.write(rafHeader(offset, jpeg.size))
            file.seek(offset.toLong())
            file.write(jpeg)

            val result = requireNotNull(RafPreview.read(file.channel))
            val bytes = ByteArray(result.remaining()).also { result.get(it) }

            assertArrayEquals(jpeg, bytes)
        }
    }

    @Test
    fun rejectsInvalidPreviewRanges() {
        RandomAccessFile(temporaryFolder.newFile(), "rw").use { file ->
            file.setLength(64L * 1024 * 1024)
            val ranges = listOf(
                80 to 16,
                148 to (33 * 1024 * 1024),
                (64 * 1024 * 1024 - 3) to 4,
                -1 to 4
            )
            for ((offset, length) in ranges) {
                file.seek(0)
                file.write(rafHeader(offset, length))

                assertNull(RafPreview.read(file.channel))
            }
        }
    }

    private fun rafHeader(offset: Int, length: Int): ByteArray =
        ByteBuffer.allocate(92)
            .put("FUJIFILMCCD-RAW".toByteArray(Charsets.US_ASCII))
            .putInt(84, offset)
            .putInt(88, length)
            .array()
}
