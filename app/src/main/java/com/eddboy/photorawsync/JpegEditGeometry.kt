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
) / 8

/** Folds operations over [source] without recycling it; intermediates are recycled and the result is owned by the caller. */
internal fun renderJpegEdit(source: Bitmap, operations: List<JpegEditOperation>, maxPixels: Long): Bitmap {
    var result = source
    for (operation in operations) {
        val next = applyJpegOperation(result, operation, maxPixels)
        if (next !== result && result !== source) result.recycle()
        result = next
    }
    return result
}

internal fun applyJpegOperation(source: Bitmap, operation: JpegEditOperation, maxPixels: Long): Bitmap {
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
        is JpegEditOperation.Light -> light(source, operation, maxPixels)
        is JpegEditOperation.Color -> color(source, operation, maxPixels)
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

/**
 * Applies the light adjustments through a per-channel transfer table. Exposure scales linear light
 * by 2^stops before encoding; shadows, highlights, and contrast shape the gamma-encoded values.
 * The result is a new bitmap so the session source stays intact for Reset and draft replay.
 */
private fun light(source: Bitmap, operation: JpegEditOperation.Light, maxPixels: Long): Bitmap {
    if (operation.isNeutral) return source
    guardPixels(source.width.toLong() * source.height, maxPixels)
    val lut = jpegLightLut(operation)
    val pixels = IntArray(source.width * source.height)
    source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
    for (index in pixels.indices) {
        val pixel = pixels[index]
        pixels[index] = (pixel and ALPHA_MASK) or
            (lut[Color.red(pixel)] shl 16) or
            (lut[Color.green(pixel)] shl 8) or
            lut[Color.blue(pixel)]
    }
    val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    result.setPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
    return result
}

/**
 * Applies warmth and tint as per-channel gains on linear light through the color table, then scales
 * saturation around the Rec. 709 luma of the adjusted pixel. The result is a new bitmap so the
 * session source stays intact for Reset and draft replay.
 */
private fun color(source: Bitmap, operation: JpegEditOperation.Color, maxPixels: Long): Bitmap {
    if (operation.isNeutral) return source
    guardPixels(source.width.toLong() * source.height, maxPixels)
    val lut = jpegColorLut(operation)
    val pixels = IntArray(source.width * source.height)
    source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
    val saturation = 1f + operation.deltaSaturation
    for (index in pixels.indices) {
        val pixel = pixels[index]
        val red = lut[Color.red(pixel)]
        val green = lut[256 + Color.green(pixel)]
        val blue = lut[512 + Color.blue(pixel)]
        pixels[index] = if (operation.deltaSaturation == 0f) {
            (pixel and ALPHA_MASK) or (red shl 16) or (green shl 8) or blue
        } else {
            val luma = LUMA_RED * red + LUMA_GREEN * green + LUMA_BLUE * blue
            (pixel and ALPHA_MASK) or
                (saturatedChannel(red, luma, saturation) shl 16) or
                (saturatedChannel(green, luma, saturation) shl 8) or
                saturatedChannel(blue, luma, saturation)
        }
    }
    val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    result.setPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
    return result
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

/** Per-channel sums of the committed light deltas; the editor seeds slider positions from these. */
internal fun jpegLightTotals(operations: List<JpegEditOperation>): FloatArray {
    val totals = FloatArray(4)
    for (operation in operations) {
        if (operation is JpegEditOperation.Light) {
            totals[0] += operation.deltaExposure
            totals[1] += operation.deltaContrast
            totals[2] += operation.deltaHighlights
            totals[3] += operation.deltaShadows
        }
    }
    return totals
}

/** Per-channel sums of the committed color deltas; the editor seeds slider positions from these. */
internal fun jpegColorTotals(operations: List<JpegEditOperation>): FloatArray {
    val totals = FloatArray(3)
    for (operation in operations) {
        if (operation is JpegEditOperation.Color) {
            totals[0] += operation.deltaWarmth
            totals[1] += operation.deltaTint
            totals[2] += operation.deltaSaturation
        }
    }
    return totals
}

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

private const val MIB = 1024L * 1024
private const val ALPHA_MASK = 0xFF000000.toInt()

/** Largest lift or press a full-range shadows/highlights adjustment applies at its tonal extreme. */
private const val LIGHT_RANGE_SCALE = 0.5f

/** Largest per-channel linear-light gain swing a full-range warmth or tint adjustment applies. */
private const val COLOR_WB_GAIN = 0.4f

private const val LUMA_RED = 0.2126f
private const val LUMA_GREEN = 0.7152f
private const val LUMA_BLUE = 0.0722f