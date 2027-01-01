package com.eddboy.photorawsync

import android.app.Dialog
import android.content.Context
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialog
import androidx.core.graphics.scale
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
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

internal val MediaDocument.canEditJpeg: Boolean
    get() = !isVideo && !isRaw && (isJpeg || mime.equals("image/jpeg", ignoreCase = true))

internal class JpegEditorDialog : DialogFragment(R.layout.dialog_jpeg_editor) {
    internal enum class ToolMode { NONE, CROP, STRAIGHTEN, LIGHT, COLOR }

    private val operations = mutableListOf<JpegEditOperation>()
    private val saveSession by lazy { ViewModelProvider(this)[JpegSaveSession::class.java] }
    private lateinit var target: JpegEditTarget
    private var sourceDigest: String? = null
    private var discardDialog: AlertDialog? = null
    private var previewSource: Bitmap? = null
    private var previewShown: Bitmap? = null
    private var toolMode = ToolMode.NONE
    private var cropDraft: RectF? = null
    private var pendingRatio = R.id.jpeg_editor_ratio_original
    private var pendingAngle = 0f
    private var exitToolMode: (() -> Unit)? = null
    private val previewSync = Any()
    private var tonePreviewJob: Job? = null
    private var tonePreviewWanted = 0
    private var tonePreviewShown = 0
    private var tonePreviewDraft: List<JpegEditOperation>? = null
    private var toneDraftSource: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = requireArguments()
        target = JpegEditTarget(
            checkNotNull(savedInstanceState?.getString(JPEG_URI) ?: args.getString(JPEG_URI)).toUri(),
            checkNotNull(args.getString(JPEG_NAME)),
            GalleryFolder.fromName(args.getString(LOCATION))
        )
        sourceDigest = savedInstanceState?.getString(SOURCE_DIGEST)
        savedInstanceState?.getStringArrayList(OPERATIONS)
            ?.mapNotNull(::decodeJpegOperation)
            ?.let(operations::addAll)
        toolMode = savedInstanceState?.getString(TOOL_MODE)?.let { name ->
            runCatching { ToolMode.valueOf(name) }.getOrNull()
        } ?: ToolMode.NONE
        savedInstanceState?.getFloatArray(CROP_DRAFT)?.takeIf { it.size == 4 }
            ?.let { cropDraft = RectF(it[0], it[1], it[2], it[3]) }
        pendingRatio = savedInstanceState?.getInt(PENDING_RATIO) ?: R.id.jpeg_editor_ratio_original
        pendingAngle = savedInstanceState?.getFloat(PENDING_ANGLE) ?: 0f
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
        val overlay = view.findViewById<CropOverlayView>(R.id.jpeg_editor_crop_overlay)
        val loading = view.findViewById<View>(R.id.jpeg_editor_loading)
        val normalControls = view.findViewById<LinearLayout>(R.id.jpeg_editor_normal_controls)
        val cropControls = view.findViewById<LinearLayout>(R.id.jpeg_editor_crop_controls)
        val straightenControls = view.findViewById<LinearLayout>(R.id.jpeg_editor_straighten_controls)
        val rotate = view.findViewById<View>(R.id.jpeg_editor_rotate)
        val crop = view.findViewById<View>(R.id.jpeg_editor_crop)
        val flip = view.findViewById<View>(R.id.jpeg_editor_flip)
        val straighten = view.findViewById<View>(R.id.jpeg_editor_straighten)
        val undo = view.findViewById<View>(R.id.jpeg_editor_undo)
        val reset = view.findViewById<View>(R.id.jpeg_editor_reset)
        val copy = view.findViewById<View>(R.id.jpeg_editor_save_copy)
        val save = view.findViewById<View>(R.id.jpeg_editor_save)
        val cancel = view.findViewById<View>(R.id.jpeg_editor_cancel)
        val ratios = view.findViewById<MaterialButtonToggleGroup>(R.id.jpeg_editor_crop_ratios)
        val cropCancel = view.findViewById<View>(R.id.jpeg_editor_crop_cancel)
        val cropApply = view.findViewById<View>(R.id.jpeg_editor_crop_apply)
        val slider = view.findViewById<Slider>(R.id.jpeg_editor_straighten_slider)
        val straightenCancel = view.findViewById<View>(R.id.jpeg_editor_straighten_cancel)
        val straightenApply = view.findViewById<View>(R.id.jpeg_editor_straighten_apply)
        val light = view.findViewById<View>(R.id.jpeg_editor_light)
        val color = view.findViewById<View>(R.id.jpeg_editor_color)
        val compare = view.findViewById<View>(R.id.jpeg_editor_compare)
        val lightControls = view.findViewById<LinearLayout>(R.id.jpeg_editor_light_controls)
        val colorControls = view.findViewById<LinearLayout>(R.id.jpeg_editor_color_controls)
        val lightDone = view.findViewById<View>(R.id.jpeg_editor_light_done)
        val colorDone = view.findViewById<View>(R.id.jpeg_editor_color_done)
        val lightSliders = listOf(
            view.findViewById<Slider>(R.id.jpeg_editor_light_exposure_slider),
            view.findViewById<Slider>(R.id.jpeg_editor_light_contrast_slider),
            view.findViewById<Slider>(R.id.jpeg_editor_light_highlights_slider),
            view.findViewById<Slider>(R.id.jpeg_editor_light_shadows_slider)
        )
        val colorSliders = listOf(
            view.findViewById<Slider>(R.id.jpeg_editor_color_warmth_slider),
            view.findViewById<Slider>(R.id.jpeg_editor_color_tint_slider),
            view.findViewById<Slider>(R.id.jpeg_editor_color_saturation_slider)
        )
        val status = view.findViewById<TextView>(R.id.jpeg_editor_save_status)
        val context = requireContext().applicationContext
        slider.valueFrom = STRAIGHTEN_RANGE_MIN
        slider.valueTo = STRAIGHTEN_RANGE_MAX
        slider.stepSize = STRAIGHTEN_STEP
        lightSliders[0].valueFrom = -LIGHT_EXPOSURE_RANGE
        lightSliders[0].valueTo = LIGHT_EXPOSURE_RANGE
        for (index in 1 until lightSliders.size) {
            lightSliders[index].valueFrom = -LIGHT_SLIDER_RANGE
            lightSliders[index].valueTo = LIGHT_SLIDER_RANGE
        }
        lightSliders.forEach { it.stepSize = LIGHT_SLIDER_STEP }
        colorSliders.forEach {
            it.valueFrom = -COLOR_SLIDER_RANGE
            it.valueTo = COLOR_SLIDER_RANGE
            it.stepSize = COLOR_SLIDER_STEP
        }
        val lightGestureStart = floatArrayOf(0f, 0f, 0f, 0f)
        val colorGestureStart = floatArrayOf(0f, 0f, 0f)
        val tonePanels = listOf(
            TonePanel(
                ToolMode.LIGHT, light, lightControls, lightDone, lightSliders, lightGestureStart,
                ::jpegLightTotals
            ) { deltas -> JpegEditOperation.Light(deltas[0], deltas[1], deltas[2], deltas[3]) },
            TonePanel(
                ToolMode.COLOR, color, colorControls, colorDone, colorSliders, colorGestureStart,
                ::jpegColorTotals
            ) { deltas -> JpegEditOperation.Color(deltas[0], deltas[1], deltas[2]) }
        )
        var previewReady = false
        var tonePreviewLoopRunning = false
        var toneDraftShown = false

        /** Invalidates any in-flight preview render; the loop keeps its version monotonic so a new request can never collide with a stale render. */
        fun cancelTonePreview() {
            tonePreviewWanted++
            tonePreviewDraft = null
            toneDraftShown = false
        }

        fun refreshControls() {
            val state = saveSession.state.value
            val saving = state is JpegSaveState.Saving
            val idle = previewReady && !saving && toolMode == ToolMode.NONE
            rotate.isEnabled = idle
            crop.isEnabled = idle
            flip.isEnabled = idle
            straighten.isEnabled = idle
            tonePanels.forEach { panel ->
                panel.button.isEnabled = idle
                panel.controls.isVisible = toolMode == panel.mode
            }
            compare.isEnabled = idle && operations.isNotEmpty()
            undo.isEnabled = idle && operations.isNotEmpty()
            reset.isEnabled = idle && operations.isNotEmpty()
            copy.isEnabled = idle
            save.isEnabled = idle && operations.isNotEmpty()
            cancel.isEnabled = !saving
            normalControls.isVisible = toolMode == ToolMode.NONE
            cropControls.isVisible = toolMode == ToolMode.CROP
            straightenControls.isVisible = toolMode == ToolMode.STRAIGHTEN
            val message = when (state) {
                is JpegSaveState.Saving -> if (state.overwrite) R.string.jpeg_editor_saving else R.string.jpeg_editor_saving_copy
                is JpegSaveState.Failed -> state.message
                else -> null
            }
            status.isVisible = message != null
            message?.let(status::setText)
        }

        fun displayedImageRect(): RectF {
            val drawable = preview.drawable ?: return RectF()
            val width = drawable.intrinsicWidth.toFloat()
            val height = drawable.intrinsicHeight.toFloat()
            val corners = floatArrayOf(0f, 0f, width, 0f, width, height, 0f, height)
            preview.imageMatrix.mapPoints(corners)
            var left = corners[0]
            var top = corners[1]
            var right = corners[0]
            var bottom = corners[1]
            for (index in corners.indices) {
                if (index % 2 == 0) {
                    left = minOf(left, corners[index])
                    right = maxOf(right, corners[index])
                } else {
                    top = minOf(top, corners[index])
                    bottom = maxOf(bottom, corners[index])
                }
            }
            return RectF(left, top, right, bottom)
        }

        fun tiltPreview(angle: Float) {
            val drawable = preview.drawable ?: return
            if (preview.width == 0 || preview.height == 0) return
            val transform = jpegStraightenTransform(drawable.intrinsicWidth, drawable.intrinsicHeight, angle)
            val bounds = RectF(0f, 0f, transform.width.toFloat(), transform.height.toFloat())
            val viewport = RectF(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
            val fit = Matrix().apply { setRectToRect(bounds, viewport, Matrix.ScaleToFit.CENTER) }
            transform.matrix.postConcat(fit)
            preview.imageMatrix = transform.matrix
        }

        fun syncCropOverlay() {
            val drawable = preview.drawable ?: return
            if (preview.width == 0 || preview.height == 0) return
            val restore = cropDraft
            overlay.setImageRect(displayedImageRect())
            val ratio = ratioForId(pendingRatio)
            overlay.setRatio(ratio)
            if (restore != null) {
                overlay.setCropRectNormalized(restore)
            } else if (ratio == null) {
                overlay.resetToFullCrop()
            }
        }

        fun fitPreview() {
            val drawable = preview.drawable ?: return
            if (preview.width == 0 || preview.height == 0) return
            val bounds = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
            val viewport = RectF(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
            preview.imageMatrix = Matrix().apply { setRectToRect(bounds, viewport, Matrix.ScaleToFit.CENTER) }
            when (toolMode) {
                ToolMode.CROP -> syncCropOverlay()
                ToolMode.STRAIGHTEN -> tiltPreview(slider.value)
                ToolMode.LIGHT, ToolMode.COLOR, ToolMode.NONE -> Unit
            }
        }

        fun commit(operation: JpegEditOperation): Boolean {
            val source = previewSource ?: return false
            cancelTonePreview()
            val rendered = try {
                renderJpegEdit(source, operations + operation, jpegEditPixelBudget(context))
            } catch (_: JpegExportTooLarge) {
                status.isVisible = true
                status.setText(R.string.jpeg_editor_copy_too_large)
                return false
            } catch (_: OutOfMemoryError) {
                status.isVisible = true
                status.setText(R.string.jpeg_editor_copy_too_large)
                return false
            }
            operations.add(operation)
            if (previewShown !== previewSource) previewShown?.recycle()
            previewShown = rendered
            preview.setImageBitmap(rendered)
            fitPreview()
            refreshControls()
            return true
        }

        fun rerender(updated: List<JpegEditOperation>) {
            val source = previewSource ?: return
            cancelTonePreview()
            val rendered = try {
                renderJpegEdit(source, updated, jpegEditPixelBudget(context))
            } catch (_: JpegExportTooLarge) {
                return
            } catch (_: OutOfMemoryError) {
                return
            }
            operations.clear()
            operations.addAll(updated)
            if (previewShown !== previewSource) previewShown?.recycle()
            previewShown = rendered
            preview.setImageBitmap(rendered)
            fitPreview()
            refreshControls()
        }

        fun beginCropMode() {
            toolMode = ToolMode.CROP
            overlay.isVisible = true
            fitPreview()
            refreshControls()
        }

        fun endCropMode() {
            toolMode = ToolMode.NONE
            cropDraft = null
            overlay.isVisible = false
            fitPreview()
            refreshControls()
        }

        fun beginStraightenMode() {
            toolMode = ToolMode.STRAIGHTEN
            slider.value = pendingAngle
            fitPreview()
            refreshControls()
        }

        fun endStraightenMode() {
            toolMode = ToolMode.NONE
            pendingAngle = 0f
            fitPreview()
            refreshControls()
        }

        fun beginToneMode(panel: TonePanel) {
            toolMode = panel.mode
            val totals = panel.totals(operations)
            panel.sliders.forEachIndexed { channel, slider ->
                slider.value = totals[channel]
                panel.gestureStart[channel] = slider.value
            }
            refreshControls()
        }

        fun endToneMode() {
            cancelTonePreview()
            synchronized(previewSync) {
                toneDraftSource?.recycle()
                toneDraftSource = null
            }
            toolMode = ToolMode.NONE
            refreshControls()
        }

        /**
         * Renders the committed operations plus the in-flight slider delta from the downsampled
         * draft. Rapid drags coalesce into one loop that only renders the latest value, and stale
         * results are dropped before they reach the preview.
         */
        fun requestTonePreview(panel: TonePanel, channel: Int) {
            if (toolMode != panel.mode) return
            if (previewSource == null) return
            val delta = panel.sliders[channel].value - panel.gestureStart[channel]
            if (abs(delta) < TONE_COMMIT_EPSILON) return
            if (tonePreviewSource() == null) return
            val deltas = FloatArray(panel.sliders.size)
            deltas[channel] = delta
            tonePreviewDraft = operations.toList() + panel.operationAt(deltas)
            tonePreviewWanted++
            if (tonePreviewLoopRunning) return
            tonePreviewLoopRunning = true
            tonePreviewJob = viewLifecycleOwner.lifecycleScope.launch {
                try {
                    while (isActive) {
                        val version = tonePreviewWanted
                        if (version <= tonePreviewShown) break
                        val draft = tonePreviewDraft ?: break
                        val rendered = withContext(Dispatchers.Default) {
                            synchronized(previewSync) {
                                val renderSource = toneDraftSource ?: previewSource
                                if (renderSource == null) return@synchronized null
                                try {
                                    renderJpegEdit(renderSource, draft, jpegEditPixelBudget(context))
                                } catch (_: JpegExportTooLarge) {
                                    null
                                } catch (_: OutOfMemoryError) {
                                    null
                                }
                            }
                        }
                        if (rendered == null || !isActive) {
                            rendered?.recycle()
                            break
                        }
                        if (version != tonePreviewWanted || tonePreviewDraft == null) {
                            rendered.recycle()
                            continue
                        }
                        if (previewShown !== previewSource) previewShown?.recycle()
                        previewShown = rendered
                        preview.setImageBitmap(rendered)
                        fitPreview()
                        tonePreviewShown = version
                        toneDraftShown = true
                    }
                } finally {
                    tonePreviewLoopRunning = false
                }
            }
        }

        /** Commits one slider gesture as a single undo entry; repeated drags accumulate deltas. */
        fun commitToneGesture(panel: TonePanel, channel: Int) {
            val slider = panel.sliders[channel]
            val delta = slider.value - panel.gestureStart[channel]
            if (abs(delta) < TONE_COMMIT_EPSILON) {
                panel.gestureStart[channel] = slider.value
                // Earlier movement in this gesture may have shown a live draft; restore the committed preview.
                if (toneDraftShown) rerender(operations.toList())
                return
            }
            val deltas = FloatArray(panel.sliders.size)
            deltas[channel] = delta
            if (commit(panel.operationAt(deltas))) {
                panel.gestureStart[channel] = slider.value
            } else {
                slider.value = panel.gestureStart[channel]
                rerender(operations.toList())
            }
        }

        exitToolMode = {
            when (toolMode) {
                ToolMode.CROP -> endCropMode()
                ToolMode.STRAIGHTEN -> endStraightenMode()
                ToolMode.LIGHT, ToolMode.COLOR -> endToneMode()
                ToolMode.NONE -> Unit
            }
        }

        preview.contentDescription = target.name
        preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview() }
        overlay.onCropChanged = { cropDraft = overlay.normalizedCrop() }
        cancel.setOnClickListener { requestClose() }
        rotate.setOnClickListener { commit(JpegEditOperation.RotateQuarter) }
        flip.setOnClickListener { commit(JpegEditOperation.FlipHorizontal) }
        undo.setOnClickListener { rerender(operations.dropLast(1)) }
        reset.setOnClickListener { rerender(emptyList()) }
        crop.setOnClickListener { beginCropMode() }
        straighten.setOnClickListener { beginStraightenMode() }
        tonePanels.forEach { panel ->
            panel.button.setOnClickListener { beginToneMode(panel) }
            panel.done.setOnClickListener { endToneMode() }
        }
        ratios.check(pendingRatio)
        ratios.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                pendingRatio = checkedId
                if (toolMode == ToolMode.CROP) overlay.setRatio(ratioForId(checkedId))
            }
        }
        cropCancel.setOnClickListener { endCropMode() }
        cropApply.setOnClickListener {
            val bounds = overlay.normalizedCrop()
            if (isFullCrop(bounds) || commit(JpegEditOperation.Crop(bounds))) endCropMode()
        }
        slider.addOnChangeListener { _, value, _ ->
            if (toolMode == ToolMode.STRAIGHTEN) {
                pendingAngle = value
                tiltPreview(value)
            }
        }
        straightenCancel.setOnClickListener { endStraightenMode() }
        straightenApply.setOnClickListener {
            val angle = slider.value
            if (angle == 0f) {
                endStraightenMode()
            } else if (commit(JpegEditOperation.Straighten(angle))) {
                endStraightenMode()
            } else {
                fitPreview()
            }
        }
        tonePanels.forEach { panel ->
            panel.sliders.forEachIndexed { channel, slider ->
                slider.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> panel.gestureStart[channel] = slider.value
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> commitToneGesture(panel, channel)
                    }
                    false
                }
                slider.addOnChangeListener { _, _, fromUser ->
                    if (fromUser) requestTonePreview(panel, channel)
                }
            }
        }
        compare.setOnTouchListener { _, event ->
            val source = previewSource
            if (source == null) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelTonePreview()
                    preview.setImageBitmap(source)
                    fitPreview()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    preview.setImageBitmap(previewShown ?: source)
                    fitPreview()
                    true
                }
                else -> false
            }
        }
        copy.setOnClickListener {
            sourceDigest?.let { saveSession.save(context, folder, target, operations.toList(), it, overwrite = false) }
        }
        save.setOnClickListener {
            sourceDigest?.let { saveSession.save(context, folder, target, operations.toList(), it, overwrite = true) }
        }
        saveSession.state.observe(viewLifecycleOwner) { state ->
            refreshControls()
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
                previewSource = loaded.bitmap
                // Reopen a saved draft by replaying its committed operations over the fresh decode.
                val rendered = runCatching {
                    renderJpegEdit(loaded.bitmap, operations, jpegEditPixelBudget(context))
                }.getOrDefault(loaded.bitmap)
                previewShown = rendered
                preview.setImageBitmap(rendered)
                fitPreview()
                previewReady = true
                refreshControls()
                when (toolMode) {
                    ToolMode.CROP -> beginCropMode()
                    ToolMode.STRAIGHTEN -> beginStraightenMode()
                    ToolMode.LIGHT, ToolMode.COLOR -> beginToneMode(tonePanels.single { it.mode == toolMode })
                    ToolMode.NONE -> Unit
                }
            }
        }
    }

    private fun isFullCrop(bounds: RectF): Boolean =
        bounds.left <= FULL_CROP_EPSILON && bounds.top <= FULL_CROP_EPSILON &&
            bounds.right >= 1f - FULL_CROP_EPSILON && bounds.bottom >= 1f - FULL_CROP_EPSILON

    private fun ratioForId(id: Int): Float? = when (id) {
        R.id.jpeg_editor_ratio_square -> 1f
        R.id.jpeg_editor_ratio_4_3 -> 4f / 3f
        R.id.jpeg_editor_ratio_16_9 -> 16f / 9f
        else -> null
    }

    /** Returns the bitmap live tone previews render from: the source when small enough, else a cached downscale. */
    private fun tonePreviewSource(): Bitmap? {
        toneDraftSource?.let { return it }
        val source = previewSource ?: return null
        val longEdge = maxOf(source.width, source.height)
        if (longEdge <= TONE_DRAFT_EDGE) return source
        val scale = TONE_DRAFT_EDGE.toFloat() / longEdge
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        return runCatching { source.scale(width, height) }
            .onSuccess { toneDraftSource = it }
            .getOrNull()
    }

    private fun updateViewerSource(file: MediaDocument) {
        (activity as? ImageViewerActivity)?.onJpegReplaced(target.uri, file)
        target = target.copy(uri = file.uri)
    }

    private fun requestClose() {
        if (saveSession.state.value is JpegSaveState.Saving) return
        exitToolMode?.invoke()
        if (operations.isEmpty()) {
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
        outState.putStringArrayList(OPERATIONS, ArrayList(operations.map(JpegEditOperation::encode)))
        outState.putString(TOOL_MODE, toolMode.name)
        cropDraft?.let { outState.putFloatArray(CROP_DRAFT, floatArrayOf(it.left, it.top, it.right, it.bottom)) }
        outState.putInt(PENDING_RATIO, pendingRatio)
        outState.putFloat(PENDING_ANGLE, pendingAngle)
        outState.putString(JPEG_URI, target.uri.toString())
        outState.putString(SOURCE_DIGEST, sourceDigest)
    }

    override fun onDestroyView() {
        exitToolMode = null
        tonePreviewJob?.cancel()
        tonePreviewWanted = 0
        tonePreviewShown = 0
        tonePreviewDraft = null
        tonePreviewJob = null
        discardDialog?.dismiss()
        // A light preview may still be rendering the source on a worker; wait for it before recycling.
        synchronized(previewSync) {
            previewShown?.recycle()
            if (previewSource !== previewShown) previewSource?.recycle()
            toneDraftSource?.recycle()
            toneDraftSource = null
            previewSource = null
            previewShown = null
        }
        super.onDestroyView()
    }

    companion object {
        const val TAG = "jpeg_editor"
        private const val JPEG_URI = "jpeg_uri"
        private const val DESTINATION = "destination"
        private const val JPEG_NAME = "jpeg_name"
        private const val LOCATION = "location"
        private const val SOURCE_DIGEST = "source_digest"
        private const val OPERATIONS = "operations"
        private const val TOOL_MODE = "tool_mode"
        private const val CROP_DRAFT = "crop_draft"
        private const val PENDING_RATIO = "pending_ratio"
        private const val PENDING_ANGLE = "pending_angle"
        const val STRAIGHTEN_RANGE_MIN = -45f
        const val STRAIGHTEN_RANGE_MAX = 45f
        const val STRAIGHTEN_STEP = 0.5f
        const val LIGHT_EXPOSURE_RANGE = 2f
        const val LIGHT_SLIDER_RANGE = 1f
        const val LIGHT_SLIDER_STEP = 0.01f
        const val COLOR_SLIDER_RANGE = 1f
        const val COLOR_SLIDER_STEP = 0.01f
        const val TONE_DRAFT_EDGE = 1024
        private const val TONE_COMMIT_EPSILON = 0.005f
        private const val FULL_CROP_EPSILON = 0.002f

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

/** One slider panel of the editor; its sliders commit tone operations through the shared pipeline. */
private class TonePanel(
    val mode: JpegEditorDialog.ToolMode,
    val button: View,
    val controls: LinearLayout,
    val done: View,
    val sliders: List<Slider>,
    val gestureStart: FloatArray,
    val totals: (List<JpegEditOperation>) -> FloatArray,
    val operationAt: (FloatArray) -> JpegEditOperation
)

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
        operations: List<JpegEditOperation>,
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
                    val updated = export.replace(folder, target, operations, digest)
                    JpegSaveState.Saved(updated.name, updated)
                } else {
                    JpegSaveState.Saved(export.saveCopy(folder, target.uri, operations, digest))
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