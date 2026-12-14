package com.eddboy.photorawsync

import android.content.Context
import androidx.annotation.StringRes
import java.text.NumberFormat
import kotlin.math.roundToInt

// Cells in the X-T30 II RAW conversion profile, counted from 0x1FD.
// https://github.com/zgrimz/fujifilm-ptp-reference/blob/main/docs/06-conversion-profile.md#parameter-table
internal enum class FujiAdjustment(
    @get:StringRes val section: Int,
    @get:StringRes val title: Int,
    val cell: Int
) {
    IMAGE_SIZE(R.string.fuji_output, R.string.fuji_image_size, 3),
    IMAGE_QUALITY(R.string.fuji_output, R.string.fuji_image_quality, 4),
    COLOR_SPACE(R.string.fuji_output, R.string.fuji_color_space, 22),
    PUSH_PULL(R.string.fuji_tone, R.string.fuji_push_pull, 5),
    DYNAMIC_RANGE(R.string.fuji_tone, R.string.fuji_dynamic_range, 6),
    D_RANGE_PRIORITY(R.string.fuji_tone, R.string.fuji_dr_priority, 7),
    HIGHLIGHT(R.string.fuji_tone, R.string.fuji_highlight_tone, 16),
    SHADOW(R.string.fuji_tone, R.string.fuji_shadow_tone, 17),
    FILM_SIMULATION(R.string.fuji_color_settings, R.string.fuji_film_simulation, 8),
    WHITE_BALANCE(R.string.fuji_color_settings, R.string.fuji_white_balance, 12),
    COLOR_TEMPERATURE(R.string.fuji_color_settings, R.string.fuji_temperature, 15),
    WB_RED(R.string.fuji_color_settings, R.string.fuji_wb_red, 13),
    WB_BLUE(R.string.fuji_color_settings, R.string.fuji_wb_blue, 14),
    COLOR(R.string.fuji_color_settings, R.string.fuji_color, 18),
    MONO_WARM_COOL(R.string.fuji_color_settings, R.string.fuji_mono_warm_cool, 23),
    MONO_MAGENTA_GREEN(R.string.fuji_color_settings, R.string.fuji_mono_magenta_green, 26),
    COLOR_CHROME(R.string.fuji_color_settings, R.string.fuji_chrome, 10),
    COLOR_CHROME_BLUE(R.string.fuji_color_settings, R.string.fuji_chrome_blue, 25),
    GRAIN(R.string.fuji_detail, R.string.fuji_grain, 9),
    SHARPNESS(R.string.fuji_detail, R.string.fuji_sharpness, 19),
    NOISE_REDUCTION(R.string.fuji_detail, R.string.fuji_noise_reduction, 20),
    CLARITY(R.string.fuji_detail, R.string.fuji_clarity, 27),
    LENS_OPTIMIZER(R.string.fuji_detail, R.string.fuji_lens_optimizer, 21);

    fun appliesTo(cells: Map<Int, Int>): Boolean {
        if (cell !in cells) return false
        val simulation = cells[FILM_SIMULATION.cell]
        val monochrome = simulation in 6..9 || simulation in 12..15
        val priority = cells[D_RANGE_PRIORITY.cell]
        return when (this) {
            COLOR_TEMPERATURE -> cells[WHITE_BALANCE.cell] == KELVIN_WHITE_BALANCE
            MONO_WARM_COOL, MONO_MAGENTA_GREEN -> monochrome
            COLOR -> !monochrome
            DYNAMIC_RANGE, HIGHLIGHT, SHADOW -> priority == null || priority == 0
            else -> true
        }
    }

    fun choices(context: Context, profile: FujiAsShotProfile): Map<Int, String> {
        fun labels(vararg options: Pair<Int, Int>) =
            options.associate { (value, label) -> value to context.getString(label) }
        val offWeakStrong = {
            labels(1 to R.string.fuji_off, 2 to R.string.fuji_weak, 3 to R.string.fuji_strong)
        }
        val signed = NumberFormat.getNumberInstance(context.resources.configuration.locales[0]).apply {
            maximumFractionDigits = 2
            isGroupingUsed = false
        }
        fun signedLabel(value: Double) = (if (value > 0) "+" else "") + signed.format(value)
        fun dial(values: IntProgression, scale: Int) =
            values.associateWith { signedLabel(it.toDouble() / scale) }

        return when (this) {
            IMAGE_SIZE -> sizes.associate { size ->
                size.code to context.getString(R.string.fuji_image_size_value, size.grade, size.ratio, size.width, size.height)
            }
            IMAGE_QUALITY -> labels(2 to R.string.fuji_fine, 3 to R.string.fuji_normal)
            COLOR_SPACE -> labels(1 to R.string.fuji_srgb, 2 to R.string.fuji_adobe_rgb)
            PUSH_PULL -> (-6..9).associate { step ->
                val ev = (step * 1000.0 / 3).roundToInt()
                ev to context.getString(R.string.fuji_ev_value, signedLabel(ev / 1000.0))
            }
            DYNAMIC_RANGE -> {
                val captureRange = profile.cells[cell] ?: 100
                val levels = if (captureRange >= 800) listOf(100, 200, 400, 800) else listOf(100, 200, 400)
                levels.filter { it == 100 || it <= captureRange }.associateWith {
                    context.getString(R.string.fuji_percentage, it)
                }
            }
            D_RANGE_PRIORITY -> labels(0 to R.string.fuji_off, 1 to R.string.fuji_weak, 2 to R.string.fuji_strong)
            HIGHLIGHT, SHADOW -> dial(-20..40 step 5, 10)
            FILM_SIMULATION -> FujiFilmSimulation.entries.associate { it.value to context.getString(it.label) }
            WHITE_BALANCE -> labels(
                0 to R.string.fuji_as_shot,
                2 to R.string.fuji_auto,
                0x8020 to R.string.fuji_white_priority,
                0x8021 to R.string.fuji_ambience_priority,
                4 to R.string.fuji_daylight,
                0x8006 to R.string.fuji_shade,
                6 to R.string.fuji_incandescent,
                8 to R.string.fuji_underwater,
                KELVIN_WHITE_BALANCE to R.string.fuji_temperature
            ) + (1..3).associate { (0x8000 + it) to context.getString(R.string.fuji_fluorescent, it) } +
                (1..3).associate { (0x8007 + it) to context.getString(R.string.fuji_custom_wb, it) }
            COLOR_TEMPERATURE -> emptyMap()
            WB_RED, WB_BLUE -> dial(-9..9, 1)
            COLOR, SHARPNESS -> dial(-40..40 step 10, 10)
            MONO_WARM_COOL, MONO_MAGENTA_GREEN -> dial(-180..180 step 10, 10)
            COLOR_CHROME, COLOR_CHROME_BLUE -> offWeakStrong()
            GRAIN -> labels(
                1 to R.string.fuji_off,
                2 to R.string.fuji_weak_small,
                3 to R.string.fuji_strong_small,
                4 to R.string.fuji_weak_large,
                5 to R.string.fuji_strong_large
            )
            NOISE_REDUCTION -> listOf(0x8000, 0x7000, 0x4000, 0x3000, 0x2000, 0x1000, 0, 0x6000, 0x5000)
                .mapIndexed { index, code -> code to signedLabel((index - 4).toDouble()) }.toMap()
            CLARITY -> dial(-50..50 step 10, 10)
            LENS_OPTIMIZER -> labels(1 to R.string.fuji_on, 2 to R.string.fuji_off)
        }
    }

    fun valueLabel(context: Context, value: Int, choices: Map<Int, String>): String = when {
        value in choices -> choices.getValue(value)
        this == COLOR_TEMPERATURE && value in KELVIN_MIN..KELVIN_MAX ->
            context.getString(R.string.fuji_kelvin_value, value)
        this == GRAIN && value in 6..7 -> context.getString(R.string.fuji_off)
        this == D_RANGE_PRIORITY && value == 3 -> context.getString(R.string.fuji_hdr_plus)
        this == D_RANGE_PRIORITY && value == 0x8000 -> context.getString(R.string.fuji_auto)
        value in setOf(-1, -32768, 0, 0xffff) -> context.getString(R.string.fuji_as_shot)
        else -> context.getString(R.string.fuji_profile_value, value)
    }

    private data class Size(val code: Int, val grade: String, val ratio: String, val width: Int, val height: Int)

    companion object {
        const val KELVIN_WHITE_BALANCE = 0x8007
        const val KELVIN_MIN = 2500
        const val KELVIN_MAX = 10000
        const val KELVIN_STEP = 10

        private val sizes = listOf(
            Size(7, "L", "3:2", 6240, 4160),
            Size(8, "L", "16:9", 6240, 3512),
            Size(9, "L", "1:1", 4160, 4160),
            Size(4, "M", "3:2", 4416, 2944),
            Size(5, "M", "16:9", 4416, 2480),
            Size(6, "M", "1:1", 2944, 2944),
            Size(1, "S", "3:2", 3120, 2080),
            Size(2, "S", "16:9", 3120, 1760),
            Size(3, "S", "1:1", 2080, 2080)
        )
    }
}
