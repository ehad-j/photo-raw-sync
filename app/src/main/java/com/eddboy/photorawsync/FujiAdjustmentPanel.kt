package com.eddboy.photorawsync

import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

internal class FujiAdjustmentPanel(
    private val container: LinearLayout,
    private val filmSimulation: TextInputLayout,
    private val onSelect: (FujiAdjustment, Int) -> Unit
) {
    private data class Choice(val value: Int?, val label: String) {
        override fun toString() = label
    }

    private val context: Context get() = container.context
    private val controls = linkedMapOf<FujiAdjustment, TextInputLayout>()
    private var profile: FujiAsShotProfile? = null
    private var current = emptyMap<Int, Int>()
    private var temperatureDialog: AlertDialog? = null

    fun dismiss() = temperatureDialog?.dismiss()

    init {
        filmSimulation.hint = context.getString(R.string.fuji_film_simulation)
        filmSimulation.isEnabled = false
    }

    fun setProfile(value: FujiAsShotProfile) {
        if (profile == value) return
        profile = value
        container.removeAllViews()
        controls.clear()
        val fields = FujiAdjustment.entries.filter { it.cell in value.cells }
        val simulation = FujiAdjustment.FILM_SIMULATION
        filmSimulation.isVisible = simulation in fields
        if (simulation in fields) bindField(simulation, filmSimulation, value)

        val inflater = LayoutInflater.from(context)
        fields.filterNot { it == simulation }.groupBy { it.section }.forEach { (section, sectionFields) ->
            container.addView(TextView(context).apply {
                setText(section)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                isAccessibilityHeading = true
                val inset = (8 * resources.displayMetrics.density).toInt()
                setPadding(0, inset, 0, inset)
            })
            for (field in sectionFields) {
                val row = inflater.inflate(R.layout.row_fuji_adjustment, container, false) as TextInputLayout
                bindField(field, row, value)
                container.addView(row)
            }
        }
    }

    private fun bindField(field: FujiAdjustment, row: TextInputLayout, profile: FujiAsShotProfile) {
        val picker = row.editText as MaterialAutoCompleteTextView
        val values = field.choices(context, profile)
        val original = profile.cells.getValue(field.cell)
        val choices = buildList {
            values.forEach { (option, label) -> add(Choice(option, label)) }
            if (none { it.value == original } && (field != FujiAdjustment.COLOR_TEMPERATURE || original != 0)) {
                val label = field.valueLabel(context, original, values)
                add(0, Choice(original, label))
            }
            if (field == FujiAdjustment.COLOR_TEMPERATURE) {
                add(Choice(null, context.getString(R.string.fuji_set_temperature)))
            }
        }
        val title = if (field == FujiAdjustment.DYNAMIC_RANGE && original >= 800) R.string.fuji_hdr else field.title
        row.hint = context.getString(title)
        val adapter = ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, choices)
        picker.setAdapter(adapter)
        picker.setOnItemClickListener { _, _, position, _ ->
            val choice = adapter.getItem(position) ?: return@setOnItemClickListener
            val value = choice.value
            if (value != null) {
                onSelect(field, value)
            } else {
                val kelvin = current.getValue(field.cell)
                picker.setText(field.valueLabel(context, kelvin, values), false)
                enterTemperature(kelvin)
            }
        }
        controls[field] = row
    }

    fun bind(current: Map<Int, Int>, enabled: Boolean) {
        this.current = current
        val original = profile ?: return
        for ((field, row) in controls) {
            val picker = row.editText as MaterialAutoCompleteTextView
            val value = current.getValue(field.cell)
            val choices = field.choices(context, original)
            row.isVisible = field != FujiAdjustment.COLOR_TEMPERATURE || field.appliesTo(current)
            row.isEnabled = enabled && field.appliesTo(current)
            picker.setText(field.valueLabel(context, value, choices), false)
        }
    }

    private fun enterTemperature(kelvin: Int) {
        val input = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            if (kelvin in FujiAdjustment.KELVIN_MIN..FujiAdjustment.KELVIN_MAX) setText(kelvin.toString())
            setSelectAllOnFocus(true)
        }
        val range = context.getString(
            R.string.fuji_temperature_range, FujiAdjustment.KELVIN_MIN, FujiAdjustment.KELVIN_MAX, FujiAdjustment.KELVIN_STEP
        )
        val field = TextInputLayout(context).apply {
            hint = context.getString(R.string.fuji_temperature)
            helperText = range
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.fuji_temperature)
            .setView(field)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { temperatureDialog = null }
            .create()
        temperatureDialog = dialog
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        input.requestFocus()
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val value = input.text?.toString()?.toIntOrNull()
            if (value == null || value !in FujiAdjustment.KELVIN_MIN..FujiAdjustment.KELVIN_MAX ||
                value % FujiAdjustment.KELVIN_STEP != 0
            ) {
                field.error = range
            } else {
                onSelect(FujiAdjustment.COLOR_TEMPERATURE, value)
                dialog.dismiss()
            }
        }
    }
}
