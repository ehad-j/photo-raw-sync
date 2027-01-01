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
}

internal fun decodeJpegOperation(value: String): JpegEditOperation? = when {
    value == "r" -> JpegEditOperation.RotateQuarter
    value == "f" -> JpegEditOperation.FlipHorizontal
    value.startsWith("c:") -> value.removePrefix("c:")
        .split(",").map { it.toFloatOrNull() }
        .takeIf { it.size == 4 && it.none { bound -> bound == null } }
        ?.let { JpegEditOperation.Crop(RectF(it[0]!!, it[1]!!, it[2]!!, it[3]!!)) }
    value.startsWith("s:") -> value.removePrefix("s:").toFloatOrNull()?.let(JpegEditOperation::Straighten)
    else -> null
}

private const val MIB = 1024L * 1024