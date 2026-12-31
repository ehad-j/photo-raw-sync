package com.eddboy.photorawsync

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

class ImageViewerActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var pager: ViewPager2
    private lateinit var hqButton: MaterialButton
    private lateinit var formatSelector: MaterialButtonToggleGroup
    private lateinit var viewerMenu: ViewerMenuView
    private lateinit var jpegEdit: View
    private var filmstrip: ViewerFilmstrip? = null
    private var highQualityPosition = RecyclerView.NO_POSITION
    private var currentMedia: Uri? = null
    private var currentVersion: MediaDocument? = null
    private var currentItem: GalleryItem? = null
    private var ratingEditorOpen = false
    private var wideRatingEditorOpen = true
    private var filmstripExpanded = true
    private var ratingControlsOpen: Boolean
        get() = if (filmstrip == null) ratingEditorOpen else wideRatingEditorOpen
        set(open) {
            if (filmstrip == null) ratingEditorOpen = open else wideRatingEditorOpen = open
        }
    private var displayedCulling = emptyMap<Uri, CullingState>()
    private val jpegReplacements = MutableStateFlow(0L)
    private var ratingStars = emptyList<ImageButton>()
    private var cullingNotice: Snackbar? = null
    private var infoSheet: MediaInfoSheet? = null
    private var developmentSheet: FujiDevelopmentSheet? = null
    private var controlsVisible = true
    private var preferRaw = false
    private var pageChanges: ViewPager2.OnPageChangeCallback? = null
    private val viewerSession by lazy { ViewModelProvider(this)[ViewerSession::class.java] }
    private val gallerySelection by lazy {
        GallerySelection(
            GalleryFilter.fromName(intent.getStringExtra(FILTER)),
            RatingFilter.fromName(intent.getStringExtra(RATING_FILTER)),
            GalleryFolder.fromName(
                intent.getStringExtra(CULLING_FOLDER),
                if (intent.getBooleanExtra(REJECTED_ONLY, false)) GalleryFolder.REJECTED else GalleryFolder.ACTIVE
            )
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_image_viewer)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.viewer_root)) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        pager = findViewById(R.id.viewer_pager)
        hqButton = findViewById(R.id.viewer_hq)
        viewerMenu = findViewById(R.id.viewer_menu)
        filmstrip = findViewById(R.id.viewer_filmstrip)
        formatSelector = findViewById(R.id.viewer_format)
        if (filmstrip == null) {
            val inset = resources.getDimensionPixelSize(R.dimen.viewer_compact_toolbar_inset)
            findViewById<View>(R.id.viewer_controls).updatePaddingRelative(start = inset, end = inset)
        } else {
            findViewById<View>(R.id.viewer_file_identity).isVisible = true
            findViewById<View>(R.id.viewer_toolbar_spacer).isVisible = false
        }
        findViewById<View>(R.id.viewer_info).setOnClickListener {
            viewerMenu.close()
            currentVersion?.let(::showMediaInfo)
        }
        jpegEdit = findViewById(
            if (resources.getBoolean(R.bool.viewer_edit_in_toolbar)) R.id.viewer_edit else R.id.viewer_edit_overlay
        )
        val dismissMenuOnBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = viewerMenu.close()
        }
        onBackPressedDispatcher.addCallback(this, dismissMenuOnBack)
        viewerMenu.onShowingChanged = {
            dismissMenuOnBack.isEnabled = it
            showRatingControls()
        }
        findViewById<View>(R.id.viewer_back).setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        val mediaUri = savedInstanceState?.getString(CURRENT_MEDIA)?.toUri() ?: intent.data
        currentMedia = mediaUri
        val folder = IntentCompat.getParcelableExtra(intent, FOLDER, Uri::class.java)
        if (folder == null || mediaUri == null) {
            finish()
            return
        }

        jpegEdit.setOnClickListener {
            val media = currentVersion?.takeIf { it.canEditJpeg } ?: return@setOnClickListener
            val item = currentItem ?: return@setOnClickListener
            if (viewerSession.isChanging(item) || supportFragmentManager.isStateSaved) return@setOnClickListener
            viewerMenu.close()
            JpegEditorDialog.create(folder, media).showNow(supportFragmentManager, JpegEditorDialog.TAG)
        }
        findViewById<View>(R.id.viewer_more).setOnClickListener { toggleMenu(folder) }
        ratingEditorOpen = savedInstanceState?.getBoolean(RATING_EDITOR_OPEN)
            ?: (gallerySelection.folder != GalleryFolder.ACTIVE)
        wideRatingEditorOpen = savedInstanceState?.getBoolean(WIDE_RATING_EDITOR_OPEN, true) ?: true
        filmstripExpanded = savedInstanceState?.getBoolean(FILMSTRIP_EXPANDED, true) ?: true
        findViewById<View>(R.id.viewer_filmstrip_toggle).setOnClickListener {
            filmstripExpanded = !filmstripExpanded
            viewerMenu.close()
            showRatingControls()
        }
        showControls(savedInstanceState?.getBoolean(CONTROLS_VISIBLE, true) ?: true)
        preferRaw = savedInstanceState?.getBoolean(PREFER_RAW) ?: false
        val images = GalleryImages(applicationContext)
        val ratings = GalleryRatings.get(applicationContext)
        bindRatingEditor(folder, ratings)
        scope.launch {
            viewerSession.awaitChanges()
            val retained = viewerSession.items
            val items = retained ?: try {
                val media = images.list(folder)
                val ratedMedia = try {
                    ratings.applyTo(folder, media)
                } catch (_: SQLiteException) {
                    Toast.makeText(this@ImageViewerActivity, R.string.rating_load_failed, Toast.LENGTH_SHORT).show()
                    media
                }
                gallerySelection.applyTo(ratedMedia, keepOpen = mediaUri).toMutableList().also { viewerSession.items = it }
            } catch (_: IOException) {
                showMessage(R.string.gallery_folder_unavailable)
                return@launch
            } catch (_: SecurityException) {
                showMessage(R.string.gallery_folder_unavailable)
                return@launch
            }

            val savedPosition = savedInstanceState?.getInt(CURRENT_POSITION, RecyclerView.NO_POSITION)
            val index = savedPosition?.takeIf { retained != null && it in items.indices }
                ?: items.indexOfFirst { it.contains(mediaUri) }
            if (index < 0) {
                showMessage(R.string.viewer_media_missing)
                return@launch
            }

            findViewById<View>(R.id.viewer_loading).isVisible = false
            hqButton.isEnabled = true
            if (!items[index].primary.isVideo && savedInstanceState?.getBoolean(HIGH_QUALITY) == true) {
                highQualityPosition = index
                hqButton.isChecked = true
            }
            val adapter = ViewerAdapter(
                items, images, scope,
                prefersRaw = { preferRaw },
                highQualityPosition = { highQualityPosition },
                onHighQualityUnavailable = { position ->
                    if (highQualityPosition == position) {
                        setHighQualityPosition(RecyclerView.NO_POSITION)
                        Toast.makeText(this@ImageViewerActivity, R.string.viewer_hq_unavailable, Toast.LENGTH_SHORT).show()
                    }
                }
            ) { showControls(!controlsVisible) }
            adapter.selectPage(
                index,
                VideoPlaybackState(
                    savedInstanceState?.getLong(VIDEO_POSITION) ?: 0L,
                    savedInstanceState?.getBoolean(VIDEO_PLAYING, true) ?: true
                )
            )
            pager.adapter = adapter
            pager.setCurrentItem(index, false)
            if (items.size > 1) {
                filmstrip?.bind(items, images, scope) { position -> pager.setCurrentItem(position, false) }
            }
            adapter.setPlaybackEnabled(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            hqButton.setOnClickListener {
                setHighQualityPosition(if (hqButton.isChecked) pager.currentItem else RecyclerView.NO_POSITION)
            }
            formatSelector.check(if (preferRaw) R.id.viewer_raw else R.id.viewer_jpeg)
            formatSelector.addOnButtonCheckedListener { _, buttonId, checked ->
                if (checked) {
                    preferRaw = buttonId == R.id.viewer_raw
                    // Reuse existing pages when the JPEG/RAW choice changes.
                    adapter.notifyItemRangeChanged(0, adapter.itemCount, Unit)
                    showItem(items, pager.currentItem)
                }
            }
            showItem(items, index)
            pageChanges = object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (position != highQualityPosition) setHighQualityPosition(RecyclerView.NO_POSITION)
                    adapter.selectPage(position)
                    showItem(items, position)
                }
            }.also(pager::registerOnPageChangeCallback)
            if (savedInstanceState?.getBoolean(INFO_OPEN) == true) currentVersion?.let(::showMediaInfo)
            if (savedInstanceState?.getBoolean(FUJI_EDITOR_OPEN) == true) {
                currentRaf()?.let { raf ->
                    openDevelopmentSheet(
                        folder, raf,
                        savedInstanceState.getString(FUJI_EDITOR_SELECTION),
                        savedInstanceState.getIntArray(FUJI_EDITOR_ADJUSTMENTS)
                    )
                }
            }
            launch {
                ratings.changes.combine(jpegReplacements) { _, _ -> }.collectLatest {
                    val ratedItems = try {
                        ratings.applyTo(folder, items.toList())
                    } catch (_: SQLiteException) {
                        return@collectLatest
                    }
                    displayedCulling = ratedItems.associate { it.primary.uri to it.cullingState }
                    showRatingControls()
                }
            }
        }
    }

    private fun showItem(items: List<GalleryItem>, position: Int) {
        val item = items[position]
        val version = item.variant(preferRaw)
        if (currentVersion?.uri != version.uri) {
            viewerMenu.close()
            infoSheet?.dismiss()
            developmentSheet?.dismiss()
        }
        currentMedia = version.uri
        currentVersion = version
        currentItem = item
        if (filmstrip != null) {
            findViewById<TextView>(R.id.viewer_file_name).text = version.name
            findViewById<TextView>(R.id.viewer_position).text =
                getString(R.string.viewer_page_position, position + 1, items.size)
        }
        formatSelector.isVisible = item.rawAlternative != null
        hqButton.isVisible = !item.primary.isVideo
        filmstrip?.showPage(position)
        showRatingControls()
    }

    private fun bindRatingEditor(folder: Uri, ratings: GalleryRatings) {
        findViewById<View>(R.id.viewer_rating_previous).setOnClickListener { moveRatingPage(-1) }
        findViewById<View>(R.id.viewer_rating_next).setOnClickListener { moveRatingPage(1) }
        val stars = findViewById<LinearLayout>(R.id.viewer_stars)
        ratingStars = (1..5).map { rating ->
            (layoutInflater.inflate(R.layout.item_rating_star, stars, false) as ImageButton).apply {
                setOnClickListener {
                    currentItem?.let { item -> saveRating(folder, ratings, item, rating) }
                }
                stars.addView(this)
            }
        }
        findViewById<View>(R.id.viewer_reject).setOnClickListener {
            changeCurrentFolder(folder, ratings, GalleryFolder.REJECTED)
        }
        findViewById<View>(R.id.viewer_select).setOnClickListener {
            changeCurrentFolder(folder, ratings, GalleryFolder.SELECTED)
        }
        showRatingControls()
    }

    private fun moveRatingPage(offset: Int) {
        val page = pager.currentItem + offset
        if (page in 0 until (pager.adapter?.itemCount ?: 0)) {
            pager.setCurrentItem(page, false)
        }
    }

    private fun saveRating(folder: Uri, ratings: GalleryRatings, item: GalleryItem, stars: Int) {
        val save = ratings.toggleRating(folder, item, stars)
        scope.launch {
            try {
                save.await()
            } catch (_: SQLiteException) {
                showRatingControls()
                Toast.makeText(this@ImageViewerActivity, R.string.rating_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun changeCurrentFolder(folder: Uri, ratings: GalleryRatings, destination: GalleryFolder) {
        val item = currentItem ?: return
        val currentFolder = cullingState(item).folder
        if (currentFolder != GalleryFolder.ACTIVE && currentFolder != destination) return
        val target = if (currentFolder == destination) GalleryFolder.ACTIVE else destination
        changeCullingFolder(folder, ratings, item, target, continueReview = true)
    }

    private fun changeCullingFolder(
        folder: Uri,
        ratings: GalleryRatings,
        item: GalleryItem,
        target: GalleryFolder,
        continueReview: Boolean = false
    ) {
        val decision = cullingState(item)
        val mover = GalleryMoves(applicationContext)
        val save = viewerSession.change(item, target) {
            val updated = mover.moveTo(folder, item.withCulling(decision), target)
            try {
                ratings.applyTo(folder, listOf(updated)).single()
            } catch (_: SQLiteException) {
                updated
            }
        } ?: return
        viewerMenu.close()
        if (continueReview && currentItem?.primary?.uri == item.primary.uri) {
            advanceToReviewPage()
        }
        showRatingControls()

        scope.launch {
            try {
                val updated = save.await()
                val items = viewerSession.items.orEmpty()
                val position = items.indexOf(updated)
                displayedCulling = displayedCulling - item.primary.uri + (updated.primary.uri to updated.cullingState)
                val wasCurrent = pager.currentItem == position
                if (position >= 0) {
                    pager.adapter?.notifyItemChanged(position, Unit)
                    filmstrip?.adapter?.notifyItemChanged(position)
                    if (wasCurrent) showItem(items, position)
                }
                cullingNotice?.dismiss()
                if (target != GalleryFolder.ACTIVE) {
                    val label = if (target == GalleryFolder.SELECTED) R.string.cull_selected
                        else R.string.cull_marked_rejected
                    val message = if (wasCurrent) getString(label)
                        else getString(R.string.cull_item_message, getString(label), updated.primary.name)
                    cullingNotice = Snackbar.make(pager, message, Snackbar.LENGTH_LONG)
                        .setAction(R.string.cull_undo) { changeCullingFolder(folder, ratings, updated, GalleryFolder.ACTIVE) }
                        .apply {
                            val editor = findViewById<View>(R.id.viewer_rating_editor)
                            if (editor.isVisible) setAnchorView(editor)
                            show()
                        }
                } else if (continueReview && wasCurrent && gallerySelection.folder != GalleryFolder.ACTIVE) {
                    if (!advanceToReviewPage()) finish()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val moveError = e as? GalleryMoveException
                val failure = moveError?.explanation
                    ?: if (target == GalleryFolder.ACTIVE) R.string.cull_restore_failed else R.string.cull_move_failed
                val message = getString(R.string.cull_item_message, getString(failure), item.primary.name)
                Toast.makeText(this@ImageViewerActivity, message, Toast.LENGTH_LONG).show()
                if (moveError?.needsReload == true) finish()
            } finally {
                showRatingControls()
            }
        }
    }

    private fun advanceToReviewPage(): Boolean {
        val next = viewerSession.nextReviewPosition(pager.currentItem, gallerySelection.folder) { item ->
            cullingState(item).folder
        } ?: return false
        pager.setCurrentItem(next, false)
        return true
    }

    private fun cullingState(item: GalleryItem): CullingState =
        displayedCulling.getOrDefault(item.primary.uri, item.cullingState)

    private fun showRatingControls() {
        val item = currentItem
        val state = item?.let(::cullingState) ?: CullingState()
        val stars = state.stars
        val changing = item?.let(viewerSession::isChanging) == true
        val movingTo = item?.let(viewerSession::movingTo)
        val edit = item != null && controlsVisible && !viewerMenu.isShowing()
        val showRating = edit && ratingControlsOpen
        val strip = filmstrip
        val canBrowse = (strip?.adapter?.itemCount ?: 0) > 1
        val showFilmstrip = edit && canBrowse && filmstripExpanded
        findViewById<View>(R.id.viewer_filmstrip_navigation)?.isVisible = showFilmstrip
        findViewById<View>(R.id.viewer_review_actions)?.isVisible = showRating
        findViewById<View>(R.id.viewer_rating_editor).isVisible = showRating || showFilmstrip
        findViewById<View>(R.id.viewer_info).apply {
            isVisible = item != null
            isEnabled = !changing
        }
        jpegEdit.isVisible = edit && currentVersion?.canEditJpeg == true
        jpegEdit.isEnabled = !changing
        if (strip != null) {
            findViewById<MaterialButton>(R.id.viewer_filmstrip_toggle).apply {
                isVisible = canBrowse
                isChecked = filmstripExpanded
                val label = getText(
                    if (filmstripExpanded) R.string.viewer_hide_filmstrip else R.string.viewer_show_filmstrip
                )
                contentDescription = label
                tooltipText = label
            }
        }
        ratingStars.forEachIndexed { index, button ->
            val rating = index + 1
            val filled = rating <= (stars ?: 0)
            button.setImageResource(if (filled) R.drawable.ic_rating_star_filled else R.drawable.ic_rating_star)
            button.isActivated = filled
            button.isEnabled = !changing
            button.isSelected = rating == stars
            val label = ratingDescription(this, rating)
            button.contentDescription = if (button.isSelected) getString(R.string.rating_clear_selected, label) else label
        }
        findViewById<MaterialButton>(R.id.viewer_reject).apply {
            isVisible = !state.selected
            setIconResource(if (state.rejected) R.drawable.ic_viewer_restore else R.drawable.ic_rejected)
            setText(when {
                movingTo == GalleryFolder.ACTIVE -> R.string.cull_restoring
                movingTo == GalleryFolder.REJECTED -> R.string.cull_rejecting
                item?.files?.any { it.galleryFolder == GalleryFolder.REJECTED } == true -> R.string.cull_restore_to_gallery
                state.rejected -> R.string.cull_restore
                else -> R.string.cull_reject
            })
            isEnabled = item != null && !changing
        }
        findViewById<MaterialButton>(R.id.viewer_select).apply {
            isVisible = !state.rejected && (state.selected || item?.primary?.isVideo == false)
            setIconResource(if (state.selected) R.drawable.ic_viewer_restore else R.drawable.ic_viewer_select)
            setText(when {
                movingTo == GalleryFolder.ACTIVE -> R.string.cull_restoring
                movingTo == GalleryFolder.SELECTED -> R.string.cull_selecting
                state.selected -> R.string.cull_restore_to_gallery
                else -> R.string.cull_select
            })
            isEnabled = item != null && !changing
        }
        findViewById<View>(R.id.viewer_rating_previous).isEnabled = pager.currentItem > 0
        val lastPage = (pager.adapter?.itemCount ?: 0) - 1
        findViewById<View>(R.id.viewer_rating_next).isEnabled = pager.currentItem < lastPage
        findViewById<TextView>(R.id.viewer_rating_badge).apply {
            isVisible = !controlsVisible && stars != null
            if (stars != null) {
                text = getString(R.string.rating_badge, stars)
                contentDescription = ratingDescription(context, stars)
            }
        }
    }

    private fun setHighQualityPosition(position: Int) {
        val previous = highQualityPosition
        if (previous == position) return
        highQualityPosition = position
        hqButton.isChecked = position != RecyclerView.NO_POSITION
        val adapter = pager.adapter ?: return
        // Page selection can happen during RecyclerView layout.
        pager.post {
            if (pager.adapter !== adapter) return@post
            if (previous != RecyclerView.NO_POSITION) adapter.notifyItemChanged(previous, Unit)
            if (position != RecyclerView.NO_POSITION) adapter.notifyItemChanged(position, Unit)
        }
    }

    /** The three-dot button: opens the action menu over the open file, or dismisses it. */
    private fun toggleMenu(folder: Uri) {
        if (viewerMenu.isShowing()) {
            viewerMenu.close()
        } else {
            openMenu(folder)
        }
    }

    private fun openMenu(folder: Uri) {
        if (currentItem?.let(viewerSession::isChanging) == true) return
        val media = currentVersion ?: return
        val rating = ViewerMenuView.Option(
            if (ratingControlsOpen) R.string.rating_hide_editor else R.string.rating_show_editor,
            if (ratingControlsOpen) R.drawable.ic_rating_star_filled else R.drawable.ic_rating_star
        ) {
            ratingControlsOpen = !ratingControlsOpen
            showRatingControls()
        }
        val handoffs = ViewerAction.enabledFor(media).map { action ->
            ViewerMenuView.Option(action.label, action.icon) { runAction(action, media) }
        }
        val raf = currentRaf()
        val options = buildList {
            add(rating)
            if (raf != null) add(ViewerMenuView.Option(R.string.fuji_develop, R.drawable.ic_brand) {
                openDevelopmentSheet(folder, raf)
            })
            addAll(handoffs)
        }
        viewerMenu.open(options)
    }

    private fun currentRaf() = currentItem?.files?.firstOrNull {
        !it.isVideo && it.name.endsWith(".raf", ignoreCase = true)
    }

    private fun openDevelopmentSheet(
        folder: Uri,
        raf: MediaDocument,
        selection: String? = null,
        adjustments: IntArray? = null
    ) {
        if (developmentSheet != null) return
        val item = currentItem?.takeIf { it.contains(raf.uri) } ?: return
        val sheet = FujiDevelopmentSheet(
            this, scope, folder, raf,
            onSave = { jpeg, edit -> saveDevelopedPair(folder, item, raf, jpeg, edit) },
            onDismiss = { developmentSheet = null }
        )
        developmentSheet = sheet
        sheet.show(selection, adjustments)
    }

    private suspend fun saveDevelopedPair(
        folder: Uri,
        item: GalleryItem,
        raf: MediaDocument,
        jpeg: File,
        edit: FujiSavedEdit
    ) {
        val writer = FujiPairSave(applicationContext)
        val save = viewerSession.change(item) {
            // Keep the render open even if a configuration change dismisses the editor.
            jpeg.inputStream().use { writer.save(folder, item, raf, it, edit) }
        } ?: throw IOException(getString(R.string.fuji_save_pair_busy))
        val updated = save.await()
        val items = viewerSession.items.orEmpty()
        val position = items.indexOf(updated)
        if (position >= 0) {
            displayedCulling = displayedCulling - item.primary.uri + (updated.primary.uri to updated.cullingState)
            pager.adapter?.notifyItemChanged(position, Unit)
            filmstrip?.adapter?.notifyItemChanged(position)
            if (position == pager.currentItem) {
                formatSelector.check(R.id.viewer_jpeg)
                showItem(items, position)
            }
        }
        Toast.makeText(this, R.string.fuji_saved_pair, Toast.LENGTH_SHORT).show()
    }

    internal fun onJpegReplaced(previous: Uri, media: MediaDocument) {
        val items = viewerSession.items ?: return
        val position = items.indexOfFirst { it.primary.uri == previous }
        if (position < 0) return

        val item = items[position]
        val state = cullingState(item)
        items[position] = item.copy(primary = media).withCulling(state)
        displayedCulling = displayedCulling - previous + (media.uri to state)
        jpegReplacements.update { it + 1 }
        val adapter = pager.adapter ?: return
        adapter.notifyItemChanged(position, ViewerAdapter.PhotoReplaced)
        filmstrip?.adapter?.notifyItemChanged(position)
        if (position == pager.currentItem) {
            infoSheet?.dismiss()
            showItem(items, position)
        }
    }

    private fun showMediaInfo(media: MediaDocument) {
        if (currentVersion?.uri != media.uri || infoSheet != null) return
        val sheet = MediaInfoSheet(this, media)
        val adapter = pager.adapter as? ViewerAdapter
        sheet.setLoadedSize(adapter?.loadedSize?.value)
        val updates = scope.launch(start = CoroutineStart.LAZY) {
            launch { sheet.setMetadata(MediaInfoReader(applicationContext).read(media)) }
            adapter?.loadedSize?.collectLatest(sheet::setLoadedSize)
        }
        sheet.setOnDismissListener {
            updates.cancel()
            if (infoSheet === sheet) infoSheet = null
        }
        infoSheet = sheet
        sheet.show()
        updates.start()
    }

    private fun runAction(action: ViewerAction, media: MediaDocument) {
        if (currentVersion?.uri != media.uri) return
        try {
            startActivity(action.intent(media))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this@ImageViewerActivity, action.unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showControls(visible: Boolean) {
        controlsVisible = visible
        findViewById<View>(R.id.viewer_controls).isVisible = visible
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val systemBars = WindowInsetsCompat.Type.systemBars()
        if (visible) {
            controller.show(systemBars)
        } else {
            // A menu hanging over the media belongs to the controls, so it goes with them.
            viewerMenu.close()
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(systemBars)
        }
        showRatingControls()
    }

    private fun showMessage(message: Int) {
        showControls(true)
        findViewById<View>(R.id.viewer_loading).isVisible = false
        findViewById<TextView>(R.id.viewer_message).apply {
            setText(message)
            isVisible = true
        }
    }

    override fun onStart() {
        super.onStart()
        (pager.adapter as? ViewerAdapter)?.setPlaybackEnabled(true)
    }

    override fun onStop() {
        (pager.adapter as? ViewerAdapter)?.setPlaybackEnabled(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(CURRENT_MEDIA, currentMedia?.toString())
        outState.putInt(CURRENT_POSITION, pager.currentItem)
        outState.putBoolean(CONTROLS_VISIBLE, controlsVisible)
        outState.putBoolean(PREFER_RAW, preferRaw)
        outState.putBoolean(RATING_EDITOR_OPEN, ratingEditorOpen)
        outState.putBoolean(WIDE_RATING_EDITOR_OPEN, wideRatingEditorOpen)
        outState.putBoolean(FILMSTRIP_EXPANDED, filmstripExpanded)
        outState.putBoolean(INFO_OPEN, infoSheet?.isShowing == true)
        outState.putBoolean(FUJI_EDITOR_OPEN, developmentSheet != null)
        outState.putString(FUJI_EDITOR_SELECTION, developmentSheet?.selectionKey)
        outState.putIntArray(FUJI_EDITOR_ADJUSTMENTS, developmentSheet?.savedAdjustments)
        outState.putBoolean(HIGH_QUALITY, highQualityPosition != RecyclerView.NO_POSITION)
        (pager.adapter as? ViewerAdapter)?.currentVideoState()?.let { video ->
            outState.putLong(VIDEO_POSITION, video.positionMs)
            outState.putBoolean(VIDEO_PLAYING, video.playWhenReady)
        }
    }

    override fun onDestroy() {
        infoSheet?.dismiss()
        developmentSheet?.dismiss()
        pageChanges?.let(pager::unregisterOnPageChangeCallback)
        pager.adapter = null
        filmstrip?.adapter = null
        cullingNotice?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val FOLDER = "destination_folder"
        private const val FILTER = "gallery_filter"
        private const val RATING_FILTER = "rating_filter"
        private const val REJECTED_ONLY = "rejected_only"
        private const val CULLING_FOLDER = "culling_folder"
        private const val RATING_EDITOR_OPEN = "rating_editor_open"
        private const val WIDE_RATING_EDITOR_OPEN = "wide_rating_editor_open"
        private const val FILMSTRIP_EXPANDED = "filmstrip_expanded"
        private const val INFO_OPEN = "media_info_open"
        private const val FUJI_EDITOR_OPEN = "fuji_editor_open"
        private const val FUJI_EDITOR_SELECTION = "fuji_editor_selection"
        private const val FUJI_EDITOR_ADJUSTMENTS = "fuji_editor_adjustments"
        private const val CURRENT_MEDIA = "current_photo"
        private const val CURRENT_POSITION = "current_position"
        private const val CONTROLS_VISIBLE = "controls_visible"
        private const val PREFER_RAW = "prefer_raw"
        private const val HIGH_QUALITY = "high_quality"
        private const val VIDEO_POSITION = "video_position"
        private const val VIDEO_PLAYING = "video_play_when_ready"

        internal fun intent(context: Context, folder: Uri, media: Uri, selection: GallerySelection): Intent =
            Intent(context, ImageViewerActivity::class.java)
                .putExtra(FOLDER, folder)
                .putExtra(FILTER, selection.media.name)
                .putExtra(RATING_FILTER, selection.rating.name)
                .putExtra(CULLING_FOLDER, selection.folder.name)
                .setData(media)
    }
}

internal class ViewerSession : ViewModel() {
    var items: MutableList<GalleryItem>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private data class PendingChange(val result: Deferred<GalleryItem>, val target: GalleryFolder?)

    private val changes = mutableMapOf<Uri, PendingChange>()

    fun isChanging(item: GalleryItem): Boolean = item.primary.uri in changes

    fun movingTo(item: GalleryItem): GalleryFolder? = changes[item.primary.uri]?.target

    fun nextReviewPosition(
        position: Int,
        folder: GalleryFolder,
        folderOf: (GalleryItem) -> GalleryFolder
    ): Int? {
        val pages = items ?: return null
        fun available(index: Int): Boolean = movingTo(pages[index]) == null && folderOf(pages[index]) == folder

        val next = (position + 1 until pages.size).firstOrNull(::available)
        if (next != null || folder == GalleryFolder.ACTIVE) return next
        return (position - 1 downTo 0).firstOrNull(::available)
    }

    fun change(
        item: GalleryItem,
        target: GalleryFolder? = null,
        update: suspend () -> GalleryItem
    ): Deferred<GalleryItem>? {
        val pages = items ?: return null
        val uri = item.primary.uri
        val index = pages.indexOfFirst { it.primary.uri == uri }
        if (index < 0 || uri in changes) return null
        val changeScope = if (target == null) scope else cullingScope
        val change = changeScope.async(start = CoroutineStart.LAZY) {
            try {
                update().also { pages[index] = it }
            } finally {
                changes.keys.remove(uri)
            }
        }
        changes[uri] = PendingChange(change, target)
        change.start()
        return change
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }

    suspend fun awaitChanges() {
        for (change in changes.values.toList()) {
            try {
                change.result.await()
            } catch (_: Exception) {
                // The displayed page is updated only after a successful operation.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private companion object {
        // A move accepted in the viewer still needs to finish if the user goes back to Gallery.
        val cullingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}
