package com.eddboy.photorawsync

import androidx.annotation.StringRes
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal enum class FujiFilmSimulation(@get:StringRes val label: Int, val suffix: String, val value: Int) {
    CLASSIC_CHROME(R.string.fuji_classic_chrome, "classic-chrome", 0x0b),
    ACROS(R.string.fuji_acros, "acros", 0x0c);

    fun settings() = FujiDevelopmentSettings(suffix, mapOf(FILM_SIMULATION_CELL to value))
}

internal data class FujiDevelopmentSettings(val suffix: String, val profileCells: Map<Int, Int>)

internal class FujiExportException(@get:StringRes val messageResource: Int, cause: Throwable? = null) : IOException(cause)

internal class FujiRawConversion(private val ptp: FujiPtp) {
    fun verifyMode() {
        val mode = try {
            property(USB_MODE)
        } catch (error: PtpResponseException) {
            if (error.code !in setOf(0x2005, 0x200a)) throw error
            throw FujiExportException(R.string.fuji_camera_mode, error)
        }
        val value = when (mode.size) {
            2 -> mode.littleEndian().short.toInt()
            4 -> mode.littleEndian().int
            else -> null
        }
        if (value != RAW_CONVERSION_MODE) throw FujiExportException(R.string.fuji_camera_mode)
    }

    fun upload(source: InputStream, size: Int) {
        val name = "FUP_FILE.dat\u0000"
        val info = ByteBuffer.allocate(52 + 1 + name.length * 2 + 3).order(ByteOrder.LITTLE_ENDIAN)
        info.putShort(4, RAF_FORMAT.toShort())
        info.putInt(8, size)
        info.position(52)
        info.put(name.length.toByte()).put(name.toByteArray(Charsets.UTF_16LE))
        ptp.send(SEND_RAF_INFO, info.array(), 0, 0, 0)
        ptp.send(SEND_RAF, source, size)
        if (source.read() != -1) throw IOException("The RAF changed during the USB transfer")
    }

    suspend fun develop(settings: FujiDevelopmentSettings): FujiRenderedJpeg {
        val profile = try {
            property(CONVERSION_PROFILE)
        } catch (error: PtpResponseException) {
            if (error.code != 0x2002) throw error
            throw FujiExportException(R.string.fuji_raf_refused, error)
        }
        val edited = editFujiConversionProfile(profile, settings)
        try {
            setProperty(CONVERSION_PROFILE, edited)
        } catch (error: PtpResponseException) {
            // Some firmware accepts only X RAW Studio's padded host-write form.
            if (error.code !in 0x201b..0x201d || edited.size !in setOf(621, 625)) throw error
            val hostProfile = edited.copyOf(629).littleEndian()
            hostProfile.putShort(0, 29.toShort())
            hostProfile.put(2, 9.toByte())
            setProperty(CONVERSION_PROFILE, hostProfile.array())
        }
        val applied = property(CONVERSION_PROFILE).littleEndian()
        if (applied.capacity() < FILE_TYPE_OFFSET + Int.SIZE_BYTES ||
            applied.getInt(FILE_TYPE_OFFSET) != JPEG_FILE_TYPE ||
            settings.profileCells.any { (cell, expected) ->
                val offset = profileOffset(cell)
                offset + Int.SIZE_BYTES > applied.capacity() || applied.getInt(offset) != expected
            }
        ) {
            throw FujiExportException(R.string.fuji_profile_refused)
        }

        val previous = objectHandles()
        // UINT16 trigger value 1 requests a full-size render.
        setProperty(START_CONVERSION, byteArrayOf(1, 0))
        return withTimeoutOrNull(30_000) {
            var result: FujiRenderedJpeg?
            do {
                delay(250)
                result = findNewJpeg(previous)
            } while (result == null)
            result
        } ?: throw FujiExportException(R.string.fuji_conversion_timeout)
    }

    fun download(jpeg: FujiRenderedJpeg, output: OutputStream) =
        ptp.download(GET_OBJECT, output, jpeg.size, jpeg.handle)

    fun removeRenderedJpeg(jpeg: FujiRenderedJpeg) = ptp.command(DELETE_OBJECT, jpeg.handle, 0)

    private fun property(code: Int): ByteArray = ptp.read(GET_PROPERTY, MAX_PROPERTY_BYTES, code)

    private fun setProperty(code: Int, data: ByteArray) = ptp.send(SET_PROPERTY, data, code)

    private fun objectHandles(): Set<Int> {
        val data = ptp.read(GET_OBJECT_HANDLES, 64 * 1024, -1, 0, 0).littleEndian()
        if (data.remaining() < 4) throw IOException("The camera returned an invalid object list")
        val count = data.int
        if (data.remaining() % 4 != 0 || count != data.remaining() / 4) {
            throw IOException("The camera returned an invalid object list")
        }
        return buildSet {
            repeat(count) { add(data.int) }
        }
    }

    private fun findNewJpeg(previous: Set<Int>): FujiRenderedJpeg? {
        try {
            val handles = objectHandles() - previous
            if (handles.isEmpty()) return null
            val handle = handles.singleOrNull()?.takeUnless { it == 0 || it == -1 }
                ?: throw IOException("The camera returned an ambiguous conversion result")
            val info = ptp.read(GET_OBJECT_INFO, MAX_PROPERTY_BYTES, handle).littleEndian()
            if (info.remaining() < 52 || info.getShort(4).toInt() != JPEG_FORMAT) {
                throw IOException("The camera did not return a JPEG")
            }
            val size = info.getInt(8)
            if (size !in 4..MAX_JPEG_BYTES) throw IOException("The camera returned an invalid JPEG size")
            return FujiRenderedJpeg(handle, size)
        } catch (error: PtpResponseException) {
            if (error.code == 0x2019) return null // Device busy while rendering.
            throw error
        }
    }

    private companion object {
        const val GET_OBJECT_HANDLES = 0x1007
        const val GET_OBJECT_INFO = 0x1008
        const val GET_OBJECT = 0x1009
        const val DELETE_OBJECT = 0x100b
        const val GET_PROPERTY = 0x1015
        const val SET_PROPERTY = 0x1016
        const val SEND_RAF_INFO = 0x900c
        const val SEND_RAF = 0x900d
        const val USB_MODE = 0xd16e
        const val START_CONVERSION = 0xd183
        const val CONVERSION_PROFILE = 0xd185
        const val RAW_CONVERSION_MODE = 6
        const val RAF_FORMAT = 0xf802
        const val JPEG_FORMAT = 0x3801
        const val MAX_PROPERTY_BYTES = 4096
        const val MAX_JPEG_BYTES = 64 * 1024 * 1024
    }
}

internal data class FujiRenderedJpeg(val handle: Int, val size: Int)

// Conversion profile layout: https://github.com/zgrimz/fujifilm-ptp-reference/blob/main/docs/06-conversion-profile.md
private const val PROFILE_TABLE_OFFSET = 0x1fd
private const val FILE_TYPE_OFFSET = PROFILE_TABLE_OFFSET + 2 * Int.SIZE_BYTES
private const val FILM_SIMULATION_CELL = 8
private const val JPEG_FILE_TYPE = 7

internal fun editFujiConversionProfile(profile: ByteArray, settings: FujiDevelopmentSettings): ByteArray {
    val cells = (profile.size - PROFILE_TABLE_OFFSET) / Int.SIZE_BYTES
    if (profile.size !in 601..629 || (profile.size - PROFILE_TABLE_OFFSET) % Int.SIZE_BYTES != 0) {
        throw FujiExportException(R.string.fuji_profile_unsupported)
    }
    val edited = profile.copyOf().littleEndian()
    val count = edited.getShort(0).toInt()
    if (count != cells && !(profile.size == 629 && count == cells - 1)) {
        throw FujiExportException(R.string.fuji_profile_unsupported)
    }
    edited.putInt(FILE_TYPE_OFFSET, JPEG_FILE_TYPE)
    for ((cell, value) in settings.profileCells) {
        if (cell !in 6 until cells) throw FujiExportException(R.string.fuji_profile_unsupported)
        edited.putInt(profileOffset(cell), value)
    }
    return edited.array()
}

private fun profileOffset(cell: Int) = PROFILE_TABLE_OFFSET + cell * Int.SIZE_BYTES

internal fun ByteArray.littleEndian(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
