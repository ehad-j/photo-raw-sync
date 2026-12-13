package com.eddboy.photorawsync

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SyncSettingsDialog : DialogFragment() {
    private var historyUpdates: Job? = null
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val model = ViewModelProvider(requireActivity())[SyncViewModel::class.java]
        val builder = MaterialAlertDialogBuilder(requireContext())
        val content = LayoutInflater.from(builder.context).inflate(R.layout.dialog_sync_settings, null)
        val skipDeleted = content.findViewById<MaterialSwitch>(R.id.skip_deleted_files).apply {
            isChecked = model.skipDeletedFiles
            setOnCheckedChangeListener { _, checked -> model.skipDeletedFiles = checked }
        }
        content.findViewById<View>(R.id.skip_deleted_setting).setOnClickListener {
            skipDeleted.performClick()
        }
        content.findViewById<MaterialButton>(R.id.clear_deleted_history).setOnClickListener {
            if (childFragmentManager.findFragmentByTag(ClearDeletedHistoryDialog.TAG) == null) {
                ClearDeletedHistoryDialog().showNow(childFragmentManager, ClearDeletedHistoryDialog.TAG)
            }
        }
        return builder.setTitle(R.string.settings)
            .setView(content)
            .setPositiveButton(R.string.settings_done, null)
            .create()
    }

    override fun onStart() {
        super.onStart()
        val settingsDialog = requireDialog()
        val width = resources.getDimensionPixelSize(R.dimen.sync_settings_dialog_width)
        if (width > 0) {
            settingsDialog.window?.setLayout(width, WRAP_CONTENT)
        }

        val model = ViewModelProvider(requireActivity())[SyncViewModel::class.java]
        val button = settingsDialog.requireViewById<MaterialButton>(R.id.clear_deleted_history)
        val status = settingsDialog.requireViewById<TextView>(R.id.clear_history_status)
        historyUpdates = CoroutineScope(Dispatchers.Main.immediate).launch {
            model.state.collect { state ->
                button.isEnabled = !state.busy
                val message = when (state.historyClearStatus) {
                    HistoryClearStatus.CLEARING -> R.string.settings_history_clearing
                    HistoryClearStatus.CLEARED -> R.string.settings_history_cleared
                    HistoryClearStatus.FAILED -> R.string.settings_history_clear_failed
                    null -> null
                }
                status.isVisible = message != null
                if (message != null) status.setText(message)
            }
        }
    }

    override fun onStop() {
        historyUpdates?.cancel()
        historyUpdates = null
        super.onStop()
    }

    companion object {
        const val TAG = "sync_settings"
    }
}

class ClearDeletedHistoryDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val model = ViewModelProvider(requireActivity())[SyncViewModel::class.java]
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.settings_clear_history_title)
            .setMessage(R.string.settings_clear_history_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.settings_clear_history_confirm) { _, _ ->
                model.clearDeletedHistory()
            }
            .create()
    }

    companion object {
        const val TAG = "clear_deleted_history"
    }
}
