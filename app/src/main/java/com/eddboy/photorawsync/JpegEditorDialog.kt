package com.eddboy.photorawsync

import android.app.Dialog
import android.content.Context
import android.database.sqlite.SQLiteException
import android.graphics.Matrix
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialog
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.io.IOException

internal val MediaDocument.canEditJpeg: Boolean
    get() = !isVideo && !isRaw && (isJpeg || mime.equals("image/jpeg", ignoreCase = true))

internal class JpegEditorDialog : DialogFragment(R.layout.dialog_jpeg_editor) {
    private var quarterTurns = 0
    private val copySession by lazy { ViewModelProvider(this)[JpegCopySession::class.java] }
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
        val uri = checkNotNull(arguments.getString(JPEG_URI)).toUri()
        val folder = checkNotNull(arguments.getString(DESTINATION)).toUri()
        val preview = view.findViewById<ImageView>(R.id.jpeg_editor_preview)
        val loading = view.findViewById<View>(R.id.jpeg_editor_loading)
        val rotate = view.findViewById<View>(R.id.jpeg_editor_rotate)
        val copy = view.findViewById<View>(R.id.jpeg_editor_save_copy)
        val cancel = view.findViewById<View>(R.id.jpeg_editor_cancel)
        preview.contentDescription = arguments.getString(JPEG_NAME)
        preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview(preview) }
        cancel.setOnClickListener { requestClose() }
        rotate.setOnClickListener {
            quarterTurns = (quarterTurns + 1) % 4
            fitPreview(preview)
        }

        val context = requireContext().applicationContext
        val images = GalleryImages(context)
        val status = view.findViewById<TextView>(R.id.jpeg_editor_copy_status)
        var previewReady = false

        fun showCopyState(state: JpegCopyState?) {
            val saving = state == JpegCopyState.Saving
            rotate.isEnabled = previewReady && !saving
            copy.isEnabled = previewReady && !saving
            cancel.isEnabled = !saving
            val message = when (state) {
                JpegCopyState.Saving -> R.string.jpeg_editor_saving_copy
                is JpegCopyState.Failed -> state.message
                else -> null
            }
            status.isVisible = message != null
            message?.let(status::setText)
        }

        copy.setOnClickListener { copySession.save(context, folder, uri, quarterTurns) }
        copySession.state.observe(viewLifecycleOwner) { state ->
            showCopyState(state)
            if (state is JpegCopyState.Saved) {
                val message = getString(R.string.jpeg_editor_copy_saved, state.name)
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                dismiss()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = images.jpegEditorPreview(uri)
            loading.isVisible = false
            view.findViewById<View>(R.id.jpeg_editor_error).isVisible = bitmap == null
            if (bitmap != null) {
                preview.setImageBitmap(bitmap)
                fitPreview(preview)
                previewReady = true
                showCopyState(copySession.state.value)
            }
        }
    }

    private fun fitPreview(preview: ImageView) {
        val drawable = preview.drawable ?: return
        if (preview.width == 0 || preview.height == 0) return
        val rotated = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        val rotation = jpegRotation(quarterTurns)
        rotation.mapRect(rotated)
        val viewport = RectF(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
        val fit = Matrix().apply { setRectToRect(rotated, viewport, Matrix.ScaleToFit.CENTER) }
        rotation.postConcat(fit)
        preview.imageMatrix = rotation
    }

    private fun requestClose() {
        if (copySession.state.value == JpegCopyState.Saving) return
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
        private const val DESTINATION = "destination"
        private const val JPEG_NAME = "jpeg_name"
        private const val ROTATION = "rotation"

        fun create(folder: Uri, media: MediaDocument) = JpegEditorDialog().apply {
            arguments = bundleOf(DESTINATION to folder.toString(), JPEG_URI to media.uri.toString(), JPEG_NAME to media.name)
        }
    }
}

internal sealed interface JpegCopyState {
    data object Idle : JpegCopyState
    data object Saving : JpegCopyState
    data class Saved(val name: String) : JpegCopyState
    data class Failed(@get:StringRes val message: Int) : JpegCopyState
}

internal class JpegCopySession : ViewModel() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableLiveData<JpegCopyState>(JpegCopyState.Idle)
    val state: LiveData<JpegCopyState> = mutableState

    fun save(context: Context, folder: Uri, uri: Uri, quarterTurns: Int) {
        if (state.value == JpegCopyState.Saving || state.value is JpegCopyState.Saved) return
        mutableState.value = JpegCopyState.Saving
        scope.launch {
            mutableState.value = try {
                JpegCopyState.Saved(JpegEditExport(context).saveCopy(folder, uri, quarterTurns))
            } catch (_: JpegExportTooLarge) {
                JpegCopyState.Failed(R.string.jpeg_editor_copy_too_large)
            } catch (_: SecurityException) {
                JpegCopyState.Failed(R.string.jpeg_editor_copy_access_lost)
            } catch (_: IOException) {
                JpegCopyState.Failed(R.string.jpeg_editor_copy_failed)
            } catch (_: SQLiteException) {
                JpegCopyState.Failed(R.string.jpeg_editor_copy_failed)
            } catch (_: UnsupportedOperationException) {
                JpegCopyState.Failed(R.string.jpeg_editor_copy_failed)
            }
        }
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }
}
