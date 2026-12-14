package com.eddboy.photorawsync

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.IOException

internal class FujiFullscreenPreview(
    context: Context,
    private val bitmap: Bitmap,
    private val imageDescription: String,
    private val loadFullResolution: (suspend () -> Bitmap?)?,
    private val savePair: suspend () -> Unit,
    private val saveCopy: suspend () -> String
) : AppCompatDialog(context, R.style.Theme_PhotoRawSync_Viewer) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(R.string.fuji_preview)
        setContentView(R.layout.dialog_fuji_preview)

        val screen = checkNotNull(findViewById<FrameLayout>(R.id.fuji_preview_screen))
        val image = checkNotNull(screen.findViewById<ZoomablePhotoView>(R.id.fuji_preview_image))
        val controls = checkNotNull(screen.findViewById<View>(R.id.fuji_preview_controls))
        val close = checkNotNull(controls.findViewById<View>(R.id.fuji_preview_close))
        val hq = checkNotNull(controls.findViewById<MaterialButton>(R.id.fuji_preview_hq))
        val footer = checkNotNull(screen.findViewById<View>(R.id.fuji_preview_footer))
        bindSaveActions(footer, close)
        image.contentDescription = imageDescription
        image.showBitmap(bitmap)
        close.setOnClickListener { dismiss() }
        bindQualityButton(hq, image)

        val margin = (controls.layoutParams as FrameLayout.LayoutParams).topMargin
        val horizontalPadding = footer.paddingLeft
        val bottomPadding = footer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(screen) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            image.updateLayoutParams<FrameLayout.LayoutParams> {
                setMargins(cutout.left, cutout.top, cutout.right, cutout.bottom)
            }
            val safe = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            controls.updateLayoutParams<FrameLayout.LayoutParams> {
                topMargin = margin + safe.top
                marginEnd = margin + if (screen.layoutDirection == View.LAYOUT_DIRECTION_RTL) safe.left else safe.right
            }
            footer.updatePadding(
                left = horizontalPadding + safe.left,
                right = horizontalPadding + safe.right,
                bottom = bottomPadding + safe.bottom
            )
            insets
        }
        window?.let { previewWindow ->
            WindowCompat.setDecorFitsSystemWindows(previewWindow, false)
            previewWindow.attributes = previewWindow.attributes.apply {
                layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun bindSaveActions(footer: View, close: View) {
        val save = checkNotNull(footer.findViewById<View>(R.id.fuji_save))
        val copy = checkNotNull(footer.findViewById<View>(R.id.fuji_save_copy))
        val status = checkNotNull(footer.findViewById<TextView>(R.id.fuji_save_status))
        fun runSave(asCopy: Boolean) {
            save.isEnabled = false
            copy.isEnabled = false
            close.isEnabled = false
            setCancelable(false)
            status.setText(if (asCopy) R.string.fuji_saving else R.string.fuji_saving_pair)
            status.isVisible = true
            lifecycleScope.launch {
                try {
                    if (asCopy) status.text = context.getString(R.string.fuji_saved, saveCopy()) else savePair()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: FujiExportException) {
                    status.setText(error.messageResource)
                } catch (error: IOException) {
                    if (asCopy) status.setText(R.string.fuji_save_copy_failed)
                    else status.text = context.getString(R.string.fuji_save_pair_failed, error.message.orEmpty())
                } catch (_: SecurityException) {
                    status.setText(R.string.fuji_save_folder_access_lost)
                } finally {
                    save.isEnabled = true
                    copy.isEnabled = true
                    close.isEnabled = true
                    setCancelable(true)
                }
            }
        }
        save.setOnClickListener { runSave(asCopy = false) }
        copy.setOnClickListener { runSave(asCopy = true) }
    }

    private fun bindQualityButton(button: MaterialButton, image: ZoomablePhotoView) {
        val load = loadFullResolution
        button.isVisible = load != null
        if (load == null) return

        button.setOnClickListener {
            if (!button.isChecked) {
                image.showBitmap(bitmap, preserveZoom = true)
                return@setOnClickListener
            }

            button.isEnabled = false
            lifecycleScope.launch {
                val full = load()
                button.isEnabled = true
                if (full == null) {
                    button.isChecked = false
                    Toast.makeText(context, R.string.viewer_hq_unavailable, Toast.LENGTH_SHORT).show()
                } else {
                    image.showBitmap(full, preserveZoom = true)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        window?.let { previewWindow ->
            previewWindow.setLayout(MATCH_PARENT, MATCH_PARENT)
            WindowCompat.getInsetsController(previewWindow, previewWindow.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}
