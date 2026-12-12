package com.eddboy.photorawsync

import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import androidx.core.content.IntentCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CameraCardsTest {
    @Test
    fun listsOnlyMountedRemovableCardsAndOpensDcim() {
        val context = RuntimeEnvironment.getApplication()
        val storage = shadowOf(requireNotNull(context.getSystemService(StorageManager::class.java)))
        storage.addStorageVolume(volume("internal", Environment.MEDIA_MOUNTED, removable = false))
        storage.addStorageVolume(volume("unmounted", Environment.MEDIA_UNMOUNTED))
        storage.addStorageVolume(volume(CARD, Environment.MEDIA_MOUNTED))
        storage.addStorageVolume(volume("read-only", Environment.MEDIA_MOUNTED_READ_ONLY))
        val catalog = CameraCards(context)

        assertEquals(listOf(CARD, "read-only"), catalog.mounted().map { it.id })
        val picker = requireNotNull(catalog.openPicker(CARD, null))
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, picker.action)
        assertEquals(
            DocumentsContract.buildDocumentUri(AUTHORITY, "$CARD:DCIM"),
            IntentCompat.getParcelableExtra(picker, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)
        )
        assertNull(catalog.openPicker("unmounted", null))
    }

    @Test
    fun savedApprovalIsReusedAfterTheCardIsReconnected() {
        val context = RuntimeEnvironment.getApplication()
        val storage = shadowOf(requireNotNull(context.getSystemService(StorageManager::class.java)))
        val card = volume(CARD, Environment.MEDIA_MOUNTED)
        storage.addStorageVolume(card)
        val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "$CARD:DCIM")
        CameraCards(context).remember(CARD, tree)
        assertNull(CameraCards(context).mounted().single().approvedFolder)

        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        storage.resetStorageVolumeList()
        assertEquals(emptyList<CameraCard>(), CameraCards(context).mounted())
        storage.addStorageVolume(card)
        assertEquals(SelectedFolder(tree, "DCIM"), CameraCards(context).mounted().single().approvedFolder)
    }

    @Test
    fun acceptsFujiFoldersUnderDcimOnTheSelectedCard() {
        val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "$CARD:DCIM/112_FUJI")
        assertEquals("DCIM/112_FUJI", CameraCards.cameraPath(CARD, tree))
        assertNull(CameraCards.cameraPath("another-card", tree))
        assertNull(CameraCards.cameraPath(CARD, DocumentsContract.buildTreeDocumentUri(AUTHORITY, "$CARD:FFDB")))
        assertNull(CameraCards.cameraPath(CARD, DocumentsContract.buildTreeDocumentUri(AUTHORITY, "$CARD:")))
    }

    private fun volume(id: String, state: String, removable: Boolean = true): StorageVolume =
        StorageVolumeBuilder(id, File("/storage/$id"), id, Process.myUserHandle(), state)
            .setIsRemovable(removable)
            .setFsUuid(id)
            .build()

    companion object {
        private const val CARD = "ABCD-1234"
        private const val AUTHORITY = "com.android.externalstorage.documents"
    }
}
