package com.eddboy.photorawsync

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class ViewerFilmstrip @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : RecyclerView(context, attrs) {
    private val stripLayout = LinearLayoutManager(context, HORIZONTAL, false)

    init {
        layoutManager = stripLayout
        itemAnimator = null
    }

    fun bind(
        items: List<GalleryItem>,
        images: GalleryImages,
        scope: CoroutineScope,
        onItemSelected: (Int) -> Unit
    ) {
        adapter = FilmstripAdapter(items, images, scope, onItemSelected)
    }

    fun showPage(position: Int) {
        val filmstrip = adapter as? FilmstripAdapter ?: return
        if (!filmstrip.select(position)) return

        val thumbnailSpan = resources.getDimensionPixelSize(R.dimen.viewer_thumbnail_edge) +
            2 * resources.getDimensionPixelSize(R.dimen.viewer_thumbnail_gutter)
        val availableWidth = width - paddingStart - paddingEnd
        if (availableWidth >= thumbnailSpan && filmstrip.itemCount.toLong() * thumbnailSpan > availableWidth) {
            stripLayout.scrollToPositionWithOffset(position, (availableWidth - thumbnailSpan) / 2)
        } else {
            scrollToPosition(position)
        }
    }

    private class FilmstripAdapter(
        private val items: List<GalleryItem>,
        private val images: GalleryImages,
        private val scope: CoroutineScope,
        private val onItemSelected: (Int) -> Unit
    ) : Adapter<Thumbnail>() {
        private var selectedPosition = NO_POSITION

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Thumbnail {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_viewer_thumbnail, parent, false)
            return Thumbnail(view).also { holder ->
                view.setOnClickListener {
                    val position = holder.bindingAdapterPosition
                    if (position != NO_POSITION) onItemSelected(position)
                }
            }
        }

        override fun onBindViewHolder(holder: Thumbnail, position: Int) {
            val media = items[position].primary
            holder.itemView.isSelected = position == selectedPosition
            holder.itemView.contentDescription = if (media.isVideo) {
                holder.itemView.context.getString(R.string.viewer_filmstrip_video, media.name)
            } else {
                media.name
            }
            holder.play.isVisible = media.isVideo
            holder.load?.cancel()
            holder.image.scaleType = ImageView.ScaleType.CENTER
            holder.image.setImageResource(R.drawable.ic_photo_placeholder)
            holder.load = scope.launch {
                val bitmap = images.thumbnail(media, GalleryThumbnailSize.COMPACT) ?: return@launch
                holder.image.scaleType = ImageView.ScaleType.CENTER_CROP
                holder.image.setImageBitmap(bitmap)
            }
        }

        override fun onBindViewHolder(holder: Thumbnail, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) {
                onBindViewHolder(holder, position)
            } else {
                holder.itemView.isSelected = position == selectedPosition
            }
        }

        override fun onViewRecycled(holder: Thumbnail) {
            holder.load?.cancel()
            holder.load = null
            holder.image.setImageDrawable(null)
            super.onViewRecycled(holder)
        }

        fun select(position: Int): Boolean {
            if (position == selectedPosition) return false
            val previous = selectedPosition
            selectedPosition = position
            if (previous != NO_POSITION) notifyItemChanged(previous, SelectionChanged)
            notifyItemChanged(position, SelectionChanged)
            return true
        }

        private data object SelectionChanged
    }

    private class Thumbnail(view: View) : ViewHolder(view) {
        val image: ImageView = view.requireViewById(R.id.viewer_thumbnail)
        val play: View = view.requireViewById(R.id.viewer_thumbnail_play)
        var load: Job? = null
    }
}
