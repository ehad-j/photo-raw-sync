package com.eddboy.photorawsync

import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.imageview.ShapeableImageView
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

class GalleryFragment : Fragment(R.layout.screen_gallery) {
    private var viewScope: CoroutineScope? = null
    private var refresh: Job? = null
    private var images: GalleryImages? = null
    private var adapter: ThumbnailAdapter? = null
    private var listedFolder: SelectedFolder? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val host = requireActivity() as MainActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val galleryImages = GalleryImages(requireContext().applicationContext)
        val grid = view.requireViewById<RecyclerView>(R.id.gallery_grid)
        val layout = GridLayoutManager(requireContext(), 1)
        val thumbnails = ThumbnailAdapter(scope, galleryImages) { photo ->
            listedFolder?.let { startActivity(ImageViewerActivity.intent(host, it.uri, photo.primary.uri)) }
        }
        viewScope = scope
        images = galleryImages
        adapter = thumbnails
        grid.layoutManager = layout
        grid.adapter = thumbnails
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
        super.onDestroyView()
    }

    private suspend fun showFolder(folder: SelectedFolder?) {
        val view = requireView()
        val title = view.requireViewById<TextView>(R.id.gallery_folder)
        val grid = view.requireViewById<RecyclerView>(R.id.gallery_grid)
        val thumbnails = requireNotNull(adapter)
        title.isVisible = folder != null
        title.text = folder?.name

        if (folder != listedFolder) {
            listedFolder = null
            thumbnails.submitList(emptyList())
            grid.isVisible = false
        }
        if (folder == null) {
            showStatus(R.string.gallery_choose_folder, offerPicker = true)
            return
        }

        if (!grid.isVisible) showStatus(loading = true)
        val photos = try {
            requireNotNull(images).list(folder.uri)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        listedFolder = folder.takeIf { photos != null }
        thumbnails.submitList(photos.orEmpty())
        grid.isVisible = !photos.isNullOrEmpty()
        when {
            photos == null -> showStatus(R.string.gallery_folder_unavailable, offerPicker = true)
            photos.isEmpty() -> showStatus(R.string.gallery_empty)
            else -> showStatus()
        }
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
}

class GalleryThumbnailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ShapeableImageView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val edge = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(edge, MeasureSpec.EXACTLY))
    }
}

private class ThumbnailAdapter(
    private val scope: CoroutineScope,
    private val images: GalleryImages,
    private val open: (GalleryPhoto) -> Unit
) : ListAdapter<GalleryPhoto, ThumbnailAdapter.Tile>(PhotoDiff) {
    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tile =
        Tile(LayoutInflater.from(parent.context).inflate(R.layout.item_gallery_photo, parent, false) as ImageView)

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val photo = getItem(position)
        holder.load?.cancel()
        holder.image.contentDescription = photo.primary.name
        holder.image.scaleType = ImageView.ScaleType.CENTER
        holder.image.setImageResource(R.drawable.ic_photo_placeholder)
        holder.image.setOnClickListener { open(photo) }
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
        holder.image.setOnClickListener(null)
        super.onViewRecycled(holder)
    }

    class Tile(val image: ImageView) : RecyclerView.ViewHolder(image) {
        var load: Job? = null
    }

    private object PhotoDiff : DiffUtil.ItemCallback<GalleryPhoto>() {
        override fun areItemsTheSame(oldItem: GalleryPhoto, newItem: GalleryPhoto): Boolean =
            oldItem.primary.uri == newItem.primary.uri

        override fun areContentsTheSame(oldItem: GalleryPhoto, newItem: GalleryPhoto): Boolean =
            oldItem == newItem
    }
}
