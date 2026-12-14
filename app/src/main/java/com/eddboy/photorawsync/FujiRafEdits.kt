package com.eddboy.photorawsync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

internal data class FujiSavedEdit(val selection: String, val cells: Map<Int, Int>)

/** Stores development settings in the preview JPEG's XMP while preserving the original capture. */
internal object FujiRafEdits {
    private const val HEADER_BYTES = 108
    private const val JPEG_LENGTH = 88
    private const val METADATA_OFFSET = 92
    private const val SENSOR_OFFSET = 100
    private const val PACKET_BYTES = 4096
    private const val NAMESPACE = "https://photorawsync.app/ns/fuji-development/1.0/"
    private const val XMP_IDENTIFIER = "http://ns.adobe.com/xap/1.0/\u0000"
    private val selectionKey = Regex("[a-zA-Z0-9_:-]{1,40}")
    private val description = Regex(
        """<rdf:Description rdf:about="" xmlns:prs="${Regex.escape(NAMESPACE)}" prs:selection="([^"]*)" prs:cells="([^"]*)"/>"""
    )

    fun read(source: FileChannel): FujiSavedEdit? =
        RafPreview.read(source)?.let { scanPreview(it).packet?.let { packet -> decode(packet.xml) } }

    suspend fun write(source: RandomAccessFile, output: OutputStream, edit: FujiSavedEdit) {
        val layout = source.readLayout()
        val jpeg = RafPreview.read(source.channel) ?: throw IOException("Unreadable RAF preview")
        val preview = scanPreview(jpeg)
        val existing = preview.packet
        val packet = encode(edit, existing)
        val position = layout.jpegStart + (existing?.offset ?: preview.insertOffset)
        // Grow the preview only when the packet has no room left in its existing padding.
        val delta = packet.size - (existing?.size ?: 0)
        val header = ByteBuffer.wrap(layout.header)
        header.putInt(JPEG_LENGTH, Math.addExact(header.getInt(JPEG_LENGTH), delta))
        header.putInt(METADATA_OFFSET, Math.addExact(header.getInt(METADATA_OFFSET), delta))
        header.putInt(SENSOR_OFFSET, Math.addExact(header.getInt(SENSOR_OFFSET), delta))
        output.write(header.array())

        val job = currentCoroutineContext()
        val buffer = ByteArray(64 * 1024)
        fun copy(start: Long, end: Long) {
            source.seek(start)
            while (source.filePointer < end) {
                job.ensureActive()
                val count = minOf(buffer.size.toLong(), end - source.filePointer).toInt()
                source.readFully(buffer, 0, count)
                output.write(buffer, 0, count)
            }
        }
        copy(HEADER_BYTES.toLong(), position)
        output.write(packet)
        copy(position + (existing?.size ?: 0), source.length())
    }

    private class Layout(val header: ByteArray, val jpegStart: Long)
    private data class Packet(val offset: Int, val size: Int, val xml: String)
    private data class Preview(val insertOffset: Int, val packet: Packet?)

    private fun RandomAccessFile.readLayout(): Layout {
        val header = ByteArray(HEADER_BYTES)
        seek(0)
        readFully(header)
        val fields = ByteBuffer.wrap(header)
        val jpegStart = fields.getInt(84).toLong()
        val jpegLength = fields.getInt(JPEG_LENGTH).toLong()
        val jpegEnd = jpegStart + jpegLength
        val metadata = fields.getInt(METADATA_OFFSET).toLong()
        val metadataLength = fields.getInt(METADATA_OFFSET + 4).toLong()
        val sensor = fields.getInt(SENSOR_OFFSET).toLong()
        val sensorLength = fields.getInt(SENSOR_OFFSET + 4).toLong()
        if (String(header, 0, 16, Charsets.US_ASCII) != "FUJIFILMCCD-RAW " ||
            String(header, 28, 32, Charsets.US_ASCII).substringBefore('\u0000').trim() != "X-T30 II" ||
            (64 until 84).any { header[it] != 0.toByte() } ||
            jpegStart < HEADER_BYTES || jpegLength !in 4..(32L * 1024 * 1024 - PACKET_BYTES) ||
            metadata < jpegEnd || metadataLength <= 0 || sensor < metadata + metadataLength ||
            sensorLength <= 0 || sensor + sensorLength > length() || length() > 256L * 1024 * 1024
        ) {
            throw IOException("Unsupported X-T30 II RAF layout")
        }
        return Layout(header, jpegStart)
    }

    private fun scanPreview(jpeg: ByteBuffer): Preview {
        var packet: Packet? = null
        jpeg.position(2)
        while (jpeg.remaining() >= 4) {
            val markerStart = jpeg.position()
            if (jpeg.get().toInt() and 0xff != 0xff) break
            var marker = jpeg.get().toInt() and 0xff
            while (marker == 0xff && jpeg.hasRemaining()) marker = jpeg.get().toInt() and 0xff
            if (marker == 0xda) return Preview(markerStart, packet)
            if (jpeg.remaining() < 2) break
            val bytes = jpeg.short.toInt() and 0xffff
            if (bytes < 2 || bytes - 2 > jpeg.remaining()) break
            val end = jpeg.position() + bytes - 2
            if (marker == 0xe1 && bytes >= XMP_IDENTIFIER.length + 2) {
                val identifier = ByteArray(XMP_IDENTIFIER.length).also(jpeg::get)
                if (identifier.toString(Charsets.US_ASCII) == XMP_IDENTIFIER) {
                    if (packet != null) throw IOException("Multiple XMP packets in the RAF")
                    val xml = ByteArray(end - jpeg.position()).also(jpeg::get)
                    // ISO-8859-1 preserves every original byte while we edit the ASCII XMP markup.
                    packet = Packet(markerStart, end - markerStart, xml.toString(Charsets.ISO_8859_1))
                }
            }
            jpeg.position(end)
        }
        throw IOException("Invalid RAF preview markers")
    }

    private fun encode(edit: FujiSavedEdit, existing: Packet?): ByteArray {
        if (!selectionKey.matches(edit.selection) || edit.cells.keys.any { it !in 3..27 }) {
            throw IOException("Invalid development settings")
        }
        val cells = edit.cells.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }
        val record = """<rdf:Description rdf:about="" xmlns:prs="$NAMESPACE" prs:selection="${edit.selection}" prs:cells="$cells"/>"""
        val xml = if (existing == null) {
            """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                $record
              </rdf:RDF>
            </x:xmpmeta>
            """.trimIndent()
        } else {
            val previous = description.find(existing.xml)
            if (previous != null) {
                existing.xml.replaceRange(previous.range, record)
            } else {
                val end = existing.xml.lastIndexOf("</rdf:RDF>")
                if (end < 0 || NAMESPACE in existing.xml) throw IOException("Unsupported RAF XMP structure")
                existing.xml.substring(0, end) + record + existing.xml.substring(end)
            }
        }
        val trailer = xml.lastIndexOf("<?xpacket end=")
        val paddingEnd = if (trailer >= 0) trailer else xml.trimEnd('\u0000').length
        val paddingStart = xml.substring(0, paddingEnd).trimEnd(' ', '\t', '\r', '\n').length
        val prefixBytes = 4 + XMP_IDENTIFIER.length
        val required = prefixBytes + xml.length - (paddingEnd - paddingStart)
        val current = existing?.size ?: 0
        val growth = (required - current).coerceAtLeast(0)
        val size = current + (growth + PACKET_BYTES - 1) / PACKET_BYTES * PACKET_BYTES
        if (size - 2 > 0xffff) throw IOException("The RAF XMP packet is full")

        val padding = size - prefixBytes - xml.length
        val fitted = if (padding >= 0) {
            xml.substring(0, paddingEnd) + " ".repeat(padding) + xml.substring(paddingEnd)
        } else {
            xml.removeRange(paddingEnd + padding, paddingEnd)
        }
        return ByteBuffer.allocate(size).apply {
            putShort(0xffe1.toShort())
            putShort((size - 2).toShort())
            put(XMP_IDENTIFIER.toByteArray(Charsets.US_ASCII))
            put(fitted.toByteArray(Charsets.ISO_8859_1))
        }.array()
    }

    private fun decode(xml: String): FujiSavedEdit? {
        val match = description.find(xml) ?: return null
        val selection = match.groupValues[1].takeIf(selectionKey::matches) ?: return null
        val cells = mutableMapOf<Int, Int>()
        val recorded = match.groupValues[2]
        if (recorded.isNotEmpty()) {
            for (entry in recorded.split(',')) {
                val cell = entry.substringBefore('=').toIntOrNull()?.takeIf { it in 3..27 } ?: return null
                val value = entry.substringAfter('=', "").toIntOrNull() ?: return null
                if (cells.put(cell, value) != null) return null
            }
        }
        return FujiSavedEdit(selection, cells)
    }
}
