package com.eddboy.photorawsync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FujiRawConversionTest {
    @Test
    fun streamsTheRafAndDownloadsOnlyTheNewCameraJpeg() = runBlocking {
        val profile = cameraProfile()
        val edited = editFujiConversionProfile(profile, FujiFilmSimulation.ACROS)
        val raf = ByteArray(16 * 1024 + 500) { (it % 251).toByte() }
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        val transport = FakeUsb(
            response(0),
            data(1, 0x1015, byteArrayOf(6, 0)), response(1),
            response(2), response(3),
            data(4, 0x1015, profile), response(4),
            response(5),
            data(6, 0x1015, edited), response(6),
            data(7, 0x1007, ints(1, 7)), response(7),
            response(8),
            data(9, 0x1007, ints(2, 7, 12)), response(9),
            data(10, 0x1008, le(52).apply { putShort(4, 0x3801.toShort()); putInt(8, jpeg.size) }.array()),
            response(10),
            data(11, 0x1009, jpeg), response(11),
            response(12), response(13)
        )
        val ptp = FujiPtp(transport) {}
        val conversion = FujiRawConversion(ptp)
        ptp.openSession()
        conversion.verifyMode()
        conversion.upload(ByteArrayInputStream(raf), raf.size)
        val result = conversion.develop(FujiFilmSimulation.ACROS)
        val downloaded = ByteArrayOutputStream()
        conversion.download(result, downloaded)
        conversion.removeRenderedJpeg(result)
        ptp.closeSession()

        assertEquals(FujiRenderedJpeg(12, jpeg.size), result)
        assertArrayEquals(jpeg, downloaded.toByteArray())
        val writes = transport.writes
        // SendObject2 is followed by its two data chunks and a terminating USB packet.
        val uploadCommand = packet(1, 0x900d, 3, ByteArray(0))
        val command = writes.indexOfFirst { it.contentEquals(uploadCommand) }
        assertEquals(true, command >= 0)
        assertArrayEquals(
            data(3, 0x900d, raf),
            writes[command + 1] + writes[command + 2]
        )
        assertEquals(0, writes[command + 3].size)
        assertArrayEquals(packet(1, 0x100b, 12, ints(12, 0)), writes[writes.lastIndex - 1])
    }

    @Test
    fun editsOnlyTheJpegFormatAndSimulationCells() {
        val original = cameraProfile()
        val expected = original.copyOf()
        val expectedBuffer = ByteBuffer.wrap(expected).order(ByteOrder.LITTLE_ENDIAN)
        expectedBuffer.putInt(517, 7)
        expectedBuffer.putInt(541, 11)

        assertArrayEquals(expected, editFujiConversionProfile(original, FujiFilmSimulation.CLASSIC_CHROME))
        assertArrayEquals(cameraProfile(), original)
        assertThrows(FujiExportException::class.java) {
            editFujiConversionProfile(original.copyOf(540), FujiFilmSimulation.ACROS)
        }
    }

    @Test
    fun refusesAResponseBelongingToAnotherTransaction() {
        val transport = FakeUsb(response(7))
        assertThrows(IOException::class.java) { FujiPtp(transport) {}.openSession() }
    }

    private fun cameraProfile(): ByteArray =
        ByteArray(621) { (it % 251).toByte() }.apply { this[0] = 28; this[1] = 0 }

    private fun data(id: Int, code: Int, payload: ByteArray): ByteArray = packet(2, code, id, payload)

    private fun response(id: Int): ByteArray = packet(3, 0x2001, id, ByteArray(0))

    private fun packet(type: Int, code: Int, id: Int, bytes: ByteArray): ByteArray =
        le(12 + bytes.size).putInt(12 + bytes.size).putShort(type.toShort()).putShort(code.toShort()).putInt(id)
            .put(bytes).array()

    private fun ints(vararg values: Int): ByteArray = le(values.size * 4).apply {
        for (value in values) putInt(value)
    }.array()

    private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private class FakeUsb(vararg replies: ByteArray) : PtpBulkTransport {
        override val outputPacketSize = 512
        val writes = mutableListOf<ByteArray>()
        private val responseStream = replies.fold(ByteArray(0)) { result, reply -> result + reply }.inputStream()

        override fun read(buffer: ByteArray): Int = responseStream.read(buffer, 0, 19)

        override fun write(buffer: ByteArray, count: Int) {
            writes += buffer.copyOf(count)
        }
    }
}
