package com.eddboy.photorawsync

import android.content.Context
import android.text.format.Formatter
import android.util.Size
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

internal class MediaInfoSheet(context: Context, private val media: MediaDocument) : BottomSheetDialog(context) {
    private val sheet = run {
        setContentView(R.layout.sheet_media_info)
        requireViewById<View>(R.id.media_info_sheet)
    }
    private val locale = context.resources.configuration.locales[0]
    private val file = sheet.requireViewById<LinearLayout>(R.id.media_info_file)
    private val camera = sheet.requireViewById<LinearLayout>(R.id.media_info_camera)
    private val exposure = sheet.requireViewById<LinearLayout>(R.id.media_info_exposure)
    private val properties = sheet.requireViewById<LinearLayout>(R.id.media_info_properties)
    private val originalSize: TextView
    private val loadedSize: TextView

    init {
        behavior.maxWidth = context.resources.getDimensionPixelSize(R.dimen.media_info_max_width)
        setTitle(R.string.media_info_title)
        ViewCompat.setAccessibilityPaneTitle(sheet, context.getText(R.string.media_info_title))
        sheet.requireViewById<TextView>(R.id.media_info_name).text = media.name
        addRow(file, R.string.media_info_format, mediaFormat(media))
        originalSize = addRow(properties, R.string.media_info_original_dimensions, context.getString(R.string.media_info_reading))
        loadedSize = addRow(properties, R.string.media_info_loaded_size, context.getString(R.string.media_info_not_loaded))
        media.size?.let { addRow(properties, R.string.media_info_file_size, Formatter.formatShortFileSize(context, it)) }
    }

    override fun onStart() {
        super.onStart()
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    fun setMetadata(info: MediaInfo) {
        info.body?.let { addRow(camera, R.string.media_info_body, it) }
        info.lens?.let { addRow(camera, R.string.media_info_lens, it) }
        camera.isVisible = info.body != null || info.lens != null

        info.focalLengthMm?.let {
            addRow(exposure, R.string.media_info_focal_length, context.getString(R.string.media_info_mm, number(it)))
        }
        info.shutterSeconds?.let { addRow(exposure, R.string.media_info_shutter_speed, shutter(it)) }
        info.aperture?.let {
            addRow(exposure, R.string.media_info_aperture, context.getString(R.string.media_info_f_number, number(it)))
        }
        info.iso?.let { addRow(exposure, R.string.media_info_iso, it.toString()) }
        exposure.isVisible = exposure.childCount > 1

        originalSize.text = info.originalSize?.let(::pixels) ?: context.getString(R.string.media_info_unavailable)
        val format = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale)
        val captured = info.captured
        if (captured != null) {
            val time = format.format(captured.localTime)
            val offset = captured.offset?.let { if (it == ZoneOffset.UTC) "UTC" else it.id }
            addRow(properties, R.string.media_info_date, if (offset == null) time else "$time $offset")
        } else if (media.modified > 0) {
            val modified = Instant.ofEpochMilli(media.modified).atZone(ZoneId.systemDefault())
            addRow(properties, R.string.media_info_modified, format.format(modified))
        } else {
            addRow(properties, R.string.media_info_date, context.getString(R.string.media_info_unavailable))
        }
    }

    fun setLoadedSize(size: LoadedMediaSize?) {
        loadedSize.text = size?.takeIf { it.uri == media.uri }?.size?.let(::pixels)
            ?: context.getString(R.string.media_info_not_loaded)
    }

    private fun addRow(section: LinearLayout, @StringRes label: Int, value: String): TextView {
        val row = layoutInflater.inflate(R.layout.item_media_info, section, false)
        row.requireViewById<TextView>(R.id.media_info_label).setText(label)
        val field = row.requireViewById<TextView>(R.id.media_info_value)
        field.text = value
        section.addView(row)
        return field
    }

    private fun pixels(size: Size): String =
        context.getString(R.string.media_info_pixels, size.width, size.height)

    private fun number(value: Double, fractionDigits: Int = 2): String =
        NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = fractionDigits }.format(value)

    private fun shutter(seconds: Double): String {
        val denominator = (1 / seconds).roundToLong()
        return if (seconds < 1 && denominator > 1 && abs(1.0 / denominator - seconds) < seconds * 0.02) {
            context.getString(R.string.media_info_shutter_fraction, denominator)
        } else {
            context.getString(R.string.media_info_seconds, number(seconds, fractionDigits = 6))
        }
    }

    private fun mediaFormat(media: MediaDocument): String =
        when (val extension = media.name.substringAfterLast('.', "").uppercase(Locale.ROOT)) {
            "JPG", "JPEG" -> "JPEG"
            "TIF", "TIFF" -> "TIFF"
            "" -> media.mime.ifBlank { context.getString(R.string.media_info_unavailable) }
            else -> extension
        }
}
