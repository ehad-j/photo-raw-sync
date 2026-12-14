package com.eddboy.photorawsync

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.google.android.material.sidesheet.SideSheetDialog
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

internal class FujiDevelopmentSheet(
    private val activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val folder: Uri,
    private val raf: MediaDocument,
    private val onSave: suspend (File, FujiSavedEdit) -> Unit,
    private val onDismiss: () -> Unit
) {
    private data class Option(
        val key: String,
        val label: String,
        val settings: FujiDevelopmentSettings
    )

    private data class Row(val text: String, val option: Option? = null) {
        override fun toString() = text
    }

    private val exporter = FujiJpegExporter(activity)
    private val dialog = SideSheetDialog(activity)
    private val content = LayoutInflater.from(dialog.context).inflate(R.layout.sheet_fuji_development, null)
    private val picker = content.findViewById<MaterialAutoCompleteTextView>(R.id.fuji_look)
    private val recipeStatus = content.findViewById<TextView>(R.id.fuji_recipe_status)
    private val adjustmentPanel = FujiAdjustmentPanel(
        content.findViewById<LinearLayout>(R.id.fuji_adjustments), ::changeAdjustment
    )
    private val refreshButton = content.findViewById<View>(R.id.fuji_refresh_recipes)
    private val previewButton = content.findViewById<View>(R.id.fuji_preview)
    private val renderStatus = content.findViewById<TextView>(R.id.fuji_render_status)
    private val renderProgress = content.findViewById<View>(R.id.fuji_render_progress)
    private val builtIns = FujiFilmSimulation.entries.map {
        Option(it.name, activity.getString(it.label), it.settings())
    }
    private var asShot: FujiAsShotProfile? = null
    private var cameraRecipes = emptyList<FujiCameraRecipe>()
    private var overrides = emptyMap<Int, Int>()
    private var selected: Option? = null
    private var selectionToRestore: String? = null
    private var restoringEditor = false
    private var cachedJpeg: File? = null
    private var readingRecipes = false
    private var recipeJob: Job? = null
    private var renderJob: Job? = null
    private var previewDialog: FujiFullscreenPreview? = null

    val selectionKey: String? get() = selected?.key ?: selectionToRestore

    val savedAdjustments: IntArray get() = overrides.flatMap { (cell, value) -> listOf(cell, value) }.toIntArray()

    fun show(restoredSelection: String?, restoredAdjustments: IntArray?) {
        restoringEditor = restoredAdjustments != null
        selectionToRestore = restoredSelection
        overrides = restoredAdjustments?.toList()?.chunked(2)?.mapNotNull {
            if (it.size == 2) it[0] to it[1] else null
        }?.toMap().orEmpty()
        dialog.setContentView(content)
        dialog.setOnDismissListener {
            recipeJob?.cancel()
            renderJob?.cancel()
            previewDialog?.dismiss()
            adjustmentPanel.dismiss()
            clearCachedJpeg()
            onDismiss()
        }
        content.findViewById<View>(R.id.fuji_close_editor).setOnClickListener { dismiss() }
        refreshButton.setOnClickListener { loadSettings() }
        previewButton.setOnClickListener { renderPreview() }
        setRendering(false)
        dialog.show()
        // Keep a strip of the photo visible on the cover display and cap the width on the inner display.
        val widthDp = activity.resources.configuration.screenWidthDp
        (content.parent as? View)?.updateLayoutParams<ViewGroup.LayoutParams> {
            width = dp((widthDp - 40).coerceIn(160, 340))
        }
        loadSettings()
    }

    fun dismiss() = dialog.dismiss()

    private fun updateOptions() {
        val original = asShot ?: return
        val match = original.matchingRecipe(cameraRecipes)
        val label = match?.let {
            activity.getString(R.string.fuji_as_shot_recipe, recipeLabel(it))
        } ?: activity.getString(R.string.fuji_as_shot)
        val asShotOption = Option(AS_SHOT_KEY, label, FujiDevelopmentSettings(AS_SHOT_KEY, emptyMap()))
        val recipes = cameraRecipes.sortedBy { it.name.isBlank() }.map {
            Option("camera:${it.slot}", recipeLabel(it), it.settings())
        }
        val rows = buildList {
            add(Row(asShotOption.label, asShotOption))
            if (recipes.isNotEmpty()) {
                add(Row(activity.getString(R.string.fuji_camera_recipes)))
                recipes.forEach { add(Row(it.label, it)) }
            }
            add(Row(activity.getString(R.string.fuji_builtin_simulations)))
            builtIns.forEach { add(Row(it.label, it)) }
        }
        val adapter = object : ArrayAdapter<Row>(dialog.context, android.R.layout.simple_dropdown_item_1line, rows) {
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = getItem(position)?.option != null
        }
        picker.setAdapter(adapter)
        picker.setOnItemClickListener { _, _, position, _ ->
            val option = adapter.getItem(position)?.option ?: return@setOnItemClickListener
            selectionToRestore = null
            val retained = if (option.key == AS_SHOT_KEY) emptyMap() else overrides.filterKeys {
                it in OUTPUT_AND_EXPOSURE_CELLS
            }
            overrides = retained + option.settings.profileCells
            select(option)
        }
        val wanted = selectionKey
        val option = (listOf(asShotOption) + recipes + builtIns).firstOrNull { it.key == wanted }
        if (option != null) selectionToRestore = null
        select(option ?: asShotOption)
    }

    private fun recipeLabel(recipe: FujiCameraRecipe): String =
        if (recipe.name.isBlank()) activity.getString(R.string.fuji_recipe_slot, recipe.slot)
        else activity.getString(R.string.fuji_named_recipe, recipe.slot, recipe.name)

    private fun select(option: Option) {
        selected = option
        picker.setText(option.label, false)
        clearCachedJpeg()
        renderStatus.isVisible = false
        setRendering(renderJob?.isActive == true)
    }

    private fun changeAdjustment(field: FujiAdjustment, value: Int) {
        if (readingRecipes || renderJob?.isActive == true) return
        val temperature = FujiAdjustment.COLOR_TEMPERATURE.cell
        val currentTemperature = overrides[temperature] ?: asShot?.displayedCells?.get(temperature) ?: 0
        overrides = when {
            field == FujiAdjustment.WHITE_BALANCE && value == 0 ->
                overrides - field.cell - temperature
            field == FujiAdjustment.WHITE_BALANCE && value == FujiAdjustment.KELVIN_WHITE_BALANCE &&
                currentTemperature !in FujiAdjustment.KELVIN_MIN..FujiAdjustment.KELVIN_MAX ->
                overrides + mapOf(field.cell to value, temperature to 5500)
            else -> overrides + (field.cell to value)
        }
        clearCachedJpeg()
        renderStatus.isVisible = false
        setRendering(false)
    }

    private fun loadSettings() {
        if (readingRecipes || renderJob?.isActive == true) return
        readingRecipes = true
        setRendering(false)
        recipeJob = scope.launch {
            recipeStatus.isVisible = true
            try {
                if (asShot == null) {
                    recipeStatus.setText(R.string.fuji_reading_settings)
                    val profile = exporter.readAsShot(raf)
                    if (!restoringEditor) {
                        exporter.readSavedEdit(raf)?.let { edit ->
                            selectionToRestore = edit.selection
                            overrides = edit.cells
                        }
                    }
                    asShot = profile
                    adjustmentPanel.setProfile(profile)
                }
                recipeStatus.setText(R.string.fuji_reading_recipes)
                cameraRecipes = exporter.readRecipes()
                recipeStatus.isVisible = false
            } catch (error: CancellationException) {
                throw error
            } catch (error: FujiExportException) {
                recipeStatus.setText(error.messageResource)
            } catch (_: SecurityException) {
                recipeStatus.setText(R.string.fuji_conversion_access_lost)
            } catch (error: IOException) {
                recipeStatus.text = activity.getString(R.string.fuji_recipe_read_failed, error.message.orEmpty())
            } finally {
                readingRecipes = false
            }
            updateOptions()
            setRendering(renderJob?.isActive == true)
        }
    }

    private fun renderPreview() {
        val option = selected ?: return
        val original = asShot ?: return
        if (readingRecipes || renderJob?.isActive == true) return
        val changes = original.changedCells(overrides)
        val suffix = if (option.key == AS_SHOT_KEY && changes.isNotEmpty()) "developed" else option.settings.suffix
        val settings = FujiDevelopmentSettings(suffix, changes)
        val previous = cachedJpeg
        val file = previous ?: File(activity.cacheDir, "fuji-render-${UUID.randomUUID()}.jpg")
        setRendering(true)
        showProgress(R.string.fuji_connecting)
        renderJob = scope.launch {
            try {
                if (previous == null) {
                    exporter.render(raf, settings, file) { message ->
                        withContext(Dispatchers.Main.immediate) { showProgress(message) }
                    }
                    cachedJpeg = file
                }
                showPreview(file, option, settings)
                renderStatus.isVisible = false
            } catch (error: CancellationException) {
                throw error
            } catch (error: FujiExportException) {
                showProgress(error.messageResource)
            } catch (_: SecurityException) {
                showProgress(R.string.fuji_conversion_access_lost)
            } catch (error: IOException) {
                renderStatus.text = activity.getString(R.string.fuji_conversion_failed, error.message.orEmpty())
            } finally {
                if (cachedJpeg != file) file.delete()
                setRendering(false)
            }
        }
    }

    private suspend fun showPreview(file: File, option: Option, settings: FujiDevelopmentSettings) {
        val viewport = activity.window.decorView
        val maxWidth = viewport.width.coerceIn(1, MAX_PREVIEW_EDGE)
        val maxHeight = viewport.height.coerceIn(1, MAX_PREVIEW_EDGE)
        val (bitmap, sampled) = withContext(Dispatchers.IO) {
            try {
                var downsampled = false
                val fitted = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    val scale = minOf(1f, maxWidth.toFloat() / width, maxHeight.toFloat() / height)
                    if (scale < 1f) {
                        downsampled = true
                        decoder.setTargetSize(
                            (width * scale).roundToInt().coerceAtLeast(1),
                            (height * scale).roundToInt().coerceAtLeast(1)
                        )
                    }
                }
                fitted to downsampled
            } catch (error: IOException) {
                throw FujiExportException(R.string.fuji_preview_unavailable, error)
            }
        }
        val loadFullResolution: (suspend () -> Bitmap?)? = if (sampled) {
            { GalleryImages(activity.applicationContext).fullResolution(file) }
        } else {
            null
        }
        val preview = FujiFullscreenPreview(
            activity, bitmap, option.label, loadFullResolution,
            savePair = {
                onSave(file, FujiSavedEdit(option.key, settings.profileCells))
                dismiss()
            },
            saveCopy = { exporter.saveCopy(folder, raf, settings, file) }
        )
        preview.setOnDismissListener { previewDialog = null }
        previewDialog = preview
        preview.show()
    }

    private fun showProgress(message: Int) {
        renderStatus.isVisible = true
        renderStatus.setText(message)
    }

    private fun setRendering(rendering: Boolean) {
        val ready = !rendering && !readingRecipes && selected != null
        picker.isEnabled = ready
        refreshButton.isEnabled = !rendering && !readingRecipes
        asShot?.let { adjustmentPanel.bind(it.displayedCells + overrides, ready) }
        previewButton.isEnabled = ready
        renderProgress.isVisible = rendering
    }

    private fun clearCachedJpeg() {
        cachedJpeg?.delete()
        cachedJpeg = null
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val AS_SHOT_KEY = "as-shot"
        const val MAX_PREVIEW_EDGE = 2560
        val OUTPUT_AND_EXPOSURE_CELLS = setOf(3, 4, 5, 6, 7, 22)
    }
}
