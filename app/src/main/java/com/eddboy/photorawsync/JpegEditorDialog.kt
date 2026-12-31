package com.eddboy.photorawsync

import android.app.Dialog
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialog
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

internal val MediaDocument.canEditJpeg: Boolean
    get() = !isVideo && !isRaw && (isJpeg || mime.equals("image/jpeg", ignoreCase = true))

internal class JpegEditorDialog : DialogFragment(R.layout.dialog_jpeg_editor) {
    private var quarterTurns = 0
    private var discardDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        quarterTurns = savedInstanceState?.getInt(ROTATION) ?: 0
        isCancelable = false
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        AppCompatDialog(requireContext(), R.style.Theme_PhotoRawSync_Viewer).apply {
            window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }
            onBackPressedDispatcher.addCallback(this@JpegEditorDialog, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = requestClose()
            })
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(view) { screen, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            screen.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        val arguments = requireArguments()
        // The tree document URI identifies both the approved destination and the JPEG.
        val uri = checkNotNull(arguments.getString(JPEG_URI)).toUri()
        val preview = view.findViewById<ImageView>(R.id.jpeg_editor_preview)
        val loading = view.findViewById<View>(R.id.jpeg_editor_loading)
        val rotate = view.findViewById<View>(R.id.jpeg_editor_rotate)
        preview.contentDescription = arguments.getString(JPEG_NAME)
        preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview(preview) }
        view.findViewById<View>(R.id.jpeg_editor_cancel).setOnClickListener { requestClose() }
        rotate.setOnClickListener {
            quarterTurns = (quarterTurns + 1) % 4
            fitPreview(preview)
        }

        val images = GalleryImages(requireContext().applicationContext)
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = images.jpegEditorPreview(uri)
            loading.isVisible = false
            view.findViewById<View>(R.id.jpeg_editor_error).isVisible = bitmap == null
            if (bitmap != null) {
                preview.setImageBitmap(bitmap)
                fitPreview(preview)
                rotate.isEnabled = true
            }
        }
    }

    private fun fitPreview(preview: ImageView) {
        val drawable = preview.drawable ?: return
        if (preview.width == 0 || preview.height == 0) return
        val rotated = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        val rotation = Matrix().apply { setRotate(quarterTurns * 90f) }
        rotation.mapRect(rotated)
        val viewport = RectF(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
        val fit = Matrix().apply { setRectToRect(rotated, viewport, Matrix.ScaleToFit.CENTER) }
        rotation.postConcat(fit)
        preview.imageMatrix = rotation
    }

    private fun requestClose() {
        if (quarterTurns == 0) {
            dismiss()
        } else if (discardDialog == null) {
            discardDialog = MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.jpeg_editor_discard_title)
                .setNegativeButton(R.string.jpeg_editor_keep_editing, null)
                .setPositiveButton(R.string.jpeg_editor_discard) { _, _ -> dismiss() }
                .setOnDismissListener { discardDialog = null }
                .show()
        }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(ROTATION, quarterTurns)
    }

    override fun onDestroyView() {
        discardDialog?.dismiss()
        super.onDestroyView()
    }

    companion object {
        const val TAG = "jpeg_editor"
        private const val JPEG_URI = "jpeg_uri"
        private const val JPEG_NAME = "jpeg_name"
        private const val ROTATION = "rotation"

        fun create(media: MediaDocument) = JpegEditorDialog().apply {
            arguments = bundleOf(JPEG_URI to media.uri.toString(), JPEG_NAME to media.name)
        }
    }
}
