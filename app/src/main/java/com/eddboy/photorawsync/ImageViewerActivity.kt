package com.eddboy.photorawsync

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RatingBar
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.IOException

class ImageViewerActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var pager: ViewPager2
    private lateinit var hqButton: MaterialButton
    private lateinit var viewerMenu: ViewerMenuView
    private var highQualityPosition = RecyclerView.NO_POSITION
    private var currentMedia: Uri? = null
    private var currentVersion: MediaDocument? = null
    private var currentItem: GalleryItem? = null
    private var ratingEditorOpen = false
    private var displayedRatings = emptyMap<Uri, Int?>()
    private var controlsVisible = true
    private var preferRaw = false
    private var pageChanges: ViewPager2.OnPageChangeCallback? = null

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
        findViewById<View>(R.id.viewer_more).setOnClickListener { toggleMenu() }
        val mediaUri = savedInstanceState?.getString(CURRENT_MEDIA)?.toUri() ?: intent.data
        currentMedia = mediaUri
        val folder = IntentCompat.getParcelableExtra(intent, FOLDER, Uri::class.java)
        if (folder == null || mediaUri == null) {
            finish()
            return
        }

        ratingEditorOpen = savedInstanceState?.getBoolean(RATING_EDITOR_OPEN) ?: false
        showControls(savedInstanceState?.getBoolean(CONTROLS_VISIBLE, true) ?: true)
        preferRaw = savedInstanceState?.getBoolean(PREFER_RAW) ?: false
        val images = GalleryImages(applicationContext)
        val ratings = GalleryRatings.get(applicationContext)
        val session = ViewModelProvider(this)[ViewerSession::class.java]
        bindRatingEditor(folder, ratings)
        scope.launch {
            val items = session.items ?: try {
                val selection = GallerySelection(
                    GalleryFilter.fromName(intent.getStringExtra(FILTER)),
                    RatingFilter.fromName(intent.getStringExtra(RATING_FILTER))
                )
                val media = images.list(folder)
                val ratedMedia = try {
                    ratings.applyTo(folder, media)
                } catch (_: SQLiteException) {
                    Toast.makeText(this@ImageViewerActivity, R.string.rating_load_failed, Toast.LENGTH_SHORT).show()
                    media
                }
                selection.applyTo(ratedMedia, keepOpen = mediaUri).also { session.items = it }
            } catch (_: IOException) {
                showMessage(R.string.gallery_folder_unavailable)
                return@launch
            } catch (_: SecurityException) {
                showMessage(R.string.gallery_folder_unavailable)
                return@launch
            }

            val index = items.indexOfFirst { it.contains(mediaUri) }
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
            adapter.setPlaybackEnabled(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            hqButton.setOnClickListener {
                setHighQualityPosition(if (hqButton.isChecked) pager.currentItem else RecyclerView.NO_POSITION)
            }
            val format = findViewById<MaterialButtonToggleGroup>(R.id.viewer_format)
            format.check(if (preferRaw) R.id.viewer_raw else R.id.viewer_jpeg)
            format.addOnButtonCheckedListener { _, buttonId, checked ->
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
            launch {
                ratings.changes.collectLatest {
                    val ratedItems = try {
                        ratings.applyTo(folder, items)
                    } catch (_: SQLiteException) {
                        return@collectLatest
                    }
                    displayedRatings = ratedItems.associate { it.primary.uri to it.rating }
                    showRatingControls()
                }
            }
        }
    }

    private fun showItem(items: List<GalleryItem>, position: Int) {
        val item = items[position]
        val version = item.variant(preferRaw)
        if (currentVersion?.uri != version.uri) viewerMenu.close()
        currentMedia = version.uri
        currentVersion = version
        currentItem = item
        showRatingControls()
        hqButton.isVisible = !item.primary.isVideo
        findViewById<View>(R.id.viewer_format).isVisible = item.rawAlternative != null
    }

    private fun bindRatingEditor(folder: Uri, ratings: GalleryRatings) {
        findViewById<View>(R.id.viewer_rating_previous).setOnClickListener { moveRatingPage(-1) }
        findViewById<View>(R.id.viewer_rating_next).setOnClickListener { moveRatingPage(1) }
        findViewById<RatingBar>(R.id.viewer_stars).setOnRatingBarChangeListener { _, rating, fromUser ->
            if (fromUser && rating >= 1) saveRating(folder, ratings, rating.toInt())
        }
        findViewById<View>(R.id.viewer_clear_rating).setOnClickListener {
            saveRating(folder, ratings, null)
        }
    }

    private fun moveRatingPage(offset: Int) {
        val page = pager.currentItem + offset
        if (page in 0 until (pager.adapter?.itemCount ?: 0)) {
            pager.setCurrentItem(page, false)
        }
    }

    private fun saveRating(folder: Uri, ratings: GalleryRatings, stars: Int?) {
        val item = currentItem ?: return
        val save = ratings.set(folder, item, stars)
        scope.launch {
            try {
                save.await()
            } catch (_: SQLiteException) {
                showRatingControls()
                Toast.makeText(this@ImageViewerActivity, R.string.rating_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showRatingControls() {
        val item = currentItem
        val stars = item?.let { displayedRatings.getOrDefault(it.primary.uri, it.rating) }
        val edit = item != null && controlsVisible && !viewerMenu.isShowing()
        findViewById<View>(R.id.viewer_rating_editor).isVisible = edit && ratingEditorOpen
        findViewById<RatingBar>(R.id.viewer_stars).rating = (stars ?: 0).toFloat()
        findViewById<View>(R.id.viewer_clear_rating).isEnabled = stars != null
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
    private fun toggleMenu() {
        if (viewerMenu.isShowing()) {
            viewerMenu.close()
        } else {
            openMenu()
        }
    }

    private fun openMenu() {
        val media = currentVersion ?: return
        val rating = ViewerMenuView.Option(
            if (ratingEditorOpen) R.string.rating_hide_editor else R.string.rating_show_editor,
            if (ratingEditorOpen) R.drawable.ic_rating_star_filled else R.drawable.ic_rating_star
        ) {
            ratingEditorOpen = !ratingEditorOpen
            showRatingControls()
        }
        val handoffs = ViewerAction.enabledFor(media).map { action ->
            ViewerMenuView.Option(action.label, action.icon) { runAction(action, media) }
        }
        viewerMenu.open(listOf(rating) + handoffs)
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
        outState.putBoolean(CONTROLS_VISIBLE, controlsVisible)
        outState.putBoolean(PREFER_RAW, preferRaw)
        outState.putBoolean(RATING_EDITOR_OPEN, ratingEditorOpen)
        outState.putBoolean(HIGH_QUALITY, highQualityPosition != RecyclerView.NO_POSITION)
        (pager.adapter as? ViewerAdapter)?.currentVideoState()?.let { video ->
            outState.putLong(VIDEO_POSITION, video.positionMs)
            outState.putBoolean(VIDEO_PLAYING, video.playWhenReady)
        }
    }

    override fun onDestroy() {
        pageChanges?.let(pager::unregisterOnPageChangeCallback)
        pager.adapter = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val FOLDER = "destination_folder"
        private const val FILTER = "gallery_filter"
        private const val RATING_FILTER = "rating_filter"
        private const val RATING_EDITOR_OPEN = "rating_editor_open"
        private const val CURRENT_MEDIA = "current_photo"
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
                .setData(media)
    }
}

internal class ViewerSession : ViewModel() {
    var items: List<GalleryItem>? = null
}
