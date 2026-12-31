package com.eddboy.photorawsync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Draggable crop region drawn over the editor preview. Bounds stay normalized to the displayed canvas. */
internal class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x99, 0, 0, 0) }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = dp(2f)
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(0x80, 255, 255, 255)
        strokeWidth = dp(1f)
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private val imageRect = RectF()
    private val cropRect = RectF()
    private val startRect = RectF()
    private val startTouch = PointF()
    private var ratio: Float? = null
    private var dragHandle = HANDLE_NONE

    /** Invoked after the crop region changes so the editor can retain the draft across recreation. */
    var onCropChanged: (() -> Unit)? = null
    val hasCanvas: Boolean get() = !imageRect.isEmpty

    fun setImageRect(rect: RectF) {
        val normalized = normalizedCrop()
        imageRect.set(rect)
        applyNormalized(normalized)
    }

    /** Null leaves the crop free. Otherwise the value is the locked width-to-height ratio. */
    fun setRatio(value: Float?) {
        ratio = value
        val current = ratio ?: return
        val width = min(imageRect.width(), imageRect.height() * current)
        val height = width / current
        val left = (imageRect.centerX() - width / 2).coerceIn(imageRect.left, imageRect.right - width)
        val top = (imageRect.centerY() - height / 2).coerceIn(imageRect.top, imageRect.bottom - height)
        cropRect.set(left, top, left + width, top + height)
        invalidate()
        onCropChanged?.invoke()
    }

    fun setCropRectNormalized(bounds: RectF) = applyNormalized(bounds)

    fun resetToFullCrop() {
        cropRect.set(imageRect)
        invalidate()
        onCropChanged?.invoke()
    }

    fun normalizedCrop(): RectF = if (imageRect.isEmpty) {
        RectF(0f, 0f, 1f, 1f)
    } else {
        RectF(
            (cropRect.left - imageRect.left) / imageRect.width(),
            (cropRect.top - imageRect.top) / imageRect.height(),
            (cropRect.right - imageRect.left) / imageRect.width(),
            (cropRect.bottom - imageRect.top) / imageRect.height()
        )
    }

    private fun applyNormalized(bounds: RectF) {
        cropRect.set(
            imageRect.left + bounds.left.coerceIn(0f, 1f) * imageRect.width(),
            imageRect.top + bounds.top.coerceIn(0f, 1f) * imageRect.height(),
            imageRect.left + bounds.right.coerceIn(0f, 1f) * imageRect.width(),
            imageRect.top + bounds.bottom.coerceIn(0f, 1f) * imageRect.height()
        )
        clampRect(cropRect)
        invalidate()
        onCropChanged?.invoke()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startRect.set(cropRect)
                startTouch.set(event.x, event.y)
                dragHandle = handleAt(event.x, event.y)
                return dragHandle != HANDLE_NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragHandle == HANDLE_NONE) return false
                drag(event.x, event.y)
                invalidate()
                onCropChanged?.invoke()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragHandle = HANDLE_NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun drag(x: Float, y: Float) {
        val dx = x - startTouch.x
        val dy = y - startTouch.y
        if (dragHandle == HANDLE_MOVE) {
            val shiftX = dx.coerceIn(imageRect.left - startRect.left, imageRect.right - startRect.right)
            val shiftY = dy.coerceIn(imageRect.top - startRect.top, imageRect.bottom - startRect.bottom)
            cropRect.set(
                startRect.left + shiftX, startRect.top + shiftY,
                startRect.right + shiftX, startRect.bottom + shiftY
            )
            return
        }
        val locked = ratio
        if (locked == null) {
            dragFree(dx, dy)
        } else {
            dragLocked(x, y, locked)
        }
    }

    private fun dragFree(dx: Float, dy: Float) {
        startRect.left = when (dragHandle) {
            HANDLE_LEFT, HANDLE_TOP_LEFT, HANDLE_BOTTOM_LEFT -> startRect.left + dx
            else -> startRect.left
        }
        startRect.top = when (dragHandle) {
            HANDLE_TOP, HANDLE_TOP_LEFT, HANDLE_TOP_RIGHT -> startRect.top + dy
            else -> startRect.top
        }
        startRect.right = when (dragHandle) {
            HANDLE_RIGHT, HANDLE_TOP_RIGHT, HANDLE_BOTTOM_RIGHT -> startRect.right + dx
            else -> startRect.right
        }
        startRect.bottom = when (dragHandle) {
            HANDLE_BOTTOM, HANDLE_BOTTOM_LEFT, HANDLE_BOTTOM_RIGHT -> startRect.bottom + dy
            else -> startRect.bottom
        }
        clampRect(startRect)
        cropRect.set(startRect)
    }

    private fun dragLocked(x: Float, y: Float, locked: Float) {
        val minX = imageRect.width() * MIN_FRACTION
        val minY = imageRect.height() * MIN_FRACTION
        val minWidth = max(minX, minY * locked)
        val maxWidth = min(imageRect.width(), imageRect.height() * locked)
        val anchorX: Float
        val anchorY: Float
        val rawWidth: Float
        val rawHeight: Float
        when (dragHandle) {
            HANDLE_TOP_LEFT -> {
                anchorX = startRect.right
                anchorY = startRect.bottom
                rawWidth = abs(x.coerceIn(imageRect.left, imageRect.right) - anchorX)
                rawHeight = abs(y.coerceIn(imageRect.top, imageRect.bottom) - anchorY)
            }
            HANDLE_TOP_RIGHT -> {
                anchorX = startRect.left
                anchorY = startRect.bottom
                rawWidth = abs(x.coerceIn(imageRect.left, imageRect.right) - anchorX)
                rawHeight = abs(y.coerceIn(imageRect.top, imageRect.bottom) - anchorY)
            }
            HANDLE_BOTTOM_RIGHT -> {
                anchorX = startRect.left
                anchorY = startRect.top
                rawWidth = abs(x.coerceIn(imageRect.left, imageRect.right) - anchorX)
                rawHeight = abs(y.coerceIn(imageRect.top, imageRect.bottom) - anchorY)
            }
            HANDLE_BOTTOM_LEFT -> {
                anchorX = startRect.right
                anchorY = startRect.top
                rawWidth = abs(x.coerceIn(imageRect.left, imageRect.right) - anchorX)
                rawHeight = abs(y.coerceIn(imageRect.top, imageRect.bottom) - anchorY)
            }
            HANDLE_LEFT -> {
                anchorX = startRect.right
                anchorY = startRect.centerY()
                rawWidth = abs(x.coerceIn(imageRect.left, imageRect.right) - anchorX)
                rawHeight = rawWidth / locked
            }
            HANDLE_RIGHT -> {
                anchorX = startRect.left
                anchorY = startRect.centerY()
                rawWidth = abs(x.coerceIn(imageRect.left, imageRect.right) - anchorX)
                rawHeight = rawWidth / locked
            }
            HANDLE_TOP -> {
                anchorX = startRect.centerX()
                anchorY = startRect.bottom
                rawHeight = abs(y.coerceIn(imageRect.top, imageRect.bottom) - anchorY)
                rawWidth = rawHeight * locked
            }
            else -> {
                anchorX = startRect.centerX()
                anchorY = startRect.top
                rawHeight = abs(y.coerceIn(imageRect.top, imageRect.bottom) - anchorY)
                rawWidth = rawHeight * locked
            }
        }
        val width = min(rawWidth, maxWidth)
        val height = width / locked
        if (width < minWidth || height < minY) {
            cropRect.set(startRect)
            return
        }
        val left: Float
        val right: Float
        val top: Float
        val bottom: Float
        when (dragHandle) {
            HANDLE_TOP, HANDLE_BOTTOM -> {
                val centerX = startRect.centerX().coerceIn(imageRect.left + width / 2, imageRect.right - width / 2)
                left = centerX - width / 2
                right = centerX + width / 2
                top = if (dragHandle == HANDLE_TOP) anchorY - height else anchorY
                bottom = top + height
            }
            HANDLE_LEFT, HANDLE_RIGHT -> {
                val centerY = startRect.centerY().coerceIn(imageRect.top + height / 2, imageRect.bottom - height / 2)
                top = centerY - height / 2
                bottom = centerY + height / 2
                left = if (x >= anchorX) anchorX else anchorX - width
                right = left + width
            }
            else -> {
                left = if (x >= anchorX) anchorX else anchorX - width
                right = left + width
                top = if (y >= anchorY) anchorY else anchorY - height
                bottom = top + height
            }
        }
        cropRect.set(left, top, right, bottom)
    }

    private fun clampRect(rect: RectF) {
        val minWidth = imageRect.width() * MIN_FRACTION
        val minHeight = imageRect.height() * MIN_FRACTION
        rect.left = rect.left.coerceIn(imageRect.left, imageRect.right - minWidth)
        rect.top = rect.top.coerceIn(imageRect.top, imageRect.bottom - minHeight)
        rect.right = rect.right.coerceIn(imageRect.left + minWidth, imageRect.right)
        rect.bottom = rect.bottom.coerceIn(imageRect.top + minHeight, imageRect.bottom)
    }

    private fun handleAt(x: Float, y: Float): Int {
        val reach = dp(20f)
        val corners = listOf(
            HANDLE_TOP_LEFT to PointF(cropRect.left, cropRect.top),
            HANDLE_TOP_RIGHT to PointF(cropRect.right, cropRect.top),
            HANDLE_BOTTOM_RIGHT to PointF(cropRect.right, cropRect.bottom),
            HANDLE_BOTTOM_LEFT to PointF(cropRect.left, cropRect.bottom)
        )
        for ((handle, point) in corners) {
            if (abs(x - point.x) <= reach && abs(y - point.y) <= reach) return handle
        }
        val edges = listOf(
            HANDLE_TOP to PointF(cropRect.centerX(), cropRect.top),
            HANDLE_RIGHT to PointF(cropRect.right, cropRect.centerY()),
            HANDLE_BOTTOM to PointF(cropRect.centerX(), cropRect.bottom),
            HANDLE_LEFT to PointF(cropRect.left, cropRect.centerY())
        )
        for ((handle, point) in edges) {
            if (abs(x - point.x) <= reach && abs(y - point.y) <= reach) return handle
        }
        return if (cropRect.contains(x, y)) HANDLE_MOVE else HANDLE_NONE
    }

    override fun onDraw(canvas: Canvas) {
        if (imageRect.isEmpty) return
        val scrimPath = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRect(imageRect, Path.Direction.CW)
            addRect(cropRect, Path.Direction.CW)
        }
        canvas.drawPath(scrimPath, scrim)
        canvas.drawRect(cropRect, outline)
        val thirdWidth = cropRect.width() / 3
        val thirdHeight = cropRect.height() / 3
        canvas.drawLine(cropRect.left + thirdWidth, cropRect.top, cropRect.left + thirdWidth, cropRect.bottom, grid)
        canvas.drawLine(cropRect.left + thirdWidth * 2, cropRect.top, cropRect.left + thirdWidth * 2, cropRect.bottom, grid)
        canvas.drawLine(cropRect.left, cropRect.top + thirdHeight, cropRect.right, cropRect.top + thirdHeight, grid)
        canvas.drawLine(cropRect.left, cropRect.top + thirdHeight * 2, cropRect.right, cropRect.top + thirdHeight * 2, grid)
        val radius = dp(6f)
        for (handle in HANDLE_CORNERS + HANDLE_EDGES) {
            val point = handlePoint(handle) ?: continue
            canvas.drawCircle(point.x, point.y, radius, handleFill)
        }
    }

    private fun handlePoint(handle: Int): PointF? = when (handle) {
        HANDLE_TOP_LEFT -> PointF(cropRect.left, cropRect.top)
        HANDLE_TOP -> PointF(cropRect.centerX(), cropRect.top)
        HANDLE_TOP_RIGHT -> PointF(cropRect.right, cropRect.top)
        HANDLE_RIGHT -> PointF(cropRect.right, cropRect.centerY())
        HANDLE_BOTTOM_RIGHT -> PointF(cropRect.right, cropRect.bottom)
        HANDLE_BOTTOM -> PointF(cropRect.centerX(), cropRect.bottom)
        HANDLE_BOTTOM_LEFT -> PointF(cropRect.left, cropRect.bottom)
        HANDLE_LEFT -> PointF(cropRect.left, cropRect.centerY())
        else -> null
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val MIN_FRACTION = 0.1f
        const val HANDLE_NONE = -1
        const val HANDLE_MOVE = -2
        const val HANDLE_TOP_LEFT = 0
        const val HANDLE_TOP = 1
        const val HANDLE_TOP_RIGHT = 2
        const val HANDLE_RIGHT = 3
        const val HANDLE_BOTTOM_RIGHT = 4
        const val HANDLE_BOTTOM = 5
        const val HANDLE_BOTTOM_LEFT = 6
        const val HANDLE_LEFT = 7
        val HANDLE_CORNERS = intArrayOf(HANDLE_TOP_LEFT, HANDLE_TOP_RIGHT, HANDLE_BOTTOM_RIGHT, HANDLE_BOTTOM_LEFT)
        val HANDLE_EDGES = intArrayOf(HANDLE_TOP, HANDLE_RIGHT, HANDLE_BOTTOM, HANDLE_LEFT)
    }
}