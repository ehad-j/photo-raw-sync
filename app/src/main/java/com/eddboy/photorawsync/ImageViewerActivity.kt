package com.eddboy.photorawsync

import android.content.Context
import android.graphics.Bitmap
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException

class ImageViewerActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var pager: ViewPager2
    private lateinit var hqButton: MaterialButton
    private var highQualityPosition = RecyclerView.NO_POSITION
    private var currentPhoto: Uri? = null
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
        findViewById<View>(R.id.viewer_back).setOnClickListener { finish() }
        val photoUri = savedInstanceState?.getString(CURRENT_PHOTO)?.toUri() ?: intent.data
        currentPhoto = photoUri
        val folder = IntentCompat.getParcelableExtra(intent, FOLDER, Uri::class.java)
        if (folder == null || photoUri == null) {
            finish()
            return
        }

        showControls(savedInstanceState?.getBoolean(CONTROLS_VISIBLE, true) ?: true)
        preferRaw = savedInstanceState?.getBoolean(PREFER_RAW) ?: false
        val images = GalleryImages(applicationContext)
        scope.launch {
            val photos = try {
                val filter = GalleryFilter.fromName(intent.getStringExtra(FILTER))
                filter.applyTo(images.list(folder)).filterNot { it.primary.isVideo }
            } catch (_: IOException) {
                showMessage(R.string.gallery_folder_unavailable)
                return@launch
            } catch (_: SecurityException) {
                showMessage(R.string.gallery_folder_unavailable)
                return@launch
            }

            val index = photos.indexOfFirst { it.contains(photoUri) }
            if (index < 0) {
                showMessage(R.string.viewer_photo_missing)
                return@launch
            }

            findViewById<View>(R.id.viewer_loading).isVisible = false
            hqButton.isEnabled = true
            if (savedInstanceState?.getBoolean(HIGH_QUALITY) == true) {
                highQualityPosition = index
                hqButton.isChecked = true
            }
            val adapter = ViewerAdapter(
                photos, images, scope,
                prefersRaw = { preferRaw },
                highQualityPosition = { highQualityPosition },
                onHighQualityUnavailable = { position ->
                    if (highQualityPosition == position) {
                        setHighQualityPosition(RecyclerView.NO_POSITION)
                        Toast.makeText(this@ImageViewerActivity, R.string.viewer_hq_unavailable, Toast.LENGTH_SHORT).show()
                    }
                }
            ) { showControls(!controlsVisible) }
            pager.adapter = adapter
            pager.setCurrentItem(index, false)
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
                    showPhoto(photos, pager.currentItem)
                }
            }
            showPhoto(photos, index)
            pageChanges = object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (position != highQualityPosition) setHighQualityPosition(RecyclerView.NO_POSITION)
                    showPhoto(photos, position)
                }
            }.also(pager::registerOnPageChangeCallback)
        }
    }

    private fun showPhoto(photos: List<GalleryItem>, position: Int) {
        val photo = photos[position]
        val version = photo.variant(preferRaw)
        currentPhoto = version.uri
        findViewById<View>(R.id.viewer_format).isVisible = photo.rawAlternative != null
        findViewById<TextView>(R.id.viewer_name).text = version.name
        findViewById<TextView>(R.id.viewer_position).text =
            getString(R.string.viewer_position, position + 1, photos.size)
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

    private fun showControls(visible: Boolean) {
        controlsVisible = visible
        findViewById<View>(R.id.viewer_controls).isVisible = visible
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val systemBars = WindowInsetsCompat.Type.systemBars()
        if (visible) {
            controller.show(systemBars)
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(systemBars)
        }
    }

    private fun showMessage(message: Int) {
        showControls(true)
        findViewById<View>(R.id.viewer_loading).isVisible = false
        findViewById<TextView>(R.id.viewer_message).apply {
            setText(message)
            isVisible = true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(CURRENT_PHOTO, currentPhoto?.toString())
        outState.putBoolean(CONTROLS_VISIBLE, controlsVisible)
        outState.putBoolean(PREFER_RAW, preferRaw)
        outState.putBoolean(HIGH_QUALITY, highQualityPosition != RecyclerView.NO_POSITION)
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
        private const val CURRENT_PHOTO = "current_photo"
        private const val CONTROLS_VISIBLE = "controls_visible"
        private const val PREFER_RAW = "prefer_raw"
        private const val HIGH_QUALITY = "high_quality"

        internal fun intent(context: Context, folder: Uri, photo: Uri, filter: GalleryFilter): Intent =
            Intent(context, ImageViewerActivity::class.java)
                .putExtra(FOLDER, folder)
                .putExtra(FILTER, filter.name)
                .setData(photo)
    }
}

private class ViewerAdapter(
    private val photos: List<GalleryItem>,
    private val images: GalleryImages,
    private val scope: CoroutineScope,
    private val prefersRaw: () -> Boolean,
    private val highQualityPosition: () -> Int,
    private val onHighQualityUnavailable: (Int) -> Unit,
    private val onPhotoTap: () -> Unit
) : RecyclerView.Adapter<ViewerAdapter.Page>() {
    override fun getItemCount(): Int = photos.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Page =
        Page(LayoutInflater.from(parent.context).inflate(R.layout.item_viewer_photo, parent, false)).apply {
            image.setOnClickListener { onPhotoTap() }
        }

    override fun onBindViewHolder(holder: Page, position: Int) {
        val photo = photos[position].variant(prefersRaw())
        val highQuality = position == highQualityPosition()
        val samePhoto = holder.photo == photo
        if (samePhoto && holder.highQuality == highQuality) return

        holder.load?.cancel()
        holder.photo = photo
        holder.highQuality = highQuality
        holder.image.contentDescription = photo.name
        if (!samePhoto) {
            holder.preview = null
            holder.image.showBitmap(null)
        }

        holder.message.isVisible = false
        if (!highQuality) {
            // Swap back immediately and release the full-size bitmap when leaving HQ.
            holder.image.showBitmap(holder.preview, preserveZoom = samePhoto)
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
            holder.image.showBitmap(bitmap, preserveZoom = samePhoto)
        }
    }

    override fun onViewRecycled(holder: Page) {
        holder.load?.cancel()
        holder.load = null
        holder.photo = null
        holder.preview = null
        holder.image.showBitmap(null)
        super.onViewRecycled(holder)
    }

    class Page(view: View) : RecyclerView.ViewHolder(view) {
        val image: ZoomablePhotoView = view.requireViewById(R.id.viewer_image)
        val loading: View = view.requireViewById(R.id.viewer_image_loading)
        val message: View = view.requireViewById(R.id.viewer_preview_message)
        var load: Job? = null
        var photo: MediaDocument? = null
        var preview: Bitmap? = null
        var highQuality = false
    }
}
