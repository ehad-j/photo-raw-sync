package com.eddboy.photorawsync

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/** One committed editor adjustment. Operations render in commit order on the EXIF-oriented source. */
internal sealed interface JpegEditOperation {
    data object RotateQuarter : JpegEditOperation
    data object FlipHorizontal : JpegEditOperation

    /** Bounds normalized to the canvas present when the crop committed. */
    data class Crop(val bounds: RectF) : JpegEditOperation

    /** Degrees around the canvas center; the canvas grows and new corners are filled [STRAIGHTEN_FILL]. */
    data class Straighten(val angleDegrees: Float) : JpegEditOperation

    /**
     * Per-gesture tone deltas in exposure stops, contrast, highlights, and shadows. One slider
     * gesture commits one operation, so the committed per-channel sum matches the slider total.
     */
    data class Light(
        val deltaExposure: Float,
        val deltaContrast: Float,
        val deltaHighlights: Float,
        val deltaShadows: Float
    ) : JpegEditOperation {
        val isNeutral: Boolean
            get() = deltaExposure == 0f && deltaContrast == 0f && deltaHighlights == 0f && deltaShadows == 0f
    }

    /**
     * Per-gesture color deltas in warmth (red–blue balance), tint (green–magenta), and saturation.
     * One slider gesture commits one operation, so the committed per-channel sum matches the slider total.
     */
    data class Color(
        val deltaWarmth: Float,
        val deltaTint: Float,
        val deltaSaturation: Float
    ) : JpegEditOperation {
        val isNeutral: Boolean
            get() = deltaWarmth == 0f && deltaTint == 0f && deltaSaturation == 0f
    }
}

internal const val STRAIGHTEN_FILL = Color.WHITE

/** Largest pixel count an intermediate bitmap may use, matching the export memory budget. */
internal fun jpegEditPixelBudget(context: Context): Long = minOf(
    (context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128) * MIB * 4 / 5,
    256 * MIB
).let { (it - TONE_CHUNK_PIXELS * 4L).coerceAtLeast(0L) / 8 }

/**
 * Geometry runs in history order. Each tone panel applies its current settings once where it first
 * appears in the history. Later gestures update that panel without reprocessing clipped pixels.
 */
internal fun renderJpegEdit(source: Bitmap, operations: List<JpegEditOperation>, maxPixels: Long): Bitmap {
    val light = jpegLightTotals(operations)
    val color = jpegColorTotals(operations)
    var appliedLight = false
    var appliedColor = false
    var result = source
    try {
        for (operation in operations) {
            val resolved = when (operation) {
                is JpegEditOperation.Light -> {
                    if (appliedLight) continue
                    appliedLight = true
                    JpegEditOperation.Light(light[0], light[1], light[2], light[3])
                }
                is JpegEditOperation.Color -> {
                    if (appliedColor) continue
                    appliedColor = true
                    JpegEditOperation.Color(color[0], color[1], color[2])
                }
                else -> operation
            }
            val reuse = result !== source && result.isMutable &&
                (resolved is JpegEditOperation.Light || resolved is JpegEditOperation.Color)
            // A geometry pass may need a third bitmap while the original and intermediate are held.
            val allocationLimit = if (result === source || reuse || maxPixels > Long.MAX_VALUE / 2) {
                maxPixels
            } else {
                minOf(maxPixels, maxPixels * 2 - source.pixelCount - result.pixelCount)
            }
            val next = applyJpegOperation(result, resolved, allocationLimit, reuse)
            if (next !== result && result !== source) result.recycle()
            result = next
        }
        return result
    } catch (error: Throwable) {
        if (result !== source) result.recycle()
        throw error
    }
}

private val Bitmap.pixelCount: Long get() = width.toLong() * height

internal fun applyJpegOperation(source: Bitmap, operation: JpegEditOperation, maxPixels: Long): Bitmap =
    applyJpegOperation(source, operation, maxPixels, reuse = false)

private fun applyJpegOperation(
    source: Bitmap, operation: JpegEditOperation, maxPixels: Long, reuse: Boolean
): Bitmap {
    val width = source.width
    val height = source.height
    return when (operation) {
        JpegEditOperation.RotateQuarter -> createTransformed(source, maxPixels) {
            Matrix().apply { setRotate(90f) }
        }
        JpegEditOperation.FlipHorizontal -> createTransformed(source, maxPixels) {
            Matrix().apply {
                setScale(-1f, 1f)
                postTranslate(width.toFloat(), 0f)
            }
        }
        is JpegEditOperation.Crop -> {
            val left = (operation.bounds.left.coerceIn(0f, 1f) * width).toInt()
            val top = (operation.bounds.top.coerceIn(0f, 1f) * height).toInt()
            val right = (operation.bounds.right.coerceIn(0f, 1f) * width).toInt().coerceAtLeast(left + 1)
            val bottom = (operation.bounds.bottom.coerceIn(0f, 1f) * height).toInt().coerceAtLeast(top + 1)
            val cropWidth = right - left
            val cropHeight = bottom - top
            guardPixels(cropWidth.toLong() * cropHeight, maxPixels)
            Bitmap.createBitmap(source, left, top, cropWidth, cropHeight)
        }
        is JpegEditOperation.Straighten -> straighten(source, operation.angleDegrees, maxPixels)
        is JpegEditOperation.Light -> light(source, operation, maxPixels, reuse)
        is JpegEditOperation.Color -> color(source, operation, maxPixels, reuse)
    }
}

private inline fun createTransformed(source: Bitmap, maxPixels: Long, matrix: () -> Matrix): Bitmap {
    guardPixels(source.width.toLong() * source.height, maxPixels)
    return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix(), false)
}

private fun straighten(source: Bitmap, angleDegrees: Float, maxPixels: Long): Bitmap {
    if (angleDegrees == 0f) return source
    val transform = jpegStraightenTransform(source.width, source.height, angleDegrees)
    guardPixels(transform.width.toLong() * transform.height, maxPixels)
    val result = Bitmap.createBitmap(transform.width, transform.height, Bitmap.Config.ARGB_8888)
    Canvas(result).apply {
        drawColor(STRAIGHTEN_FILL)
        drawBitmap(source, transform.matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
    }
    return result
}

private fun light(source: Bitmap, operation: JpegEditOperation.Light, maxPixels: Long, reuse: Boolean): Bitmap {
    if (operation.isNeutral) return source
    val lut = jpegLightLut(operation)
    return transformTonePixels(source, maxPixels, reuse) { pixel ->
        (pixel and ALPHA_MASK) or (lut[Color.red(pixel)] shl 16) or
            (lut[Color.green(pixel)] shl 8) or lut[Color.blue(pixel)]
    }
}

private fun color(source: Bitmap, operation: JpegEditOperation.Color, maxPixels: Long, reuse: Boolean): Bitmap {
    if (operation.isNeutral) return source
    val lut = jpegColorLut(operation)
    val saturation = 1f + operation.deltaSaturation
    return transformTonePixels(source, maxPixels, reuse) { pixel ->
        val red = lut[Color.red(pixel)]
        val green = lut[256 + Color.green(pixel)]
        val blue = lut[512 + Color.blue(pixel)]
        if (operation.deltaSaturation == 0f) {
            (pixel and ALPHA_MASK) or (red shl 16) or (green shl 8) or blue
        } else {
            val luma = LUMA_RED * red + LUMA_GREEN * green + LUMA_BLUE * blue
            (pixel and ALPHA_MASK) or
                (saturatedChannel(red, luma, saturation) shl 16) or
                (saturatedChannel(green, luma, saturation) shl 8) or
                saturatedChannel(blue, luma, saturation)
        }
    }
}

private inline fun transformTonePixels(
    source: Bitmap, maxPixels: Long, reuse: Boolean, transform: (Int) -> Int
): Bitmap {
    guardPixels(source.pixelCount, maxPixels)
    val width = minOf(source.width, TONE_CHUNK_PIXELS)
    val height = minOf(source.height, TONE_CHUNK_PIXELS / width)
    val pixels = IntArray(width * height)
    val result = if (reuse) source else Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    try {
        for (y in 0 until source.height step height) {
            val rows = minOf(height, source.height - y)
            for (x in 0 until source.width step width) {
                val columns = minOf(width, source.width - x)
                source.getPixels(pixels, 0, columns, x, y, columns, rows)
                for (index in 0 until columns * rows) pixels[index] = transform(pixels[index])
                result.setPixels(pixels, 0, columns, x, y, columns, rows)
            }
        }
        return result
    } catch (error: Throwable) {
        if (result !== source) result.recycle()
        throw error
    }
}

private fun saturatedChannel(value: Int, luma: Float, saturation: Float): Int =
    (luma + (value - luma) * saturation).toInt().coerceIn(0, 255)

/** Composes the light adjustments into one 256-entry table mapping each 8-bit channel value. */
internal fun jpegLightLut(operation: JpegEditOperation.Light): IntArray = IntArray(256) { index ->
    val encodedInput = index / 255f
    var value = encodedInput
    if (operation.deltaExposure != 0f) {
        val scaled = srgbToLinear(encodedInput) * Math.pow(2.0, operation.deltaExposure.toDouble())
        value = linearToSrgb(scaled.toFloat())
    }
    value += operation.deltaShadows * shadowWeight(value) * LIGHT_RANGE_SCALE
    value += operation.deltaHighlights * highlightWeight(value) * LIGHT_RANGE_SCALE
    value += operation.deltaContrast * (smoothstep(value) - value)
    (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
}

/**
 * Composes warmth and tint into one 768-entry table with 256 entries per channel in red, green,
 * and blue order. Each gain scales linear light, so warmth reddens or cools red against blue and
 * tint greens or magentas the green channel.
 */
internal fun jpegColorLut(operation: JpegEditOperation.Color): IntArray = IntArray(768) { index ->
    val gain = when (index / 256) {
        0 -> 1f + COLOR_WB_GAIN * operation.deltaWarmth
        1 -> 1f - COLOR_WB_GAIN * operation.deltaTint
        else -> 1f - COLOR_WB_GAIN * operation.deltaWarmth
    }
    val scaled = gain * srgbToLinear((index % 256) / 255f)
    (linearToSrgb(scaled).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
}

private fun shadowWeight(value: Float): Float = (1f - 2f * value).coerceAtLeast(0f).let { it * it }

private fun highlightWeight(value: Float): Float = (2f * value - 1f).coerceAtLeast(0f).let { it * it }

private fun smoothstep(value: Float): Float = value * value * (3f - 2f * value)

private fun srgbToLinear(value: Float): Float =
    if (value <= 0.04045f) value / 12.92f else Math.pow(((value + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()

private fun linearToSrgb(value: Float): Float {
    if (value <= 0.0031308f) return 12.92f * value
    return (1.055f * Math.pow(value.coerceAtLeast(0f).toDouble(), 1 / 2.4).toFloat() - 0.055f).coerceAtLeast(0f)
}

/** Sum in slider ticks so undo and restored settings always land on the same exact step. */
internal fun jpegLightTotals(operations: List<JpegEditOperation>): FloatArray {
    val totals = IntArray(4)
    for (operation in operations) {
        if (operation is JpegEditOperation.Light) {
            totals[0] += operation.deltaExposure.toToneTicks()
            totals[1] += operation.deltaContrast.toToneTicks()
            totals[2] += operation.deltaHighlights.toToneTicks()
            totals[3] += operation.deltaShadows.toToneTicks()
        }
    }
    return FloatArray(totals.size) { index ->
        totals[index].toToneValue(if (index == 0) 2 * TONE_TICKS_PER_UNIT else TONE_TICKS_PER_UNIT)
    }
}

internal fun jpegColorTotals(operations: List<JpegEditOperation>): FloatArray {
    val totals = IntArray(3)
    for (operation in operations) {
        if (operation is JpegEditOperation.Color) {
            totals[0] += operation.deltaWarmth.toToneTicks()
            totals[1] += operation.deltaTint.toToneTicks()
            totals[2] += operation.deltaSaturation.toToneTicks()
        }
    }
    return FloatArray(totals.size) { totals[it].toToneValue(TONE_TICKS_PER_UNIT) }
}

internal fun Float.toToneTicks(): Int = if (isFinite()) (this * TONE_TICKS_PER_UNIT).roundToInt() else 0

private fun Int.toToneValue(limit: Int): Float = coerceIn(-limit, limit) / TONE_TICKS_PER_UNIT.toFloat()

internal data class JpegStraightenTransform(val width: Int, val height: Int, val matrix: Matrix)

internal fun jpegStraightenTransform(width: Int, height: Int, degrees: Float): JpegStraightenTransform {
    val radians = Math.toRadians(degrees.toDouble())
    val cosine = abs(cos(radians))
    val sine = abs(sin(radians))
    val canvasWidth = ceil(width * cosine + height * sine).toInt()
    val canvasHeight = ceil(width * sine + height * cosine).toInt()
    val matrix = Matrix().apply {
        setRotate(degrees, width / 2f, height / 2f)
        postTranslate((canvasWidth - width) / 2f, (canvasHeight - height) / 2f)
    }
    return JpegStraightenTransform(canvasWidth, canvasHeight, matrix)
}

private fun guardPixels(pixels: Long, maxPixels: Long) {
    if (pixels > maxPixels) throw JpegExportTooLarge()
}

internal fun JpegEditOperation.encode(): String = when (this) {
    JpegEditOperation.RotateQuarter -> "r"
    JpegEditOperation.FlipHorizontal -> "f"
    is JpegEditOperation.Crop ->
        "c:" + listOf(bounds.left, bounds.top, bounds.right, bounds.bottom).joinToString(",") { it.toString() }
    is JpegEditOperation.Straighten -> "s:" + angleDegrees.toString()
    is JpegEditOperation.Light ->
        "l:" + listOf(deltaExposure, deltaContrast, deltaHighlights, deltaShadows).joinToString(",")
    is JpegEditOperation.Color ->
        "k:" + listOf(deltaWarmth, deltaTint, deltaSaturation).joinToString(",")
}

internal fun decodeJpegOperation(value: String): JpegEditOperation? = when {
    value == "r" -> JpegEditOperation.RotateQuarter
    value == "f" -> JpegEditOperation.FlipHorizontal
    value.startsWith("c:") -> value.removePrefix("c:")
        .split(",").map { it.toFloatOrNull() }
        .takeIf { it.size == 4 && it.none { bound -> bound == null } }
        ?.let { JpegEditOperation.Crop(RectF(it[0]!!, it[1]!!, it[2]!!, it[3]!!)) }
    value.startsWith("s:") -> value.removePrefix("s:").toFloatOrNull()?.let(JpegEditOperation::Straighten)
    value.startsWith("l:") -> value.removePrefix("l:")
        .split(",").map { it.toFloatOrNull() }
        .takeIf { it.size == 4 && it.none { delta -> delta == null } }
        ?.let { JpegEditOperation.Light(it[0]!!, it[1]!!, it[2]!!, it[3]!!) }
    value.startsWith("k:") -> value.removePrefix("k:")
        .split(",").map { it.toFloatOrNull() }
        .takeIf { it.size == 3 && it.none { delta -> delta == null } }
        ?.let { JpegEditOperation.Color(it[0]!!, it[1]!!, it[2]!!) }
    else -> null
}

internal const val TONE_TICKS_PER_UNIT = 100
private const val TONE_CHUNK_PIXELS = 64 * 1024
private const val MIB = 1024L * 1024
private const val ALPHA_MASK = 0xFF000000.toInt()

/** Largest lift or press a full-range shadows/highlights adjustment applies at its tonal extreme. */
private const val LIGHT_RANGE_SCALE = 0.5f

/** Largest per-channel linear-light gain swing a full-range warmth or tint adjustment applies. */
private const val COLOR_WB_GAIN = 0.4f

private const val LUMA_RED = 0.2126f
private const val LUMA_GREEN = 0.7152f
private const val LUMA_BLUE = 0.0722f
