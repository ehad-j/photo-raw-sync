package com.eddboy.photorawsync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal interface PtpBulkTransport {
    val outputPacketSize: Int
    fun read(buffer: ByteArray): Int
    fun write(buffer: ByteArray, count: Int)
}

internal class PtpResponseException(val code: Int, operation: Int) :
    IOException("Camera returned PTP 0x${code.toString(16)} for 0x${operation.toString(16)}")

// PTP USB containers can share a read buffer or span several USB transfers.
internal class FujiPtp(
    private val transport: PtpBulkTransport,
    private val checkActive: () -> Unit
) {
    private val input = ByteArray(CHUNK_SIZE)
    private var inputPosition = 0
    private var inputEnd = 0
    private var nextTransaction = 0
    private var sessionOpen = false
    private var awaitingResponse = false

    fun openSession() {
        val transaction = start(OPEN_SESSION, intArrayOf(1))
        finish(OPEN_SESSION, transaction)
        sessionOpen = true
    }

    fun closeSession() {
        if (!sessionOpen || awaitingResponse) return
        val transaction = start(CLOSE_SESSION, intArrayOf())
        finish(CLOSE_SESSION, transaction)
        sessionOpen = false
    }

    fun command(operation: Int, vararg parameters: Int) {
        val transaction = start(operation, parameters)
        finish(operation, transaction)
    }

    fun send(operation: Int, data: ByteArray, vararg parameters: Int) =
        send(operation, ByteArrayInputStream(data), data.size, *parameters)

    fun send(operation: Int, source: InputStream, size: Int, vararg parameters: Int) {
        val transaction = start(operation, parameters)
        val buffer = ByteArray(CHUNK_SIZE)
        val length = HEADER_SIZE + size
        header(length, DATA, operation, transaction).array().copyInto(buffer)
        var remaining = size
        var offset = HEADER_SIZE
        do {
            checkActive()
            val count = minOf(remaining, buffer.size - offset)
            source.readExactly(buffer, offset, count)
            transport.write(buffer, count + offset)
            remaining -= count
            offset = 0
        } while (remaining > 0)
        if (length % transport.outputPacketSize == 0) transport.write(buffer, 0)
        finish(operation, transaction)
    }

    fun read(operation: Int, limit: Int, vararg parameters: Int): ByteArray {
        val data = ByteArrayOutputStream()
        receive(operation, parameters, data, 0..limit)
        return data.toByteArray()
    }

    fun download(operation: Int, output: OutputStream, size: Int, vararg parameters: Int) {
        receive(operation, parameters, output, size..size)
    }

    private fun receive(operation: Int, parameters: IntArray, output: OutputStream, sizes: IntRange) {
        val transaction = start(operation, parameters)
        val data = readHeader(transaction)
        if (data.type == RESPONSE) {
            acceptResponse(data, operation)
            throw IOException("The camera returned no PTP data")
        }
        if (data.type != DATA || data.code != operation || data.size !in sizes) {
            throw IOException("Unexpected camera data for PTP 0x${operation.toString(16)}")
        }
        drain(data.size, output)
        finish(operation, transaction)
    }

    private fun start(operation: Int, parameters: IntArray): Int {
        checkActive()
        check(!awaitingResponse)
        val transaction = nextTransaction++
        val length = HEADER_SIZE + parameters.size * Int.SIZE_BYTES
        val packet = header(length, COMMAND, operation, transaction, length)
        parameters.forEach { packet.putInt(it) }
        awaitingResponse = true
        transport.write(packet.array(), length)
        return transaction
    }

    private fun finish(operation: Int, transaction: Int) = acceptResponse(readHeader(transaction), operation)

    private fun acceptResponse(response: Container, operation: Int) {
        if (response.type != RESPONSE || response.size > 5 * Int.SIZE_BYTES ||
            response.size % Int.SIZE_BYTES != 0
        ) {
            throw IOException("Invalid PTP response")
        }
        drain(response.size)
        awaitingResponse = false
        if (response.code != OK) throw PtpResponseException(response.code, operation)
    }

    private fun readHeader(transaction: Int): Container {
        val bytes = ByteArray(HEADER_SIZE)
        var offset = 0
        while (offset < bytes.size) {
            loadInput()
            val count = minOf(bytes.size - offset, inputEnd - inputPosition)
            input.copyInto(bytes, offset, inputPosition, inputPosition + count)
            inputPosition += count
            offset += count
        }
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val length = header.int
        val type = header.short.toInt() and 0xffff
        val code = header.short.toInt() and 0xffff
        if (length < HEADER_SIZE || header.int != transaction) throw IOException("Invalid PTP container")
        return Container(length - HEADER_SIZE, type, code)
    }

    private fun drain(size: Int, output: OutputStream? = null) {
        var remaining = size
        while (remaining > 0) {
            checkActive()
            loadInput()
            val count = minOf(remaining, inputEnd - inputPosition)
            output?.write(input, inputPosition, count)
            inputPosition += count
            remaining -= count
        }
    }

    private fun loadInput() {
        if (inputPosition < inputEnd) return
        repeat(3) {
            checkActive()
            val count = transport.read(input)
            if (count !in 0..input.size) throw IOException("USB read from the camera failed")
            if (count > 0) {
                inputPosition = 0
                inputEnd = count
                return
            }
        }
        throw IOException("USB read from the camera was empty")
    }

    private data class Container(val size: Int, val type: Int, val code: Int)

    private companion object {
        const val HEADER_SIZE = 12
        const val CHUNK_SIZE = 16 * 1024
        const val COMMAND = 1
        const val DATA = 2
        const val RESPONSE = 3
        const val OK = 0x2001
        const val OPEN_SESSION = 0x1002
        const val CLOSE_SESSION = 0x1003

        fun header(length: Int, type: Int, operation: Int, transaction: Int, capacity: Int = HEADER_SIZE): ByteBuffer =
            ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(length).putShort(type.toShort()).putShort(operation.toShort()).putInt(transaction)
    }
}

internal fun InputStream.readExactly(buffer: ByteArray, offset: Int = 0, size: Int = buffer.size) {
    var position = 0
    while (position < size) {
        val count = read(buffer, offset + position, size - position)
        if (count <= 0) throw IOException("File ended before its declared size")
        position += count
    }
}
