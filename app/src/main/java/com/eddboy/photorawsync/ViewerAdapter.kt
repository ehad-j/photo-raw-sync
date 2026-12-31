package com.eddboy.photorawsync

import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class LoadedMediaSize(val uri: Uri, val size: Size)

internal class ViewerAdapter(
    private val items: List<GalleryItem>,
    private val images: GalleryImages,
    private val scope: CoroutineScope,
    private val prefersRaw: () -> Boolean,
    private val highQualityPosition: () -> Int,
    private val onHighQualityUnavailable: (Int) -> Unit,
    private val onMediaTap: () -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val attachedVideoPages = mutableSetOf<ViewerVideoPage>()
    private val attachedPhotoPages = mutableSetOf<PhotoPage>()
    private val displayedSize = MutableStateFlow<LoadedMediaSize?>(null)
    val loadedSize = displayedSize.asStateFlow()
    private var selectedPosition = RecyclerView.NO_POSITION
    private var playbackEnabled = false
    private var playingPage: ViewerVideoPage? = null
    private var videoState = VideoPlaybackState()

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int =
        if (items[position].primary.isVideo) VIDEO else PHOTO

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIDEO) {
            ViewerVideoPage(
                inflater.inflate(R.layout.item_viewer_video, parent, false), onMediaTap, ::publishLoadedSize
            )
        } else {
            PhotoPage(inflater.inflate(R.layout.item_viewer_photo, parent, false)).apply {
                image.setOnClickListener { onMediaTap() }
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is PhotoPage -> bindPhoto(holder, position)
            is ViewerVideoPage -> {
                val uri = items[position].primary.uri
                if (holder.uri != uri) {
                    if (holder === playingPage) releaseActiveVideo()
                    holder.uri = uri
                    if (holder in attachedVideoPages) updateVideo()
                }
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (holder is PhotoPage && PhotoReplaced in payloads) {
            bindPhoto(holder, position, reload = true)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    data object PhotoReplaced

    private fun bindPhoto(holder: PhotoPage, position: Int, reload: Boolean = false) {
        val photo = items[position].variant(prefersRaw())
        val highQuality = position == highQualityPosition()
        val samePhoto = !reload && holder.photo == photo
        if (samePhoto && holder.highQuality == highQuality) return

        holder.load?.cancel()
        holder.photo = photo
        holder.highQuality = highQuality
        holder.image.contentDescription = photo.name
        if (!samePhoto) {
            holder.preview = null
            displayPhoto(holder, null)
        }

        holder.message.isVisible = false
        if (!highQuality) {
            // Swap back immediately and release the full-size bitmap when leaving HQ.
            displayPhoto(holder, holder.preview, preserveZoom = samePhoto)
            if (holder.preview != null) {
                holder.loading.isVisible = false
                return
            }
        }

        holder.loading.isVisible = true
        holder.load = scope.launch {
            val bitmap = if (highQuality) images.fullResolution(photo) else images.preview(photo)
            if (highQuality && position != highQualityPosition()) return@launch
            if (highQuality && bitmap == null) {
                onHighQualityUnavailable(position)
                return@launch
            }

            if (!highQuality) holder.preview = bitmap
            holder.loading.isVisible = false
            holder.message.isVisible = bitmap == null
            displayPhoto(holder, bitmap, preserveZoom = samePhoto)
        }
    }

    private fun displayPhoto(holder: PhotoPage, bitmap: Bitmap?, preserveZoom: Boolean = false) {
        holder.image.showBitmap(bitmap, preserveZoom = preserveZoom)
        holder.loadedSize = bitmap?.let { Size(it.width, it.height) }
        publishLoadedSize()
    }

    private fun publishLoadedSize() {
        val item = items.getOrNull(selectedPosition)
        val file = item?.variant(prefersRaw())
        val dimensions = if (file?.isVideo == true) {
            playingPage?.takeIf { it.uri == file.uri }?.loadedSize
        } else {
            attachedPhotoPages.firstOrNull { it.photo?.uri == file?.uri }?.loadedSize
        }
        displayedSize.value = if (file != null && dimensions != null) LoadedMediaSize(file.uri, dimensions) else null
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is ViewerVideoPage) {
            attachedVideoPages.add(holder)
            updateVideo()
        } else if (holder is PhotoPage) {
            attachedPhotoPages.add(holder)
            publishLoadedSize()
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is ViewerVideoPage) {
            attachedVideoPages.remove(holder)
            updateVideo()
        } else if (holder is PhotoPage) {
            attachedPhotoPages.remove(holder)
            publishLoadedSize()
        }
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is PhotoPage -> {
                holder.load?.cancel()
                holder.load = null
                holder.photo = null
                holder.preview = null
                attachedPhotoPages.remove(holder)
                displayPhoto(holder, null)
            }
            is ViewerVideoPage -> {
                attachedVideoPages.remove(holder)
                updateVideo()
                holder.uri = null
            }
        }
        super.onViewRecycled(holder)
    }

    fun selectPage(position: Int, restoredVideo: VideoPlaybackState = VideoPlaybackState()) {
        if (position == selectedPosition) return
        releaseActiveVideo()
        selectedPosition = position
        videoState = restoredVideo
        updateVideo()
    }

    fun setPlaybackEnabled(enabled: Boolean) {
        playbackEnabled = enabled
        updateVideo()
    }

    fun currentVideoState(): VideoPlaybackState = playingPage?.playbackState() ?: videoState

    private fun updateVideo() {
        val item = items.getOrNull(selectedPosition)?.primary
        val target = if (playbackEnabled && item?.isVideo == true) {
            attachedVideoPages.firstOrNull { it.uri == item.uri }
        } else {
            null
        }
        if (target !== playingPage) {
            releaseActiveVideo()
            playingPage = target
            target?.start(videoState)
        }
        publishLoadedSize()
    }

    private fun releaseActiveVideo() {
        playingPage?.let { page ->
            videoState = page.playbackState() ?: videoState
            page.release()
        }
        playingPage = null
    }

    private class PhotoPage(view: View) : RecyclerView.ViewHolder(view) {
        val image: ZoomablePhotoView = view.requireViewById(R.id.viewer_image)
        val loading: View = view.requireViewById(R.id.viewer_image_loading)
        val message: View = view.requireViewById(R.id.viewer_preview_message)
        var load: Job? = null
        var photo: MediaDocument? = null
        var preview: Bitmap? = null
        var loadedSize: Size? = null
        var highQuality = false
    }

    companion object {
        private const val PHOTO = 0
        private const val VIDEO = 1
    }
}
