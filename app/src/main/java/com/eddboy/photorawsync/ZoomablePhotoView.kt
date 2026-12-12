package com.eddboy.photorawsync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.ViewCompat
import kotlin.math.abs

class ZoomablePhotoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {
    private val photoMatrix = Matrix()
    private var fitScale = 1f
    private var zoom = 1f
    private var leftEdge = 0f
    private var topEdge = 0f

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var pointerId = MotionEvent.INVALID_POINTER_ID
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var hadMultiplePointers = false

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            changeZoom(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onDoubleTap(event: MotionEvent): Boolean {
            changeZoom(if (zoom > 1f) 1f else 2.5f, event.x, event.y)
            return true
        }

        override fun onSingleTapConfirmed(event: MotionEvent): Boolean = performClick()
    })

    init {
        scaleType = ScaleType.MATRIX
        ViewCompat.addAccessibilityAction(this, context.getString(R.string.viewer_zoom_in)) { _, _ ->
            changeZoom(zoom * 1.5f, width / 2f, height / 2f)
        }
        ViewCompat.addAccessibilityAction(this, context.getString(R.string.viewer_zoom_out)) { _, _ ->
            changeZoom(zoom / 1.5f, width / 2f, height / 2f)
        }
    }

    internal fun showBitmap(bitmap: Bitmap?, preserveZoom: Boolean = false) {
        val previous = drawable
        if (!preserveZoom || previous == null || bitmap == null || width == 0 || height == 0) {
            setImageBitmap(bitmap)
            zoom = 1f
            fitPhoto(width, height)
            return
        }

        val oldScale = fitScale * zoom
        val centerX = (width / 2f - leftEdge) / (previous.intrinsicWidth * oldScale)
        val centerY = (height / 2f - topEdge) / (previous.intrinsicHeight * oldScale)
        setImageBitmap(bitmap)
        val photo = requireNotNull(drawable)
        fitScale = minOf(width.toFloat() / photo.intrinsicWidth, height.toFloat() / photo.intrinsicHeight)
        leftEdge = width / 2f - centerX * photo.intrinsicWidth * fitScale * zoom
        topEdge = height / 2f - centerY * photo.intrinsicHeight * fitScale * zoom
        applyMatrix()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        fitPhoto(oldWidth, oldHeight)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                trackPointer(event, 0)
                hadMultiplePointers = false
                // At fit size the pager can start tracking a one-finger swipe immediately.
                if (zoom > 1f) parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                hadMultiplePointers = true
                parent.requestDisallowInterceptTouchEvent(true)
            }
        }
        pinch.onTouchEvent(event)
        taps.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1 && !pinch.isInProgress) panOrPage(event)
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId || event.pointerCount == 2) {
                    trackPointer(event, if (event.actionIndex == 0) 1 else 0)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pointerId = MotionEvent.INVALID_POINTER_ID
                parent.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun trackPointer(event: MotionEvent, index: Int) {
        pointerId = event.getPointerId(index)
        startX = event.getX(index)
        startY = event.getY(index)
        lastX = startX
        lastY = startY
        dragging = false
    }

    private fun panOrPage(event: MotionEvent) {
        val index = event.findPointerIndex(pointerId)
        if (index < 0) return
        val x = event.getX(index)
        val y = event.getY(index)
        val distanceX = abs(x - startX)
        val distanceY = abs(y - startY)
        if (!dragging && maxOf(distanceX, distanceY) <= touchSlop) return
        dragging = true

        val deltaX = x - lastX
        val deltaY = y - lastY
        lastX = x
        lastY = y
        val drawnWidth = drawable.intrinsicWidth * fitScale * zoom
        val canPan = if (deltaX < 0) leftEdge + drawnWidth > width + 1f else leftEdge < -1f
        if (!hadMultiplePointers && distanceX > distanceY && deltaX != 0f && !canPan) {
            // At the edge of a photo, let ViewPager2 handle the swipe.
            parent.requestDisallowInterceptTouchEvent(false)
        } else if (zoom > 1f) {
            leftEdge += deltaX
            topEdge += deltaY
            applyMatrix()
        }
    }

    private fun fitPhoto(oldWidth: Int, oldHeight: Int) {
        val photo = drawable ?: return
        if (width == 0 || height == 0) return
        val previousFit = fitScale
        fitScale = minOf(width.toFloat() / photo.intrinsicWidth, height.toFloat() / photo.intrinsicHeight)
        val ratio = fitScale / previousFit
        // Preserve the centered part of a zoomed photo when controls change the viewport.
        leftEdge = width / 2f - (oldWidth / 2f - leftEdge) * ratio
        topEdge = height / 2f - (oldHeight / 2f - topEdge) * ratio
        applyMatrix()
    }

    private fun changeZoom(value: Float, focusX: Float, focusY: Float): Boolean {
        if (drawable == null || width == 0 || height == 0) return false
        val newZoom = value.coerceIn(1f, 4f)
        if (newZoom == zoom) return false
        val ratio = newZoom / zoom
        leftEdge = focusX - (focusX - leftEdge) * ratio
        topEdge = focusY - (focusY - topEdge) * ratio
        zoom = newZoom
        applyMatrix()
        return true
    }

    private fun applyMatrix() {
        val photo = drawable ?: return
        val scale = fitScale * zoom
        leftEdge = constrain(leftEdge, width, photo.intrinsicWidth * scale)
        topEdge = constrain(topEdge, height, photo.intrinsicHeight * scale)
        photoMatrix.setScale(scale, scale)
        photoMatrix.postTranslate(leftEdge, topEdge)
        imageMatrix = photoMatrix
    }

    private fun constrain(edge: Float, viewport: Int, content: Float): Float =
        if (content <= viewport) (viewport - content) / 2f else edge.coerceIn(viewport - content, 0f)
}
