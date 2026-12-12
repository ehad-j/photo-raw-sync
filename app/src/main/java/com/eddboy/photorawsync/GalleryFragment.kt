package com.eddboy.photorawsync

import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.Locale

class GalleryFragment : Fragment(R.layout.screen_gallery) {
    private var viewScope: CoroutineScope? = null
    private var refresh: Job? = null
    private var images: GalleryImages? = null
    private var adapter: ThumbnailAdapter? = null
    private var listedFolder: SelectedFolder? = null
    private var loadedItems: List<GalleryItem>? = null
    private var activeFilter = GalleryFilter.ALL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeFilter = GalleryFilter.fromName(savedInstanceState?.getString(SELECTED_FILTER))
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val host = requireActivity() as MainActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val galleryImages = GalleryImages(requireContext().applicationContext)
        val grid = view.requireViewById<RecyclerView>(R.id.gallery_grid)
        val layout = GridLayoutManager(requireContext(), 1)
        val thumbnails = ThumbnailAdapter(scope, galleryImages) { item ->
            listedFolder?.let { folder ->
                val intent = if (item.primary.isVideo) {
                    VideoViewerActivity.intent(host, item.primary)
                } else {
                    ImageViewerActivity.intent(host, folder.uri, item.primary.uri, activeFilter)
                }
                startActivity(intent)
            }
        }
        viewScope = scope
        images = galleryImages
        adapter = thumbnails
        grid.layoutManager = layout
        grid.adapter = thumbnails
        bindFilters(view.requireViewById(R.id.gallery_filters), grid)
        grid.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                val space = right - left - grid.paddingLeft - grid.paddingRight
                val columnWidth = resources.getDimensionPixelSize(R.dimen.gallery_column_width)
                layout.spanCount = (space / columnWidth).coerceAtLeast(1)
            }
        }
        view.requireViewById<Button>(R.id.gallery_choose_folder).setOnClickListener {
            host.chooseGalleryFolder()
        }
    }

    private fun bindFilters(row: LinearLayout, grid: RecyclerView) {
        val buttons = GalleryFilter.entries.associateWith { filter ->
            (layoutInflater.inflate(R.layout.item_gallery_filter, row, false) as MaterialButton).apply {
                setText(filter.label)
                isChecked = filter == activeFilter
                row.addView(this)
            }
        }

        buttons.forEach { (filter, button) ->
            button.setOnClickListener {
                if (filter != activeFilter) {
                    buttons.getValue(activeFilter).isChecked = false
                    activeFilter = filter
                    button.isChecked = true
                    renderItems()
                    grid.scrollToPosition(0)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SELECTED_FILTER, activeFilter.name)
    }

    override fun onResume() {
        super.onResume()
        val model = ViewModelProvider(requireActivity())[SyncViewModel::class.java]
        refresh = viewScope?.launch {
            model.state.map { it.phone to it.syncing }.distinctUntilChanged().collectLatest { (folder, _) ->
                showFolder(folder)
            }
        }
    }

    override fun onPause() {
        refresh?.cancel()
        refresh = null
        super.onPause()
    }

    override fun onDestroyView() {
        view?.findViewById<RecyclerView>(R.id.gallery_grid)?.adapter = null
        viewScope?.cancel()
        viewScope = null
        adapter = null
        images = null
        listedFolder = null
        loadedItems = null
        super.onDestroyView()
    }

    private suspend fun showFolder(folder: SelectedFolder?) {
        val view = requireView()
        val title = view.requireViewById<TextView>(R.id.gallery_folder)
        title.isVisible = folder != null
        title.text = folder?.name

        if (folder != listedFolder) {
            listedFolder = null
            loadedItems = null
            renderItems()
        }
        if (folder == null) {
            showStatus(R.string.gallery_choose_folder, offerPicker = true)
            return
        }

        if (loadedItems == null) showStatus(loading = true)
        val items = try {
            requireNotNull(images).list(folder.uri)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        listedFolder = folder.takeIf { items != null }
        loadedItems = items
        renderItems()
        if (items == null) showStatus(R.string.gallery_folder_unavailable, offerPicker = true)
    }

    private fun renderItems() {
        val items = loadedItems?.let(activeFilter::applyTo)
        requireNotNull(adapter).submitList(items.orEmpty())
        requireView().requireViewById<RecyclerView>(R.id.gallery_grid).isVisible = !items.isNullOrEmpty()
        if (items != null) showStatus(if (items.isEmpty()) activeFilter.emptyMessage else null)
    }

    private fun showStatus(message: Int? = null, loading: Boolean = false, offerPicker: Boolean = false) {
        val view = requireView()
        view.requireViewById<View>(R.id.gallery_status).isVisible = message != null || loading
        view.requireViewById<View>(R.id.gallery_loading).isVisible = loading
        view.requireViewById<View>(R.id.gallery_choose_folder).isVisible = offerPicker
        view.requireViewById<TextView>(R.id.gallery_message).apply {
            isVisible = message != null
            if (message != null) setText(message)
        }
    }

    companion object {
        private const val SELECTED_FILTER = "selected_gallery_filter"
    }
}

class GalleryThumbnailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val edge = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(edge, MeasureSpec.EXACTLY))
    }
}

private class ThumbnailAdapter(
    private val scope: CoroutineScope,
    private val images: GalleryImages,
    private val open: (GalleryItem) -> Unit
) : ListAdapter<GalleryItem, ThumbnailAdapter.Tile>(ItemDiff) {
    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tile =
        Tile(LayoutInflater.from(parent.context).inflate(R.layout.item_gallery_photo, parent, false))

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val photo = getItem(position)
        holder.load?.cancel()
        val context = holder.itemView.context
        val format = formatLabel(context, photo)
        holder.format.text = format
        holder.play.isVisible = photo.primary.isVideo
        val description = if (photo.primary.isVideo) {
            R.string.gallery_video_description
        } else {
            R.string.gallery_thumbnail_description
        }
        holder.itemView.contentDescription = context.getString(description, photo.primary.name, format)
        holder.image.scaleType = ImageView.ScaleType.CENTER
        holder.image.setImageResource(R.drawable.ic_photo_placeholder)
        holder.itemView.setOnClickListener { open(photo) }
        holder.load = scope.launch {
            val bitmap = images.thumbnail(photo.primary) ?: return@launch
            holder.image.scaleType = ImageView.ScaleType.CENTER_CROP
            holder.image.setImageBitmap(bitmap)
        }
    }

    override fun onViewRecycled(holder: Tile) {
        holder.load?.cancel()
        holder.load = null
        holder.image.setImageDrawable(null)
        holder.itemView.setOnClickListener(null)
        super.onViewRecycled(holder)
    }

    private fun formatLabel(context: Context, photo: GalleryItem): String = when {
        photo.rawAlternative != null -> context.getString(R.string.gallery_format_pair)
        photo.primary.isRaw -> context.getString(R.string.viewer_raw)
        photo.primary.isJpeg || photo.primary.mime == "image/jpeg" -> context.getString(R.string.viewer_jpeg)
        else -> photo.primary.name.substringAfterLast('.', "")
            .ifBlank { photo.primary.mime.substringAfter("image/", "") }
            .uppercase(Locale.ROOT)
            .ifBlank { context.getString(R.string.gallery_format_image) }
    }

    class Tile(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.requireViewById(R.id.gallery_thumbnail)
        val play: View = view.requireViewById(R.id.gallery_video_play)
        val format: TextView = view.requireViewById(R.id.gallery_format)
        var load: Job? = null
    }

    private object ItemDiff : DiffUtil.ItemCallback<GalleryItem>() {
        override fun areItemsTheSame(oldItem: GalleryItem, newItem: GalleryItem): Boolean =
            oldItem.primary.uri == newItem.primary.uri

        override fun areContentsTheSame(oldItem: GalleryItem, newItem: GalleryItem): Boolean =
            oldItem == newItem
    }
}
