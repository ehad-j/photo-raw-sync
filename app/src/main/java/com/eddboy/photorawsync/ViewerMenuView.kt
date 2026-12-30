package com.eddboy.photorawsync

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView

/**
 * The dropdown the viewer's three-dot button opens, with one row per [Option], hung
 * from the trailing corner of the media area over a scrim dark enough to keep the
 * open photo or video legible. The panel is measured against the free space, so long labels
 * ellipsize and more options than fit on screen scroll (RecyclerView's own drag handling)
 * instead of overflowing. A tap anywhere outside the panel closes it again.
 */
class ViewerMenuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    internal class Option(
        @get:StringRes val label: Int,
        @get:DrawableRes val icon: Int,
        val onSelect: () -> Unit
    )

    internal var onShowingChanged: (Boolean) -> Unit = {}

    init {
        isClickable = true
        // Taps that miss the panel dismiss the menu.
        setOnClickListener { close() }
    }

    internal fun open(options: List<Option>) {
        if (options.isEmpty()) return
        // The list only exists once the layout has finished inflating, so it is looked up here
        // rather than from the constructor.
        val list = requireViewById<RecyclerView>(R.id.viewer_menu_list)
        // Measure every row up front so they can all be pinned to the widest one from the
        // start. RecyclerView binds and measures rows in order, so a row bound before the
        // widest is known would otherwise be locked to its own narrower width, leaving dead
        // space to its right that taps can't select.
        val inflater = LayoutInflater.from(context)
        val size = resources.displayMetrics.widthPixels
        val rowWidth = options.maxOf { option ->
            val row = inflater.inflate(R.layout.item_viewer_menu, list, false)
            row.requireViewById<TextView>(R.id.viewer_menu_label).setText(option.label)
            row.measure(
                MeasureSpec.makeMeasureSpec(size, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(size, MeasureSpec.AT_MOST)
            )
            row.measuredWidth
        }
        list.adapter = MenuRows(options, rowWidth) { option ->
            close()
            option.onSelect()
        }
        isVisible = true
        onShowingChanged(true)
        requestLayout()
    }

    internal fun close() {
        if (!isVisible) return
        isVisible = false
        requireViewById<RecyclerView>(R.id.viewer_menu_list).adapter = null
        onShowingChanged(false)
    }

    internal fun isShowing(): Boolean = isVisible

    private class MenuRows(
        private val options: List<Option>,
        private val rowWidth: Int,
        private val onSelect: (Option) -> Unit
    ) : RecyclerView.Adapter<Row>() {
        override fun getItemCount(): Int = options.size

        override fun onCreateViewHolder(parent: ViewGroup, index: Int): Row =
            Row(LayoutInflater.from(parent.context).inflate(R.layout.item_viewer_menu, parent, false))

        override fun onBindViewHolder(holder: Row, position: Int) {
            val option = options[position]
            holder.icon.setImageResource(option.icon)
            holder.label.setText(option.label)
            // Rows are wrap_content, so a short label leaves dead space to its right
            // that the card swallows (taps there do nothing). Pinning every row to the
            // width measured for the widest option up front makes the whole row the
            // tap target. RecyclerView caps anything wider than the panel, where
            // labels ellipsize.
            holder.itemView.layoutParams.width = rowWidth
            holder.itemView.setOnClickListener { onSelect(option) }
        }
    }

    private class Row(view: View) : RecyclerView.ViewHolder(view) {
        val icon: AppCompatImageView = view.requireViewById(R.id.viewer_menu_icon)
        val label: TextView = view.requireViewById(R.id.viewer_menu_label)
    }
}
