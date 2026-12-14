package com.eddboy.photorawsync

import android.app.Dialog
import android.graphics.ImageDecoder
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
    private val onDismiss: () -> Unit
) {
    private data class Option(
        val key: String,
        val label: String,
        val settings: FujiDevelopmentSettings,
        val fromCamera: Boolean = false
    )

    private data class Row(val text: String, val option: Option? = null) {
        override fun toString() = text
    }

    private val exporter = FujiJpegExporter(activity)
    private val dialog = SideSheetDialog(activity)
    private val content = LayoutInflater.from(dialog.context).inflate(R.layout.sheet_fuji_development, null)
    private val picker = content.findViewById<MaterialAutoCompleteTextView>(R.id.fuji_look)
    private val recipeStatus = content.findViewById<TextView>(R.id.fuji_recipe_status)
    private val recipeDetail = content.findViewById<TextView>(R.id.fuji_recipe_detail)
    private val refreshButton = content.findViewById<View>(R.id.fuji_refresh_recipes)
    private val previewButton = content.findViewById<View>(R.id.fuji_preview)
    private val saveButton = content.findViewById<View>(R.id.fuji_save)
    private val renderStatus = content.findViewById<TextView>(R.id.fuji_render_status)
    private val renderProgress = content.findViewById<View>(R.id.fuji_render_progress)
    private val builtIns = FujiFilmSimulation.entries.map {
        Option(it.name, activity.getString(it.label), it.settings())
    }
    private var recipes = emptyList<Option>()
    private var selected: Option? = null
    private var selectionToRestore: String? = null
    private var cachedJpeg: File? = null
    private var readingRecipes = false
    private var recipeJob: Job? = null
    private var renderJob: Job? = null
    private var previewDialog: Dialog? = null

    val selectionKey: String? get() = selected?.key ?: selectionToRestore

    fun show(restoredSelection: String?) {
        selectionToRestore = restoredSelection
        dialog.setContentView(content)
        dialog.setOnDismissListener {
            recipeJob?.cancel()
            renderJob?.cancel()
            previewDialog?.dismiss()
            clearCachedJpeg()
            onDismiss()
        }
        content.findViewById<View>(R.id.fuji_close_editor).setOnClickListener { dismiss() }
        refreshButton.setOnClickListener { loadRecipes() }
        previewButton.setOnClickListener { render(save = false) }
        saveButton.setOnClickListener { render(save = true) }
        updateOptions()
        dialog.show()
        // Keep a strip of the photo visible on the cover display and cap the width on the inner display.
        val widthDp = activity.resources.configuration.screenWidthDp
        (content.parent as? View)?.updateLayoutParams<ViewGroup.LayoutParams> {
            width = dp((widthDp - 40).coerceIn(160, 340))
        }
        loadRecipes()
    }

    fun dismiss() = dialog.dismiss()

    private fun updateOptions() {
        val rows = buildList {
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
            select(option)
        }

        val wanted = selectionKey
        val option = (recipes + builtIns).firstOrNull { it.key == wanted }
        if (option != null) selectionToRestore = null
        select(option)
    }

    private fun select(option: Option?) {
        if (selected != option) {
            clearCachedJpeg()
            renderStatus.isVisible = false
        }
        selected = option
        picker.setText(option?.label.orEmpty(), false)
        recipeDetail.isVisible = option?.fromCamera == true
        if (recipeDetail.isVisible) recipeDetail.setText(R.string.fuji_recipe_adjustments)
        setRendering(renderJob?.isActive == true)
    }

    private fun loadRecipes() {
        if (readingRecipes || renderJob?.isActive == true) return
        readingRecipes = true
        setRendering(false)
        recipeJob = scope.launch {
            recipeStatus.isVisible = true
            recipeStatus.setText(R.string.fuji_reading_recipes)
            try {
                recipes = exporter.readRecipes().sortedBy { it.name.isBlank() }.map { recipe ->
                    val label = if (recipe.name.isBlank()) {
                        activity.getString(R.string.fuji_recipe_slot, recipe.slot)
                    } else {
                        activity.getString(R.string.fuji_named_recipe, recipe.slot, recipe.name)
                    }
                    Option("camera:${recipe.slot}", label, recipe.settings(), fromCamera = true)
                }
                recipeStatus.isVisible = false
                updateOptions()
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
                setRendering(renderJob?.isActive == true)
            }
        }
    }

    private fun render(save: Boolean) {
        val option = selected ?: return
        if (readingRecipes || renderJob?.isActive == true) return
        val previous = cachedJpeg
        val file = previous ?: File(activity.cacheDir, "fuji-render-${UUID.randomUUID()}.jpg")
        setRendering(true)
        showProgress(R.string.fuji_connecting)
        renderJob = scope.launch {
            try {
                if (previous == null) {
                    exporter.render(raf, option.settings, file) { message ->
                        withContext(Dispatchers.Main.immediate) { showProgress(message) }
                    }
                    cachedJpeg = file
                }
                if (save) {
                    showProgress(R.string.fuji_saving)
                    val name = exporter.save(folder, raf, option.settings, file)
                    renderStatus.text = activity.getString(R.string.fuji_saved, name)
                } else {
                    showPreview(file, option.label)
                    renderStatus.isVisible = false
                }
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

    private suspend fun showPreview(file: File, label: String) {
        val bitmap = withContext(Dispatchers.IO) {
            try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    val scale = (1400f / maxOf(width, height)).coerceAtMost(1f)
                    decoder.setTargetSize((width * scale).roundToInt(), (height * scale).roundToInt())
                }
            } catch (error: IOException) {
                throw FujiExportException(R.string.fuji_preview_unavailable, error)
            }
        }
        val image = ImageView(dialog.context).apply {
            adjustViewBounds = true
            maxHeight = dp((activity.resources.configuration.screenHeightDp * 0.65f).roundToInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = label
            setImageBitmap(bitmap)
        }
        previewDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(label)
            .setView(image)
            .setPositiveButton(R.string.fuji_close, null)
            .setOnDismissListener { previewDialog = null }
            .show()
    }

    private fun showProgress(message: Int) {
        renderStatus.isVisible = true
        renderStatus.setText(message)
    }

    private fun setRendering(rendering: Boolean) {
        picker.isEnabled = !rendering
        refreshButton.isEnabled = !rendering && !readingRecipes
        val ready = !rendering && !readingRecipes && selected != null
        previewButton.isEnabled = ready
        saveButton.isEnabled = ready
        renderProgress.isVisible = rendering
    }

    private fun clearCachedJpeg() {
        cachedJpeg?.delete()
        cachedJpeg = null
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()
}
