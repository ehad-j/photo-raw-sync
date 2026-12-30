package com.eddboy.photorawsync

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class FolderRole(val key: String, val permission: Int) {
    CARD("card", Intent.FLAG_GRANT_READ_URI_PERMISSION),
    PHONE("phone", Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
}

internal data class SelectedFolder(val uri: Uri, val name: String)

internal enum class HistoryClearStatus { CLEARING, CLEARED, FAILED }

internal data class SyncScreenState(
    val card: SelectedFolder? = null,
    val phone: SelectedFolder? = null,
    val useDeviceSource: Boolean = true,
    val devices: List<CameraCard> = emptyList(),
    val selectedDeviceId: String? = null,
    val choosingFolder: Boolean = false,
    val syncing: Boolean = false,
    val historyClearStatus: HistoryClearStatus? = null,
    val progress: ImportProgress = ImportProgress(),
    val completed: Boolean = false,
    val error: String? = null
) {
    val busy: Boolean get() = choosingFolder || syncing || historyClearStatus == HistoryClearStatus.CLEARING
    val selectedDevice: CameraCard? get() = devices.firstOrNull { it.id == selectedDeviceId }
    val sourceFolder: SelectedFolder? get() = if (useDeviceSource) selectedDevice?.approvedFolder else card
}

internal class SyncViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("folders", Application.MODE_PRIVATE)
    private val resolver = application.contentResolver
    private val importer = MediaImporter(application)
    private val galleryImages by lazy { GalleryImages(application) }
    private val cards = CameraCards(application)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null
    private var thumbnailWarmup: Job? = null
    private val mutableState = MutableStateFlow(
        SyncScreenState(
            card = savedFolder(FolderRole.CARD),
            phone = savedFolder(FolderRole.PHONE),
            useDeviceSource = preferences.getBoolean(USE_DEVICE_SOURCE, !preferences.contains(FolderRole.CARD.key)),
            selectedDeviceId = preferences.getString(SELECTED_DEVICE, null)
        )
    )
    val state = mutableState.asStateFlow()

    var skipDeletedFiles: Boolean
        get() = preferences.getBoolean(SKIP_DELETED_FILES, true)
        set(value) {
            preferences.edit().putBoolean(SKIP_DELETED_FILES, value).apply()
        }

    fun refreshCards() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val devices = withContext(Dispatchers.IO) { cards.mounted() }
            mutableState.update { it.copy(devices = devices) }
        }
    }

    fun switchSourceMode() {
        val current = state.value
        if (current.busy) return
        val useDeviceSource = !current.useDeviceSource
        preferences.edit().putBoolean(USE_DEVICE_SOURCE, useDeviceSource).apply()
        mutableState.update {
            it.copy(useDeviceSource = useDeviceSource, progress = ImportProgress(), completed = false, error = null)
        }
        if (useDeviceSource) refreshCards()
    }

    fun selectDevice(cardId: String) {
        val current = state.value
        if (current.busy || !current.useDeviceSource || current.devices.none { it.id == cardId }) return
        preferences.edit().putString(SELECTED_DEVICE, cardId).apply()
        mutableState.update {
            it.copy(selectedDeviceId = cardId, progress = ImportProgress(), completed = false, error = null)
        }
    }

    fun devicePickerIntent(cardId: String): Intent? {
        val current = state.value
        val device = current.selectedDevice ?: return null
        if (current.busy || device.id != cardId) return null
        return cards.openPicker(cardId, device.approvedFolder?.uri)
    }

    fun selectFolder(role: FolderRole, uri: Uri, grantedFlags: Int, cameraCardId: String? = null) {
        if (state.value.busy) return
        if (!DocumentsContract.isTreeUri(uri) || grantedFlags and role.permission != role.permission) {
            showError("Choose an accessible folder in Android’s file picker.")
            return
        }
        if (cameraCardId != null && CameraCards.cameraPath(cameraCardId, uri) == null) {
            showError("Select DCIM on the chosen card. Use folder selection for another location.")
            return
        }
        mutableState.update {
            it.copy(choosingFolder = true, progress = ImportProgress(), completed = false, error = null)
        }

        scope.launch {
            try {
                val name = withContext(Dispatchers.IO) {
                    resolver.takePersistableUriPermission(uri, role.permission)
                    importer.folderName(uri)
                }
                if (cameraCardId != null) {
                    val previous = cards.remember(cameraCardId, uri)
                    mutableState.update { it.copy(choosingFolder = false) }
                    refreshCards()
                    if (previous != null && previous != uri) releaseUnusedGrant(previous)
                } else {
                    val previous = savedFolder(role)
                    if (role == FolderRole.PHONE && previous?.uri != uri) thumbnailWarmup?.cancel()
                    preferences.edit()
                        .putString(role.key, uri.toString())
                        .putString("${role.key}_name", name)
                        .apply()

                    val selected = SelectedFolder(uri, name)
                    mutableState.update {
                        if (role == FolderRole.CARD) it.copy(card = selected, choosingFolder = false)
                        else it.copy(phone = selected, choosingFolder = false)
                    }
                    if (previous != null && previous.uri != uri) releaseUnusedGrant(previous.uri)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not select folder", e)
                releaseUnusedGrant(uri)
                showError("Couldn’t open that folder. Select it again to grant access.")
            }
        }
    }

    fun clearDeletedHistory() {
        if (state.value.busy) return
        mutableState.update { it.copy(historyClearStatus = HistoryClearStatus.CLEARING) }

        scope.launch {
            val status = try {
                withContext(Dispatchers.IO) { importer.clearDeletedHistory() }
                HistoryClearStatus.CLEARED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not clear deleted history", e)
                HistoryClearStatus.FAILED
            }
            mutableState.update { it.copy(historyClearStatus = status) }
        }
    }

    fun sync() {
        val current = state.value
        val card = current.sourceFolder ?: return
        val phone = current.phone ?: return
        if (current.busy) return
        val skipDeleted = skipDeletedFiles
        thumbnailWarmup?.cancel()

        mutableState.value = current.copy(
            syncing = true, progress = ImportProgress(), completed = false, error = null,
            historyClearStatus = null
        )
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    importer.sync(card.uri, phone.uri, skipDeletedFiles = skipDeleted) { progress ->
                        mutableState.update { it.copy(progress = progress) }
                    }
                }
                mutableState.update { it.copy(syncing = false, progress = result, completed = true) }
                prebuildGallery(phone.uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sync stopped", e)
                val message = if (e is SyncException) e.message.orEmpty()
                    else "Sync stopped. Check that both folders are available and the phone has free space."
                showError(message)
            }
        }
    }

    private fun prebuildGallery(folder: Uri) {
        thumbnailWarmup = scope.launch(Dispatchers.IO) {
            try {
                galleryImages.prebuildFirstRows(folder)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not prebuild Gallery thumbnails", e)
            }
        }
    }

    fun showError(message: String) {
        mutableState.update { it.copy(choosingFolder = false, syncing = false, completed = false, error = message) }
    }

    private fun savedFolder(role: FolderRole): SelectedFolder? {
        val uri = preferences.getString(role.key, null) ?: return null
        val name = preferences.getString("${role.key}_name", null) ?: return null
        return SelectedFolder(Uri.parse(uri), name)
    }

    private suspend fun releaseUnusedGrant(uri: Uri) {
        withContext(Dispatchers.IO) {
            val current = state.value
            if (uri == current.card?.uri || uri == current.phone?.uri || cards.remembers(uri)) return@withContext
            try {
                val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return@withContext
                val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                resolver.releasePersistableUriPermission(uri, flags)
            } catch (e: SecurityException) {
                Log.w(TAG, "Folder permission already revoked", e)
            }
        }
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }

    companion object {
        private const val TAG = "PhotoRawSync"
        private const val SKIP_DELETED_FILES = "skip_deleted_files"
        private const val USE_DEVICE_SOURCE = "use_device_source"
        private const val SELECTED_DEVICE = "selected_device"
    }
}
