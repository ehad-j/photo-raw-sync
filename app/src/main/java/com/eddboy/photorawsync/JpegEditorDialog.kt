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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException

internal val MediaDocument.canEditJpeg: Boolean
    get() = !isVideo && !isRaw && (isJpeg || mime.equals("image/jpeg", ignoreCase = true))

internal class JpegEditorDialog : DialogFragment(R.layout.dialog_jpeg_editor) {
    private var quarterTurns = 0
    private val saveSession by lazy { ViewModelProvider(this)[JpegSaveSession::class.java] }
    private lateinit var target: JpegEditTarget
    private var sourceDigest: String? = null
    private var discardDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = requireArguments()
        target = JpegEditTarget(
            checkNotNull(savedInstanceState?.getString(JPEG_URI) ?: args.getString(JPEG_URI)).toUri(),
            checkNotNull(args.getString(JPEG_NAME)),
            GalleryFolder.fromName(args.getString(LOCATION))
        )
        sourceDigest = savedInstanceState?.getString(SOURCE_DIGEST)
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

        val folder = checkNotNull(requireArguments().getString(DESTINATION)).toUri()
        val preview = view.findViewById<ImageView>(R.id.jpeg_editor_preview)
        val loading = view.findViewById<View>(R.id.jpeg_editor_loading)
        val rotate = view.findViewById<View>(R.id.jpeg_editor_rotate)
        val copy = view.findViewById<View>(R.id.jpeg_editor_save_copy)
        val save = view.findViewById<View>(R.id.jpeg_editor_save)
        val cancel = view.findViewById<View>(R.id.jpeg_editor_cancel)
        val status = view.findViewById<TextView>(R.id.jpeg_editor_save_status)
        val context = requireContext().applicationContext
        var previewReady = false

        fun showSaveState(state: JpegSaveState?) {
            val saving = state is JpegSaveState.Saving
            rotate.isEnabled = previewReady && !saving
            copy.isEnabled = previewReady && !saving
            save.isEnabled = previewReady && !saving && quarterTurns != 0
            cancel.isEnabled = !saving
            val message = when (state) {
                is JpegSaveState.Saving -> if (state.overwrite) R.string.jpeg_editor_saving else R.string.jpeg_editor_saving_copy
                is JpegSaveState.Failed -> state.message
                else -> null
            }
            status.isVisible = message != null
            message?.let(status::setText)
        }

        preview.contentDescription = target.name
        preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview(preview) }
        cancel.setOnClickListener { requestClose() }
        rotate.setOnClickListener {
            quarterTurns = (quarterTurns + 1) % 4
            fitPreview(preview)
            showSaveState(saveSession.state.value)
        }
        copy.setOnClickListener {
            sourceDigest?.let { saveSession.save(context, folder, target, quarterTurns, it, overwrite = false) }
        }
        save.setOnClickListener {
            sourceDigest?.let { saveSession.save(context, folder, target, quarterTurns, it, overwrite = true) }
        }
        saveSession.state.observe(viewLifecycleOwner) { state ->
            showSaveState(state)
            when (state) {
                is JpegSaveState.Saved -> {
                    state.updated?.let(::updateViewerSource)
                    val message = getString(R.string.jpeg_editor_saved, state.name)
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    dismiss()
                }
                is JpegSaveState.Failed -> state.restored?.let(::updateViewerSource)
                else -> Unit
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = JpegEditExport(context).preview(folder, target.uri)
            loading.isVisible = false
            val changed = loaded != null && sourceDigest?.let { it != loaded.digest } == true
            view.findViewById<TextView>(R.id.jpeg_editor_error).apply {
                isVisible = loaded == null || changed
                setText(if (changed) R.string.jpeg_editor_source_changed else R.string.jpeg_editor_open_failed)
            }
            if (loaded != null && !changed) {
                sourceDigest = loaded.digest
                preview.setImageBitmap(loaded.bitmap)
                fitPreview(preview)
                previewReady = true
                showSaveState(saveSession.state.value)
            }
        }
    }

    private fun updateViewerSource(file: MediaDocument) {
        (activity as? ImageViewerActivity)?.onJpegReplaced(target.uri, file)
        target = target.copy(uri = file.uri)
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
        if (saveSession.state.value is JpegSaveState.Saving) return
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
        outState.putString(JPEG_URI, target.uri.toString())
        outState.putString(SOURCE_DIGEST, sourceDigest)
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
        private const val LOCATION = "location"
        private const val SOURCE_DIGEST = "source_digest"

        fun create(folder: Uri, media: MediaDocument) = JpegEditorDialog().apply {
            arguments = bundleOf(
                DESTINATION to folder.toString(),
                JPEG_URI to media.uri.toString(),
                JPEG_NAME to media.name,
                LOCATION to media.galleryFolder.name
            )
        }
    }
}

internal sealed interface JpegSaveState {
    data object Idle : JpegSaveState
    data class Saving(val overwrite: Boolean) : JpegSaveState
    data class Saved(val name: String, val updated: MediaDocument? = null) : JpegSaveState
    data class Failed(@get:StringRes val message: Int, val restored: MediaDocument? = null) : JpegSaveState
}

internal class JpegSaveSession : ViewModel() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableLiveData<JpegSaveState>(JpegSaveState.Idle)
    val state: LiveData<JpegSaveState> = mutableState

    fun save(
        context: Context,
        folder: Uri,
        target: JpegEditTarget,
        quarterTurns: Int,
        digest: String,
        overwrite: Boolean
    ) {
        if (state.value is JpegSaveState.Saving || state.value is JpegSaveState.Saved) return
        mutableState.value = JpegSaveState.Saving(overwrite)
        scope.launch {
            val failure = if (overwrite) R.string.jpeg_editor_save_failed else R.string.jpeg_editor_copy_failed
            mutableState.value = try {
                val export = JpegEditExport(context)
                if (overwrite) {
                    val updated = export.replace(folder, target, quarterTurns, digest)
                    JpegSaveState.Saved(updated.name, updated)
                } else {
                    JpegSaveState.Saved(export.saveCopy(folder, target.uri, quarterTurns, digest))
                }
            } catch (error: GalleryReplacementRolledBack) {
                val restored = error.restored.singleOrNull()?.copy(galleryFolder = target.location)
                JpegSaveState.Failed(failure, restored)
            } catch (_: JpegSourceChanged) {
                JpegSaveState.Failed(R.string.jpeg_editor_source_changed)
            } catch (_: JpegReplaceUnsupported) {
                JpegSaveState.Failed(R.string.jpeg_editor_replace_unsupported)
            } catch (_: JpegExportTooLarge) {
                JpegSaveState.Failed(R.string.jpeg_editor_copy_too_large)
            } catch (_: SecurityException) {
                JpegSaveState.Failed(R.string.jpeg_editor_copy_access_lost)
            } catch (_: IOException) {
                JpegSaveState.Failed(failure)
            } catch (_: SQLiteException) {
                JpegSaveState.Failed(failure)
            } catch (_: UnsupportedOperationException) {
                JpegSaveState.Failed(failure)
            }
        }
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }
}
