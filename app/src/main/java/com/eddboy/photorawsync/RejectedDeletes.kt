package com.eddboy.photorawsync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class RejectedDeleteSummary(val deletedFiles: Int, val failedFiles: Int)

internal class RejectedDeletes(
    context: Context,
    private val ratings: GalleryRatings = GalleryRatings.get(context)
) {
    private val context = context.applicationContext
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)

    suspend fun delete(folder: Uri, selected: List<GalleryItem>): RejectedDeleteSummary = withContext(Dispatchers.IO) {
        destinationOperations.withLock {
            val fileCount = selected.flatMap(GalleryItem::files).distinctBy(MediaDocument::uri).size
            if (fileCount == 0) return@withLock RejectedDeleteSummary(0, 0)
            try {
                GalleryFileReplacement(context).recoverLocked(folder)
                val archive = documents.children(folder).cullingDirectory(GalleryFolder.REJECTED)
                    ?: return@withLock RejectedDeleteSummary(0, fileCount)
                val archiveId = DocumentsContract.getDocumentId(archive.uri)
                val present = documents.children(folder, archiveId).associateBy(MediaDocument::uri)
                val attempted = mutableSetOf<Uri>()
                var deleted = 0

                ImportHistory(context).use { history ->
                    for (item in selected) {
                        currentCoroutineContext().ensureActive()
                        if (!item.archived || item.files.any { it.uri in attempted }) continue
                        attempted.addAll(item.files.map(MediaDocument::uri))
                        val files = item.files.mapNotNull { snapshot ->
                            present[snapshot.uri]?.takeIf { matchesSelection(it, snapshot) }
                        }
                        // Validate the whole pair before touching either variant.
                        if (files.size != item.files.size) continue
                        deleted += deleteItem(folder, archive, files, history)
                    }
                }
                RejectedDeleteSummary(deleted, fileCount - deleted)
            } finally {
                destinationFileChanges.update { it + 1 }
            }
        }
    }

    private suspend fun deleteItem(
        folder: Uri,
        archive: MediaDocument,
        files: List<MediaDocument>,
        history: ImportHistory
    ): Int {
        var deleted = 0
        try {
            val known = ratings.knownFingerprints(folder, files)
            val digests = files.associateWith { file -> known[file.uri] ?: fingerprintMedia(resolver, file) }

            // Keep the provider mutation and its metadata update together even if the view closes.
            withContext(NonCancellable) {
                val currentArchive = documents.document(folder, archive.uri)
                if (currentArchive.name != GalleryFolder.REJECTED.directoryName || currentArchive.mime != Document.MIME_TYPE_DIR) {
                    return@withContext
                }
                if (files.any { !stillArchived(folder, archive, it) }) return@withContext

                for ((file, digest) in digests) {
                    if (!stillArchived(folder, archive, file)) break
                    // Save the fingerprint before the file is gone, including manually added media.
                    val destination = folder.toString()
                    history.rememberArchivedCopy(destination, digest, file.name)
                    history.forgetFingerprint(destination, file)
                    if (!DocumentsContract.deleteDocument(resolver, file.uri)) break
                    deleted++
                    ratings.forgetDeleted(folder, file)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        return deleted
    }

    private fun stillArchived(folder: Uri, archive: MediaDocument, expected: MediaDocument): Boolean {
        val child = try {
            DocumentsContract.isChildDocument(resolver, archive.uri, expected.uri)
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
        if (child) return matchesSelection(documents.document(folder, expected.uri), expected)

        // Providers can support deletion without implementing the optional descendant query.
        val archiveId = DocumentsContract.getDocumentId(archive.uri)
        return documents.children(folder, archiveId).any { matchesSelection(it, expected) }
    }

    private fun matchesSelection(actual: MediaDocument, expected: MediaDocument): Boolean =
        actual.uri == expected.uri && actual.name == expected.name && actual.size == expected.size &&
            actual.modified == expected.modified && actual.isGalleryMedia() &&
            actual.flags and Document.FLAG_SUPPORTS_DELETE != 0
}
