package com.eddboy.photorawsync

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

internal object RafPreview {
    private val magic = "FUJIFILMCCD-RAW".toByteArray(Charsets.US_ASCII)
    private const val JPEG_OFFSET_FIELD = 84
    private const val HEADER_SIZE = JPEG_OFFSET_FIELD + 8
    private const val MAX_PREVIEW_BYTES = 32L * 1024 * 1024

    fun read(channel: FileChannel): ByteBuffer? {
        val header = ByteBuffer.allocate(HEADER_SIZE)
        if (!channel.readFully(header, 0)) return null

        val signature = ByteArray(magic.size).also { header.get(it) }
        if (!signature.contentEquals(magic)) return null

        // RAF stores the embedded JPEG's offset and length as big-endian unsigned integers.
        val offset = Integer.toUnsignedLong(header.getInt(JPEG_OFFSET_FIELD))
        val length = Integer.toUnsignedLong(header.getInt(JPEG_OFFSET_FIELD + 4))
        if (offset < HEADER_SIZE || length !in 3L..MAX_PREVIEW_BYTES) return null
        if (offset + length > channel.size()) return null

        val jpeg = ByteBuffer.allocate(length.toInt())
        if (!channel.readFully(jpeg, offset)) return null
        return jpeg.takeIf {
            it.get(0) == 0xff.toByte() && it.get(1) == 0xd8.toByte() && it.get(2) == 0xff.toByte()
        }
    }

    private fun FileChannel.readFully(buffer: ByteBuffer, offset: Long): Boolean {
        while (buffer.hasRemaining()) {
            if (read(buffer, offset + buffer.position()) <= 0) return false
        }
        buffer.flip()
        return true
    }
}
