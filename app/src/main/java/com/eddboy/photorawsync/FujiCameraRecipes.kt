package com.eddboy.photorawsync

import kotlinx.coroutines.delay

// The USB selector changes the slot targeted by reads. It never recalls the recipe for shooting.
// https://github.com/ILFforever/fujifilm-ptp-recipes/blob/main/docs/protocol.md#8-read-flow
internal class FujiCameraRecipes(private val ptp: FujiPtp) {
    suspend fun read(): List<FujiCameraRecipe> {
        val original = ptp.read(GET_PROPERTY, 2, SLOT_SELECTOR)
        if (original.size != 2 || original[0].toInt() !in 1..7 || original[1] != 0.toByte()) {
            throw FujiExportException(R.string.fuji_recipe_values_unavailable)
        }
        try {
            return (1..7).map { slot ->
                select(byteArrayOf(slot.toByte(), 0))
                val name = ptp.read(GET_PROPERTY, MAX_NAME_BYTES, SLOT_NAME).toFujiRecipeName()
                val fields = FujiRecipeField.entries.associateWith { field ->
                    val data = ptp.read(GET_PROPERTY, 2, field.property)
                    if (data.size != 2) throw FujiExportException(R.string.fuji_recipe_values_unavailable)
                    val value = data.littleEndian().short.toInt()
                    if (field.signed) value else value and 0xffff
                }
                FujiCameraRecipe(slot, name, fields)
            }
        } finally {
            select(original)
        }
    }

    private suspend fun select(value: ByteArray) {
        ptp.send(SET_PROPERTY, value, SLOT_SELECTOR)
        delay(100)
        if (!ptp.read(GET_PROPERTY, 2, SLOT_SELECTOR).contentEquals(value)) {
            throw FujiExportException(R.string.fuji_recipe_values_unavailable)
        }
    }

    private companion object {
        const val GET_PROPERTY = 0x1015
        const val SET_PROPERTY = 0x1016
        const val SLOT_SELECTOR = 0xd18c
        const val SLOT_NAME = 0xd18d
        const val MAX_NAME_BYTES = 511
    }
}

internal fun ByteArray.toFujiRecipeName(): String {
    val units = firstOrNull()?.toInt()?.and(0xff)
        ?: throw FujiExportException(R.string.fuji_recipe_values_unavailable)
    if (size != 1 + 2 * units || (units != 0 && (this[lastIndex - 1] != 0.toByte() || last() != 0.toByte()))) {
        throw FujiExportException(R.string.fuji_recipe_values_unavailable)
    }
    return if (units == 0) "" else String(this, 1, 2 * (units - 1), Charsets.UTF_16LE).trim()
}

internal data class FujiCameraRecipe(
    val slot: Int,
    val name: String,
    val fields: Map<FujiRecipeField, Int>
) {
    fun settings(): FujiDevelopmentSettings {
        val wbMode = fields.getValue(FujiRecipeField.WHITE_BALANCE)
        val film = fields.getValue(FujiRecipeField.FILM_SIMULATION)
        val monochrome = film in 6..9 || film in 12..15
        val cells = buildMap {
            for ((field, value) in fields) {
                when (field) {
                    FujiRecipeField.COLOR_TEMPERATURE -> if (wbMode != 0x8007) continue
                    FujiRecipeField.MONO_WARM_COOL, FujiRecipeField.MONO_MAGENTA_GREEN -> if (!monochrome) continue
                    else -> Unit
                }
                put(field.cell, value)
            }
            if (wbMode != 0) put(11, 2) // Use the recipe's white balance mode.
        }
        return FujiDevelopmentSettings("camera-c$slot", cells)
    }
}

// The same values are used in these custom-slot properties and RAW profile cells.
// https://github.com/zgrimz/fujifilm-ptp-reference/blob/main/docs/06-conversion-profile.md#bank-properties-and-profile-cells
internal enum class FujiRecipeField(val property: Int, val cell: Int, val signed: Boolean = false) {
    FILM_SIMULATION(0xd192, 8),
    MONO_WARM_COOL(0xd193, 23, true),
    MONO_MAGENTA_GREEN(0xd194, 26, true),
    GRAIN_EFFECT(0xd195, 9),
    COLOR_CHROME(0xd196, 10),
    COLOR_CHROME_BLUE(0xd197, 25),
    SMOOTH_SKIN(0xd198, 24),
    WHITE_BALANCE(0xd199, 12),
    WB_SHIFT_RED(0xd19a, 13, true),
    WB_SHIFT_BLUE(0xd19b, 14, true),
    COLOR_TEMPERATURE(0xd19c, 15),
    HIGHLIGHT_TONE(0xd19d, 16, true),
    SHADOW_TONE(0xd19e, 17, true),
    COLOR(0xd19f, 18, true),
    SHARPNESS(0xd1a0, 19, true),
    NOISE_REDUCTION(0xd1a1, 20),
    CLARITY(0xd1a2, 27, true)
}
