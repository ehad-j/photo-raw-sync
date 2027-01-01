package com.eddboy.photorawsync

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import com.google.android.material.slider.Slider

/** Reports the final value after Material Slider has handled the release. */
internal class JpegAdjustmentSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : Slider(context, attrs) {
    var isTouchAdjusting: Boolean = false
        private set

    var onAdjustmentFinished: ((cancelled: Boolean) -> Unit)? = null

    // Material Slider handles accessibility actions for its virtual thumb.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) isTouchAdjusting = isEnabled
        val handled = super.onTouchEvent(event)
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            val wasAdjusting = isTouchAdjusting
            isTouchAdjusting = false
            if (wasAdjusting) onAdjustmentFinished?.invoke(action == MotionEvent.ACTION_CANCEL)
        } else if (action == MotionEvent.ACTION_DOWN && !handled) {
            isTouchAdjusting = false
        }
        return handled
    }
}
