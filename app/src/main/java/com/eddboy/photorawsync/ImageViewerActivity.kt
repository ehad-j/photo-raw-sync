package com.eddboy.photorawsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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
                images.list(folder)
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
            val adapter = ViewerAdapter(photos, images, scope, prefersRaw = { preferRaw }) {
                showControls(!controlsVisible)
            }
            pager.adapter = adapter
            pager.setCurrentItem(index, false)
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
                override fun onPageSelected(position: Int) = showPhoto(photos, position)
            }.also(pager::registerOnPageChangeCallback)
        }
    }

    private fun showPhoto(photos: List<GalleryPhoto>, position: Int) {
        val photo = photos[position]
        val version = photo.variant(preferRaw)
        currentPhoto = version.uri
        findViewById<View>(R.id.viewer_format).isVisible = photo.rawAlternative != null
        findViewById<TextView>(R.id.viewer_name).text = version.name
        findViewById<TextView>(R.id.viewer_position).text =
            getString(R.string.viewer_position, position + 1, photos.size)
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
    }

    override fun onDestroy() {
        pageChanges?.let(pager::unregisterOnPageChangeCallback)
        pager.adapter = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val FOLDER = "destination_folder"
        private const val CURRENT_PHOTO = "current_photo"
        private const val CONTROLS_VISIBLE = "controls_visible"
        private const val PREFER_RAW = "prefer_raw"

        internal fun intent(context: Context, folder: Uri, photo: Uri): Intent =
            Intent(context, ImageViewerActivity::class.java).putExtra(FOLDER, folder).setData(photo)
    }
}

private class ViewerAdapter(
    private val photos: List<GalleryPhoto>,
    private val images: GalleryImages,
    private val scope: CoroutineScope,
    private val prefersRaw: () -> Boolean,
    private val onPhotoTap: () -> Unit
) : RecyclerView.Adapter<ViewerAdapter.Page>() {
    override fun getItemCount(): Int = photos.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Page =
        Page(LayoutInflater.from(parent.context).inflate(R.layout.item_viewer_photo, parent, false)).apply {
            image.setOnClickListener { onPhotoTap() }
        }

    override fun onBindViewHolder(holder: Page, position: Int) {
        val photo = photos[position].variant(prefersRaw())
        if (holder.photo == photo) return
        holder.load?.cancel()
        holder.photo = photo
        holder.image.contentDescription = photo.name
        holder.image.showBitmap(null)
        holder.loading.isVisible = true
        holder.message.isVisible = false
        holder.load = scope.launch {
            val bitmap = images.preview(photo)
            holder.loading.isVisible = false
            holder.message.isVisible = bitmap == null
            holder.image.showBitmap(bitmap)
        }
    }

    override fun onViewRecycled(holder: Page) {
        holder.load?.cancel()
        holder.load = null
        holder.photo = null
        holder.image.showBitmap(null)
        super.onViewRecycled(holder)
    }

    class Page(view: View) : RecyclerView.ViewHolder(view) {
        val image: ZoomablePhotoView = view.requireViewById(R.id.viewer_image)
        val loading: View = view.requireViewById(R.id.viewer_image_loading)
        val message: View = view.requireViewById(R.id.viewer_preview_message)
        var load: Job? = null
        var photo: MediaDocument? = null
    }
}
