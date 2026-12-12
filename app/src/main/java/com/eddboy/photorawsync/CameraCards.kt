package com.eddboy.photorawsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import androidx.core.content.IntentCompat
import androidx.core.net.toUri

internal data class CameraCard(
    val id: String,
    val name: String,
    val approvedFolder: SelectedFolder?
)

internal class CameraCards(private val context: Context) {
    private val storage = context.getSystemService(StorageManager::class.java)
    private val approvals = context.getSharedPreferences("camera_cards", Context.MODE_PRIVATE)

    fun mounted(): List<CameraCard> {
        val readable = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .mapTo(mutableSetOf()) { it.uri }

        return storage?.storageVolumes.orEmpty().mapNotNull { volume ->
            val id = volume.mountedCardId() ?: return@mapNotNull null
            val uri = approvals.getString(id, null)?.toUri()
            val folder = if (uri != null && uri in readable) {
                cameraPath(id, uri)?.let { SelectedFolder(uri, it) }
            } else {
                null
            }
            CameraCard(id, volume.getDescription(context), folder)
        }.sortedBy { it.name }
    }

    fun openPicker(cardId: String, approvedFolder: Uri?): Intent? {
        val volume = storage?.storageVolumes.orEmpty().firstOrNull { it.mountedCardId() == cardId } ?: return null
        return volume.createOpenDocumentTreeIntent().apply {
            addFlags(FolderRole.CARD.permission or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            val root = IntentCompat.getParcelableExtra(this, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)
            val initialFolder = approvedFolder ?: dcimDocument(cardId, root)
            if (initialFolder != null) putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialFolder)
        }
    }

    fun remember(cardId: String, uri: Uri): Uri? {
        val previous = approvals.getString(cardId, null)?.toUri()
        approvals.edit().putString(cardId, uri.toString()).apply()
        return previous
    }

    fun remembers(uri: Uri): Boolean = uri.toString() in approvals.all.values

    private fun StorageVolume.mountedCardId(): String? {
        if (!isRemovable || isEmulated) return null
        if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) return null
        return uuid?.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        private const val DCIM = "DCIM"

        // ExternalStorageProvider identifies a document with its volume ID and relative path.
        fun dcimDocument(cardId: String, root: Uri?): Uri? {
            if (root?.authority != STORAGE_AUTHORITY || root.pathSegments != listOf("root", cardId)) return null
            return DocumentsContract.buildDocumentUri(STORAGE_AUTHORITY, "$cardId:$DCIM")
        }

        fun cameraPath(cardId: String, tree: Uri): String? {
            if (tree.authority != STORAGE_AUTHORITY || !DocumentsContract.isTreeUri(tree)) return null
            val documentId = DocumentsContract.getTreeDocumentId(tree)
            if (!documentId.substringBefore(':').equals(cardId, ignoreCase = true)) return null
            val path = documentId.substringAfter(':', "")
            return path.takeIf { it.substringBefore('/').equals(DCIM, ignoreCase = true) }
        }
    }
}
