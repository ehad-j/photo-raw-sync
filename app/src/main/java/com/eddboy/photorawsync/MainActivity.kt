package com.eddboy.photorawsync

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var model: SyncViewModel
    private lateinit var cardTitle: TextView
    private lateinit var cardIcon: ImageView
    private lateinit var cardName: TextView
    private lateinit var phoneName: TextView
    private lateinit var chooseCard: Button
    private lateinit var switchSource: Button
    private lateinit var deviceField: TextInputLayout
    private lateinit var deviceDropdown: MaterialAutoCompleteTextView
    private lateinit var choosePhone: Button
    private lateinit var sync: Button
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var indicator: LinearProgressIndicator
    private var screenUpdates: Job? = null
    private var deviceChoices: List<Pair<String, String>> = emptyList()
    private var pendingCardId: String? = null
    private var selectedTab = SYNC_TAB

    private val storageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            model.refreshCards()
        }
    }

    private val cardPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onFolderPicked(FolderRole.CARD, it)
    }
    private val phonePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onFolderPicked(FolderRole.PHONE, it)
    }
    private val devicePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val cardId = pendingCardId
        pendingCardId = null
        if (cardId != null) onFolderPicked(FolderRole.CARD, it, cardId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_shell)
        val root = findViewById<View>(R.id.app_shell)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            WindowInsetsCompat.CONSUMED
        }

        model = ViewModelProvider(this)[SyncViewModel::class.java]
        pendingCardId = savedInstanceState?.getString(PENDING_CARD_ID)
        cardTitle = findViewById(R.id.card_source_title)
        cardIcon = findViewById(R.id.card_source_icon)
        cardName = findViewById(R.id.card_name)
        phoneName = findViewById(R.id.phone_name)
        chooseCard = findViewById(R.id.choose_card)
        switchSource = findViewById(R.id.switch_card_source)
        deviceField = findViewById(R.id.card_device_field)
        deviceDropdown = findViewById(R.id.card_device_dropdown)
        choosePhone = findViewById(R.id.choose_phone)
        sync = findViewById(R.id.sync_button)
        status = findViewById(R.id.sync_status)
        summary = findViewById(R.id.sync_summary)
        indicator = findViewById(R.id.sync_indicator)
        chooseCard.setOnClickListener {
            val current = model.state.value
            if (current.useDeviceSource) {
                current.selectedDevice?.let { pickDeviceFolder(it.id) }
            } else {
                pickFolder(FolderRole.CARD)
            }
        }
        switchSource.setOnClickListener { model.switchSourceMode() }
        deviceDropdown.setOnItemClickListener { _, _, position, _ ->
            val cardId = deviceChoices.getOrNull(position)?.first ?: return@setOnItemClickListener
            model.selectDevice(cardId)
            val selected = model.state.value.selectedDevice
            if (selected?.id == cardId && selected.approvedFolder == null) pickDeviceFolder(cardId)
        }
        choosePhone.setOnClickListener { pickFolder(FolderRole.PHONE) }
        sync.setOnClickListener { model.sync() }
        findViewById<View>(R.id.settings_button).setOnClickListener {
            if (supportFragmentManager.findFragmentByTag(SyncSettingsDialog.TAG) == null) {
                SyncSettingsDialog().showNow(supportFragmentManager, SyncSettingsDialog.TAG)
            }
        }
        render(model.state.value)
        val navigation = findViewById<NavigationBarView>(R.id.main_navigation)
        val restoredTab = savedInstanceState?.getInt(SELECTED_TAB, SYNC_TAB) ?: SYNC_TAB
        navigation.selectedItemId = if (restoredTab == GALLERY_TAB) {
            R.id.navigation_gallery
        } else {
            R.id.navigation_sync
        }
        navigation.setOnItemSelectedListener { item ->
            showTab(if (item.itemId == R.id.navigation_gallery) GALLERY_TAB else SYNC_TAB)
            true
        }
        showTab(restoredTab)
    }

    private fun showTab(position: Int) {
        selectedTab = position
        val showGallery = position == GALLERY_TAB
        findViewById<View>(R.id.sync_screen).isVisible = !showGallery
        findViewById<View>(R.id.gallery_container).isVisible = showGallery

        val manager = supportFragmentManager
        val existing = manager.findFragmentByTag(GALLERY_FRAGMENT)
        if (existing == null && !showGallery) return
        val transaction = manager.beginTransaction().setReorderingAllowed(true)
        val gallery = existing ?: GalleryFragment().also {
            transaction.add(R.id.gallery_container, it, GALLERY_FRAGMENT)
        }
        transaction.setMaxLifecycle(gallery, if (showGallery) Lifecycle.State.RESUMED else Lifecycle.State.STARTED)
        transaction.commitNow()
    }

    internal fun chooseGalleryFolder() {
        if (!model.state.value.busy) pickFolder(FolderRole.PHONE)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PENDING_CARD_ID, pendingCardId)
        outState.putInt(SELECTED_TAB, selectedTab)
    }

    override fun onStart() {
        super.onStart()
        val mediaChanges = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme(ContentResolver.SCHEME_FILE)
        }
        ContextCompat.registerReceiver(this, storageChanges, mediaChanges, ContextCompat.RECEIVER_NOT_EXPORTED)
        model.refreshCards()
        screenUpdates = CoroutineScope(Dispatchers.Main.immediate).launch {
            model.state.collect(::render)
        }
    }

    override fun onStop() {
        unregisterReceiver(storageChanges)
        screenUpdates?.cancel()
        screenUpdates = null
        super.onStop()
    }

    private fun pickFolder(role: FolderRole) {
        val selected = if (role == FolderRole.CARD) model.state.value.card else model.state.value.phone
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(role.permission or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            selected?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it.uri) }
        }
        try {
            if (role == FolderRole.CARD) cardPicker.launch(picker) else phonePicker.launch(picker)
        } catch (e: ActivityNotFoundException) {
            model.showError(getString(R.string.picker_unavailable))
        }
    }

    private fun pickDeviceFolder(cardId: String) {
        val intent = model.devicePickerIntent(cardId)
        if (intent == null) {
            model.refreshCards()
            model.showError(getString(R.string.card_device_unavailable))
            return
        }
        pendingCardId = cardId
        try {
            devicePicker.launch(intent)
        } catch (e: ActivityNotFoundException) {
            pendingCardId = null
            model.showError(getString(R.string.picker_unavailable))
        }
    }

    private fun onFolderPicked(role: FolderRole, result: ActivityResult, cameraCardId: String? = null) {
        if (result.resultCode != RESULT_OK) return
        val data = result.data ?: return
        val uri = data.data ?: return
        model.selectFolder(role, uri, data.flags, cameraCardId)
    }

    private fun render(state: SyncScreenState) {
        renderCardSource(state)
        phoneName.text = state.phone?.name ?: getString(R.string.phone_hint)
        choosePhone.text = getString(if (state.phone == null) R.string.choose_phone else R.string.change_phone)
        choosePhone.isEnabled = !state.busy
        sync.isEnabled = state.sourceFolder != null && state.phone != null && !state.busy
        sync.text = getString(if (state.syncing) R.string.syncing else R.string.sync)
        val progress = state.progress
        if (indicator.isIndeterminate != state.choosingFolder) {
            indicator.isVisible = false
            indicator.isIndeterminate = state.choosingFolder
        }
        if (!state.choosingFolder) indicator.setProgressCompat(progress.percent, false)
        indicator.isVisible = state.syncing || state.choosingFolder || state.completed

        status.text = when {
            state.error != null -> state.error
            state.choosingFolder -> getString(R.string.opening_folder)
            state.syncing && progress.currentFile != null -> getString(
                if (progress.copying) R.string.copying_file else R.string.checking_file,
                progress.currentFile
            )
            state.syncing -> getString(R.string.checking_folders)
            state.completed && progress.total == 0 && progress.copied == 0 -> getString(R.string.no_media)
            state.completed && progress.copied == 0 -> getString(R.string.up_to_date)
            state.completed -> getString(R.string.sync_complete)
            state.sourceFolder != null && state.phone != null -> getString(R.string.ready_to_sync)
            else -> ""
        }
        status.isVisible = status.text.isNotEmpty()
        summary.isVisible = (state.completed || state.syncing || state.error != null) &&
            (progress.copied > 0 || progress.skipped > 0)
        summary.text = getString(R.string.sync_counts, progress.copied, progress.skipped)
    }

    private fun renderCardSource(state: SyncScreenState) {
        val device = state.selectedDevice
        val deviceFolder = device?.approvedFolder
        cardTitle.setText(if (state.useDeviceSource) R.string.card_title else R.string.folder_source_title)
        cardIcon.setImageResource(if (state.useDeviceSource) R.drawable.ic_card else R.drawable.ic_folder)
        deviceField.isVisible = state.useDeviceSource
        deviceField.isEnabled = !state.busy && state.devices.isNotEmpty()
        switchSource.isEnabled = !state.busy
        switchSource.setText(if (state.useDeviceSource) R.string.use_folder_source else R.string.use_device_source)
        chooseCard.isEnabled = !state.busy
        chooseCard.isVisible = !state.useDeviceSource || device != null

        if (state.useDeviceSource) {
            val nameCounts = state.devices.groupingBy { it.name }.eachCount()
            val choices = state.devices.map {
                val label = if (nameCounts.getValue(it.name) > 1) {
                    getString(R.string.card_device_name_with_id, it.name, it.id)
                } else {
                    it.name
                }
                it.id to label
            }
            if (choices != deviceChoices) {
                deviceDropdown.dismissDropDown()
                deviceChoices = choices
                deviceDropdown.setSimpleItems(choices.map { it.second }.toTypedArray())
            }
            val selectedLabel = choices.firstOrNull { it.first == device?.id }?.second.orEmpty()
            if (deviceDropdown.text.toString() != selectedLabel) {
                deviceDropdown.setText(selectedLabel, false)
            }
            cardName.text = when {
                deviceFolder != null -> getString(R.string.card_device_folder, deviceFolder.name)
                device != null -> getString(R.string.card_device_access_hint)
                state.devices.isNotEmpty() -> getString(R.string.card_device_select_hint)
                else -> getString(R.string.card_device_connect_hint)
            }
            chooseCard.setText(if (deviceFolder == null) R.string.card_device_allow else R.string.card_device_change_folder)
        } else {
            cardName.text = state.card?.name ?: getString(R.string.card_hint)
            chooseCard.setText(if (state.card == null) R.string.choose_card else R.string.change_card)
        }
    }

    companion object {
        private const val PENDING_CARD_ID = "pending_camera_card_id"
        private const val SELECTED_TAB = "selected_tab"
        private const val GALLERY_FRAGMENT = "gallery"
        private const val SYNC_TAB = 0
        private const val GALLERY_TAB = 1
    }
}
