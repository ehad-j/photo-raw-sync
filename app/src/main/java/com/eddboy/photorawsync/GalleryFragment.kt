package com.eddboy.photorawsync

import android.content.Context
import android.content.res.ColorStateList
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
    private var movingItems = false
    private var triedEarlierMoves = false
    private var deletingRejected = false
    private var selectingRejected = false
    private val selectedRejected = mutableSetOf<Uri>()
    private var deleteConfirmation: AlertDialog? = null
    private var selectionBack: OnBackPressedCallback? = null
    private var selection = GallerySelection()
    private var folderButtons: Map<GalleryFolder, MaterialButton>? = null
    private var updateRatingButton: (() -> Unit)? = null
    private var unratedButton: MaterialButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selection = GallerySelection(
            GalleryFilter.fromName(savedInstanceState?.getString(SELECTED_FILTER)),
            RatingFilter.fromName(savedInstanceState?.getString(SELECTED_RATING_FILTER))
        ).withFolder(
            GalleryFolder.fromName(
                savedInstanceState?.getString(CULLING_FOLDER),
                if (savedInstanceState?.getBoolean(REJECTED_ONLY) == true) GalleryFolder.REJECTED else GalleryFolder.ACTIVE
            )
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val host = requireActivity() as MainActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val galleryImages = GalleryImages(requireContext().applicationContext)
        val grid = view.requireViewById<RecyclerView>(R.id.gallery_grid)
        val layout = GridLayoutManager(requireContext(), 1)
        val thumbnails = ThumbnailAdapter(
            scope, galleryImages, GalleryThumbnailSize.forGrid(resources), startSelection = ::selectRejectedItem
        ) { item ->
            when {
                movingItems || deletingRejected -> Unit
                selectingRejected -> {
                    if (item.archived) {
                        val uri = item.primary.uri
                        if (!selectedRejected.add(uri)) selectedRejected.remove(uri)
                        renderItems()
                    }
                }
                else -> listedFolder?.let { folder ->
                    startActivity(ImageViewerActivity.intent(host, folder.uri, item.primary.uri, selection))
                }
            }
        }
        viewScope = scope
        images = galleryImages
        adapter = thumbnails
        grid.layoutManager = layout
        grid.adapter = thumbnails
        bindFilters(view.requireViewById(R.id.gallery_filters), grid)
        view.requireViewById<View>(R.id.gallery_delete_all_rejected).setOnClickListener {
            confirmDeleteRejected(allShown = true)
        }
        view.requireViewById<View>(R.id.gallery_select_all_rejected).setOnClickListener { toggleAllRejected() }
        view.requireViewById<View>(R.id.gallery_cancel_delete_selection).setOnClickListener { cancelDeleteSelection() }
        view.requireViewById<View>(R.id.gallery_delete_rejected).setOnClickListener { confirmDeleteRejected() }
        selectionBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = cancelDeleteSelection()
        }.also { host.onBackPressedDispatcher.addCallback(viewLifecycleOwner, it) }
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
                isChecked = filter == selection.media
                row.addView(this)
            }
        }

        buttons.forEach { (filter, button) ->
            button.setOnClickListener {
                if (filter != selection.media) {
                    buttons.getValue(selection.media).isChecked = false
                    selection = selection.copy(media = filter)
                    button.isChecked = true
                    renderItems()
                    grid.scrollToPosition(0)
                }
            }
        }
        updateRatingButton = bindRatingFilter(row, grid)
        folderButtons = listOf(GalleryFolder.SELECTED, GalleryFolder.REJECTED).associateWith { folder ->
            (layoutInflater.inflate(R.layout.item_gallery_filter, row, false) as MaterialButton).apply {
                val selected = folder == GalleryFolder.SELECTED
                id = if (selected) R.id.gallery_selected_filter else R.id.gallery_rejected_filter
                setText(if (selected) R.string.cull_selected else R.string.cull_rejected)
                isChecked = selection.folder == folder
                row.addView(this)
            }
        }
        folderButtons?.forEach { (folder, button) ->
            button.setOnClickListener {
                val target = if (selection.folder == folder) GalleryFolder.ACTIVE else folder
                selection = selection.withFolder(target)
                if (!selection.rejectedOnly) resetDeleteSelection()
                triedEarlierMoves = false
                syncFilterButtons()
                renderItems()
                moveEarlierCulling()
                grid.scrollToPosition(0)
            }
        }
        unratedButton = (layoutInflater.inflate(R.layout.item_gallery_filter, row, false) as MaterialButton)
            .apply {
                id = R.id.gallery_unrated_filter
                setText(R.string.gallery_unrated)
                row.addView(this)
            }
        unratedButton?.setOnClickListener {
            val target = if (selection.rating == RatingFilter.UNRATED) RatingFilter.ALL else RatingFilter.UNRATED
            selection = selection.copy(rating = target, folder = GalleryFolder.ACTIVE)
            if (!selection.rejectedOnly) resetDeleteSelection()
            syncFilterButtons()
            renderItems()
            grid.scrollToPosition(0)
        }
        syncFilterButtons()
    }

    private fun syncFilterButtons() {
        folderButtons?.forEach { (folder, button) -> button.isChecked = selection.folder == folder }
        updateRatingButton?.invoke()
        unratedButton?.isChecked = selection.rating == RatingFilter.UNRATED
    }

    private fun syncFolderButtonLabels() {
        val items = loadedItems
        folderButtons?.forEach { (folder, button) ->
            val label = if (folder == GalleryFolder.SELECTED) R.string.cull_selected else R.string.cull_rejected
            val countLabel =
                if (folder == GalleryFolder.SELECTED) R.string.cull_selected_count else R.string.cull_rejected_count
            button.text = if (items == null) {
                getString(label)
            } else {
                getString(countLabel, items.count { it.filedIn(folder) })
            }
        }
    }

    private fun bindRatingFilter(row: LinearLayout, grid: RecyclerView): () -> Unit {
        val button = layoutInflater.inflate(R.layout.item_gallery_filter, row, false) as MaterialButton
        button.id = R.id.gallery_rating_filter
        button.setIconResource(R.drawable.ic_rating_star)
        button.iconSize = resources.getDimensionPixelSize(R.dimen.rating_filter_icon)
        val updateButton = {
            val rated = selection.rating != RatingFilter.ALL && selection.rating != RatingFilter.UNRATED
            button.isChecked = rated
            button.text = if (rated) {
                getString(R.string.rating_filter_selected, selection.rating.label(button.context))
            } else {
                getText(R.string.rating_filter)
            }
        }
        updateButton()
        button.setOnClickListener {
            val popup = PopupMenu(button.context, button)
            // Unrated is its own toggle button now, so it stays out of the popup.
            for (filter in RatingFilter.entries.filter { it != RatingFilter.UNRATED }) {
                popup.menu.add(Menu.NONE, filter.ordinal, filter.ordinal, filter.label(button.context))
                    .isChecked = filter == selection.rating
            }
            popup.menu.setGroupCheckable(Menu.NONE, true, true)
            popup.setOnMenuItemClickListener { item ->
                val filter = RatingFilter.entries[item.itemId]
                if (filter != selection.rating) {
                    selection = selection.copy(rating = filter)
                    syncFilterButtons()
                    renderItems()
                    grid.scrollToPosition(0)
                }
                true
            }
            popup.show()
        }
        row.addView(button)
        return updateButton
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SELECTED_FILTER, selection.media.name)
        outState.putString(SELECTED_RATING_FILTER, selection.rating.name)
        outState.putString(CULLING_FOLDER, selection.folder.name)
    }

    override fun onResume() {
        super.onResume()
        val model = ViewModelProvider(requireActivity())[SyncViewModel::class.java]
        refresh = viewScope?.launch {
            model.state.map { it.phone to it.syncing }.distinctUntilChanged()
                .combine(destinationFileChanges) { folders, _ -> folders }
                .collectLatest { (folder, _) -> showFolder(folder) }
        }
    }

    override fun onPause() {
        refresh?.cancel()
        refresh = null
        super.onPause()
    }

    override fun onDestroyView() {
        deleteConfirmation?.dismiss()
        deleteConfirmation = null
        selectionBack = null
        view?.findViewById<RecyclerView>(R.id.gallery_grid)?.adapter = null
        viewScope?.cancel()
        viewScope = null
        adapter = null
        images = null
        listedFolder = null
        loadedItems = null
        folderButtons = null
        updateRatingButton = null
        unratedButton = null
        super.onDestroyView()
    }

    private suspend fun showFolder(folder: SelectedFolder?) {
        val view = requireView()
        val title = view.requireViewById<TextView>(R.id.gallery_folder)
        title.isVisible = folder != null
        title.text = folder?.name

        if (folder != listedFolder) {
            triedEarlierMoves = false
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

        if (items == null) {
            listedFolder = null
            loadedItems = null
            renderItems()
            showStatus(R.string.gallery_folder_unavailable)
            return
        }

        listedFolder = folder
        val ratings = GalleryRatings.get(requireContext())
        coroutineScope {
            launch {
                try {
                    ratings.reconcile(folder.uri, items)
                } catch (_: SQLiteException) {
                    // Known ratings can still display when rename recovery fails.
                }
            }
            ratings.changes.collectLatest {
                loadedItems = try {
                    ratings.applyTo(folder.uri, items)
                } catch (_: SQLiteException) {
                    items
                }
                renderItems()
                moveEarlierCulling()
            }
        }
    }

    private fun moveEarlierCulling() {
        val folder = listedFolder ?: return
        val target = selection.folder
        if (target == GalleryFolder.ACTIVE || triedEarlierMoves || movingItems || selectingRejected || deletingRejected) {
            return
        }
        val items = loadedItems.orEmpty().filter { it.cullingFolder == target && !it.filedIn(target) }
        if (items.isEmpty()) return

        triedEarlierMoves = true
        val mover = GalleryMoves(requireContext().applicationContext)
        viewScope?.launch {
            movingItems = true
            renderItems()
            try {
                val result = mover.movePending(folder.uri, items, target)
                if (result.failed > 0) {
                    Snackbar.make(
                        requireView(), result.explanation ?: R.string.cull_move_failed, Snackbar.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val reason = (e as? GalleryMoveException)?.explanation ?: R.string.cull_move_failed
                Snackbar.make(requireView(), reason, Snackbar.LENGTH_LONG).show()
            } finally {
                movingItems = false
                if (view != null) {
                    renderItems()
                    if (selection.folder != target) moveEarlierCulling()
                }
            }
        }
    }

    private fun archivedItems(): List<GalleryItem> =
        loadedItems?.let { selection.applyTo(it) }?.filter(GalleryItem::archived).orEmpty()

    private fun selectRejectedItem(item: GalleryItem): Boolean {
        if (!selection.rejectedOnly || movingItems || deletingRejected ||
            archivedItems().none { it.primary.uri == item.primary.uri }
        ) return false
        selectingRejected = true
        selectedRejected.add(item.primary.uri)
        renderItems()
        return true
    }

    private fun toggleAllRejected() {
        val keys = archivedItems().map { it.primary.uri }
        if (selectedRejected.containsAll(keys)) selectedRejected.clear() else selectedRejected.addAll(keys)
        renderItems()
    }

    private fun cancelDeleteSelection() {
        resetDeleteSelection()
        renderItems()
    }

    private fun resetDeleteSelection() {
        selectingRejected = false
        selectedRejected.clear()
    }

    private fun confirmDeleteRejected(allShown: Boolean = false) {
        val folder = listedFolder ?: return
        if (movingItems || deletingRejected || !selection.rejectedOnly) return
        if (!allShown && !selectingRejected) return
        val archived = archivedItems()
        val items = if (allShown) archived else archived.filter { it.primary.uri in selectedRejected }
        if (items.isEmpty()) return
        val itemCount = resources.getQuantityString(R.plurals.cull_delete_item_count, items.size, items.size)
        val files = items.sumOf { it.files.size }
        val fileCount = resources.getQuantityString(R.plurals.cull_delete_file_count, files, files)
        deleteConfirmation = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (allShown) R.string.cull_delete_all_confirm_title else R.string.cull_delete_confirm_title)
            .setMessage(getString(R.string.cull_delete_confirm_message, itemCount, fileCount))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.cull_delete_permanently) { _, _ -> deleteRejected(folder.uri, items) }
            .show().also { dialog ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                    backgroundTintList = ColorStateList.valueOf(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorError)
                    )
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnError))
                }
            }
    }

    private fun deleteRejected(folder: Uri, items: List<GalleryItem>) {
        val deleter = RejectedDeletes(requireContext().applicationContext)
        viewScope?.launch {
            deletingRejected = true
            renderItems()
            try {
                val result = deleter.delete(folder, items)
                val message = when {
                    result.failedFiles == 0 -> resources.getQuantityString(
                        R.plurals.cull_deleted_files, result.deletedFiles, result.deletedFiles
                    )
                    result.deletedFiles == 0 -> getString(R.string.cull_delete_failed)
                    else -> getString(
                        R.string.cull_delete_partial, result.deletedFiles, result.deletedFiles + result.failedFiles
                    )
                }
                Snackbar.make(requireView(), message, Snackbar.LENGTH_LONG).show()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Snackbar.make(requireView(), R.string.cull_delete_failed, Snackbar.LENGTH_LONG).show()
            } finally {
                deletingRejected = false
                resetDeleteSelection()
                if (view != null) renderItems()
            }
        }
    }

    private fun showRejectedActions(items: List<GalleryItem>?) {
        val archived = if (selection.rejectedOnly) items.orEmpty().filter(GalleryItem::archived) else emptyList()
        if (items != null) selectedRejected.retainAll(archived.mapTo(mutableSetOf()) { it.primary.uri })
        val view = requireView()
        view.requireViewById<MaterialButton>(R.id.gallery_delete_all_rejected).apply {
            isVisible = selection.rejectedOnly && !selectingRejected && (archived.isNotEmpty() || deletingRejected)
            isEnabled = archived.isNotEmpty() && !movingItems && !deletingRejected
            setText(when {
                deletingRejected -> R.string.cull_deleting
                selection.rating != RatingFilter.ALL || selection.media != GalleryFilter.ALL ->
                    R.string.cull_delete_all_shown
                else -> R.string.cull_delete_all
            })
        }
        view.requireViewById<View>(R.id.gallery_delete_actions).isVisible = selectingRejected
        view.requireViewById<MaterialButton>(R.id.gallery_select_all_rejected).apply {
            isEnabled = archived.isNotEmpty() && !deletingRejected
            setText(if (archived.isNotEmpty() && selectedRejected.size == archived.size) {
                R.string.cull_deselect_all
            } else R.string.cull_select_all)
        }
        view.requireViewById<View>(R.id.gallery_cancel_delete_selection).isEnabled = !deletingRejected
        view.requireViewById<MaterialButton>(R.id.gallery_delete_rejected).apply {
            isEnabled = selectedRejected.isNotEmpty() && !deletingRejected
            text = when {
                deletingRejected -> getText(R.string.cull_deleting)
                selectedRejected.isEmpty() -> getText(R.string.cull_delete)
                else -> getString(R.string.cull_delete_selected, selectedRejected.size)
            }
        }
        selectionBack?.isEnabled = selectingRejected && !deletingRejected
    }

    private fun renderItems() {
        syncFolderButtonLabels()
        val visible = loadedItems?.let { selection.applyTo(it) }
        showRejectedActions(visible)
        val items = if (selectingRejected) visible?.filter(GalleryItem::archived) else visible
        requireNotNull(adapter).apply {
            showDeletionSelection(selectingRejected, selectedRejected)
            submitList(items.orEmpty())
        }
        requireView().requireViewById<RecyclerView>(R.id.gallery_grid).isVisible = !items.isNullOrEmpty()
        if (items != null) {
            val emptyMessage = when {
                selection.rating != RatingFilter.ALL -> R.string.rating_no_matches
                selection.folder == GalleryFolder.SELECTED -> R.string.cull_empty_selected
                selection.rejectedOnly -> R.string.cull_empty_rejected
                else -> selection.media.emptyMessage
            }
            showStatus(if (items.isEmpty()) emptyMessage else null)
        }
    }

    private fun showStatus(message: Int? = null, loading: Boolean = false, offerPicker: Boolean = false) {
        val view = requireView()
        view.requireViewById<View>(R.id.gallery_status).isVisible = message != null || loading
        view.requireViewById<View>(R.id.gallery_loading).isVisible = loading
        view.requireViewById<View>(R.id.gallery_status_icon).isVisible = message != null && !loading
        view.requireViewById<View>(R.id.gallery_choose_folder).isVisible = offerPicker
        view.requireViewById<TextView>(R.id.gallery_message).apply {
            isVisible = message != null
            if (message != null) setText(message)
        }
    }

    companion object {
        private const val SELECTED_FILTER = "selected_gallery_filter"
        private const val SELECTED_RATING_FILTER = "selected_rating_filter"
        private const val REJECTED_ONLY = "rejected_only"
        private const val CULLING_FOLDER = "gallery_culling_folder"
    }
}

class GalleryThumbnailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    init {
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val edge = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(edge, MeasureSpec.EXACTLY))
    }
}

private class ThumbnailAdapter(
    private val scope: CoroutineScope,
    private val images: GalleryImages,
    private val thumbnailSize: GalleryThumbnailSize,
    private val startSelection: (GalleryItem) -> Boolean,
    private val open: (GalleryItem) -> Unit
) : ListAdapter<GalleryItem, ThumbnailAdapter.Tile>(ItemDiff) {
    private var selecting = false
    private var selected = emptySet<Uri>()

    fun showDeletionSelection(selecting: Boolean, selected: Set<Uri>) {
        if (this.selecting == selecting && this.selected == selected) return
        this.selecting = selecting
        this.selected = selected.toSet()
        notifyItemRangeChanged(0, itemCount, DeletionSelectionChanged)
    }

    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tile =
        Tile(LayoutInflater.from(parent.context).inflate(R.layout.item_gallery_photo, parent, false))

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val photo = getItem(position)
        holder.load?.cancel()
        holder.format.text = formatLabel(holder.itemView.context, photo)
        bindDeletionSelection(holder, photo)
        holder.rejected.isVisible = photo.rejected
        bindRating(holder, photo)
        holder.image.scaleType = ImageView.ScaleType.CENTER
        holder.image.setImageResource(R.drawable.ic_photo_placeholder)
        holder.itemView.setOnClickListener { open(photo) }
        holder.itemView.setOnLongClickListener { startSelection(photo) }
        holder.itemView.isLongClickable = photo.archived
        holder.load = scope.launch {
            val bitmap = images.thumbnail(photo.primary, thumbnailSize) ?: return@launch
            holder.image.scaleType = ImageView.ScaleType.CENTER_CROP
            holder.image.setImageBitmap(bitmap)
        }
    }

    override fun onBindViewHolder(holder: Tile, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == RatingChanged || it == DeletionSelectionChanged }) {
            val item = getItem(position)
            if (RatingChanged in payloads) bindRating(holder, item)
            if (DeletionSelectionChanged in payloads) bindDeletionSelection(holder, item)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    private fun bindDeletionSelection(holder: Tile, item: GalleryItem) {
        holder.deleteCheck.isVisible = selecting && item.archived
        holder.deleteCheck.isChecked = holder.deleteCheck.isVisible && item.primary.uri in selected
        holder.itemView.isSelected = holder.deleteCheck.isChecked
        holder.play.isVisible = item.primary.isVideo && !holder.deleteCheck.isVisible
    }

    private fun bindRating(holder: Tile, photo: GalleryItem) {
        val context = holder.itemView.context
        val description = if (photo.primary.isVideo) {
            R.string.gallery_video_description
        } else {
            R.string.gallery_thumbnail_description
        }
        val mediaDescription = context.getString(description, photo.primary.name, holder.format.text)
        val stars = photo.rating
        holder.rating.isVisible = stars != null
        if (stars != null) holder.rating.text = context.getString(R.string.rating_badge, stars)
        val ratedDescription = if (stars == null) mediaDescription else {
            context.getString(R.string.gallery_rated_description, mediaDescription, ratingDescription(context, stars))
        }
        holder.itemView.contentDescription = if (photo.rejected) {
            context.getString(R.string.cull_rejected_description, ratedDescription)
        } else ratedDescription
    }

    override fun onViewRecycled(holder: Tile) {
        holder.load?.cancel()
        holder.load = null
        holder.image.setImageDrawable(null)
        holder.itemView.setOnClickListener(null)
        holder.itemView.setOnLongClickListener(null)
        holder.itemView.isLongClickable = false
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
        val rating: TextView = view.requireViewById(R.id.gallery_rating_badge)
        val rejected: View = view.requireViewById(R.id.gallery_rejected_badge)
        val deleteCheck: CheckBox = view.requireViewById(R.id.gallery_delete_check)
        var load: Job? = null
    }

    private data object RatingChanged
    private data object DeletionSelectionChanged

    private object ItemDiff : DiffUtil.ItemCallback<GalleryItem>() {
        override fun areItemsTheSame(oldItem: GalleryItem, newItem: GalleryItem): Boolean =
            oldItem.primary.uri == newItem.primary.uri

        override fun areContentsTheSame(oldItem: GalleryItem, newItem: GalleryItem): Boolean =
            oldItem == newItem

        override fun getChangePayload(oldItem: GalleryItem, newItem: GalleryItem): Any? =
            RatingChanged.takeIf { oldItem.copy(rating = newItem.rating) == newItem }
    }
}
