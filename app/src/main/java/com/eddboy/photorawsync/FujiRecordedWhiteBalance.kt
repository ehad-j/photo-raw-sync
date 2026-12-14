package com.eddboy.photorawsync

// Fuji MakerNote values must be translated to conversion-profile white balance modes.
// https://github.com/exiftool/exiftool/blob/master/lib/Image/ExifTool/FujiFilm.pm
internal fun fujiRecordedWhiteBalance(note: ByteArray): Map<Int, Int> {
    if (note.size < 14 || !note.copyOfRange(0, 8).contentEquals("FUJIFILM".toByteArray(Charsets.US_ASCII))) {
        return emptyMap()
    }
    val bytes = note.littleEndian()
    val directory = bytes.getInt(8)
    if (directory !in 12..note.size - 2) return emptyMap()
    val count = bytes.getShort(directory).toInt() and 0xffff
    val start = directory + 2
    if (count > (note.size - start) / 12) return emptyMap()
    var mode: Int? = null
    var kelvin: Int? = null
    for (index in 0 until count) {
        val entry = start + index * 12
        if (bytes.getShort(entry + 2).toInt() != 3 || bytes.getInt(entry + 4) != 1) continue
        val value = bytes.getShort(entry + 8).toInt() and 0xffff
        when (bytes.getShort(entry).toInt() and 0xffff) {
            0x1002 -> mode = when (value) {
                0 -> 2
                1 -> 0x8020
                2 -> 0x8021
                0x100 -> 4
                0x200 -> 0x8006
                0x300 -> 0x8001
                0x301 -> 0x8002
                0x302 -> 0x8003
                0x400 -> 6
                0x600 -> 8
                0xf00 -> 0x8008
                0xf01 -> 0x8009
                0xf02 -> 0x800a
                0xff0 -> FujiAdjustment.KELVIN_WHITE_BALANCE
                else -> null
            }
            0x1005 -> kelvin = value.takeIf { it in FujiAdjustment.KELVIN_MIN..FujiAdjustment.KELVIN_MAX }
        }
    }
    val whiteBalance = mode ?: return emptyMap()
    return buildMap {
        put(FujiAdjustment.WHITE_BALANCE.cell, whiteBalance)
        if (whiteBalance == FujiAdjustment.KELVIN_WHITE_BALANCE) {
            kelvin?.let { put(FujiAdjustment.COLOR_TEMPERATURE.cell, it) }
        }
    }
}
