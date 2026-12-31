package com.eddboy.photorawsync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal data class ImportProgress(
    val total: Int? = null,
    val copied: Int = 0,
    val skipped: Int = 0,
    val currentFile: String? = null,
    val percent: Int = 0,
    val copying: Boolean = false
)

internal class MediaImporter(private val context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)

    fun folderName(tree: Uri): String {
        val root = documentUri(tree, DocumentsContract.getTreeDocumentId(tree))
        return resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: throw IOException("Folder unavailable")
    }

    suspend fun sync(
        source: Uri,
        destination: Uri,
        skipDeletedFiles: Boolean = true,
        onProgress: (ImportProgress) -> Unit
    ): ImportProgress = destinationOperations.withLock {
        folderOperation("Couldn’t recover a pending RAW save in the phone folder.") {
            GalleryFileReplacement(context).recoverLocked(destination)
        }
        ImportHistory(context).use { history ->
            syncFolders(source, destination, history, skipDeletedFiles, onProgress)
        }
    }

    suspend fun clearDeletedHistory() = destinationOperations.withLock {
        ImportHistory(context).use { it.clearDeletedHistory() }
    }

    private suspend fun syncFolders(
        source: Uri,
        destination: Uri,
        history: ImportHistory,
        skipDeletedFiles: Boolean,
        onProgress: (ImportProgress) -> Unit
    ): ImportProgress {
        val sourceId = DocumentsContract.getTreeDocumentId(source)
        val destinationId = DocumentsContract.getTreeDocumentId(destination)
        val destinationKey = destination.toString()
        if (foldersOverlap(source, sourceId, destination, destinationId)) {
            throw SyncException("Choose two separate folders for the card and the phone.")
        }

        val destinationFiles = folderOperation("Open the phone folder again and check that it is writable.") {
            folderName(destination)
            documents.children(destination, destinationId).associateByTo(mutableMapOf()) { it.name.lowercase(Locale.ROOT) }
        }

        val media = folderOperation("Reconnect the SD card or select the card folder again.") {
            folderName(source)
            scanMedia(source, sourceId, destination)
        }
        var progress = ImportProgress(total = media.size)
        onProgress(progress)

        // Reconcile documents left by an app or device interruption before importing new files.
        for (name in history.unverifiedStages(destinationKey)) {
            val staging = destinationFiles.remove(name.lowercase(Locale.ROOT))
            if (staging != null) deleteStaging(staging.uri)
            history.removeUnverifiedStage(destinationKey, name)
        }

        val recovered = mutableSetOf<String>()
        for (entry in history.pending(destinationKey)) {
            val staging = destinationFiles.remove(entry.stagingName.lowercase(Locale.ROOT))
            if (entry.ready) {
                if (staging != null) {
                    val published = publish(destination, staging.uri, entry.originalName, destinationFiles.keys)
                    destinationFiles[published.name.lowercase(Locale.ROOT)] = published
                    recovered.add(entry.digest)
                    progress = progress.copy(copied = progress.copied + 1)
                    onProgress(progress)
                }
                history.finish(destinationKey, entry.digest, published = staging != null)
            } else {
                if (staging != null) deleteStaging(staging.uri)
                history.discard(destinationKey, entry.digest)
            }
        }

        val clearedDigests = history.clearedDigests(destinationKey)
        val suppressedNames = if (skipDeletedFiles) history.suppressedNames(destinationKey) else emptySet()
        val replacements = history.replacements(destinationKey)
        val presentCopies = ExistingCopies(destinationFiles.values, replacements, destinationKey, history)
        val filedCopies by lazy {
            val files = GalleryFolder.entries.filter { it != GalleryFolder.ACTIVE }.flatMap { folder ->
                val directory = destinationFiles.values.cullingDirectory(folder) ?: return@flatMap emptyList()
                folderOperation("Couldn’t check existing files in ${directory.name}.") {
                    documents.children(destination, DocumentsContract.getDocumentId(directory.uri))
                }
            }
            ExistingCopies(files, replacements, destinationKey, history)
        }

        suspend fun alreadyImported(digest: String, size: Long?): Boolean =
            digest in recovered ||
                (skipDeletedFiles && digest !in clearedDigests && history.contains(destinationKey, digest)) ||
                presentCopies.contains(digest, size) || filedCopies.contains(digest, size)

        val sizeWeighted = media.all { it.size != null }
        fun weight(file: MediaDocument): Double =
            if (sizeWeighted) checkNotNull(file.size).coerceAtLeast(1L).toDouble() else 1.0

        val totalWeight = media.sumOf(::weight)
        // Reserve 100% for when all copies have been verified and published.
        fun percentAt(weight: Double): Int = (100 * weight / totalWeight).toInt().coerceIn(0, 99)

        var cumulativeWeight = 0.0
        for (file in media) {
            currentCoroutineContext().ensureActive()
            val weightBeforeFile = cumulativeWeight
            val fileWeight = weight(file)
            cumulativeWeight += fileWeight
            progress = progress.copy(currentFile = file.name, percent = percentAt(weightBeforeFile), copying = false)
            onProgress(progress)
            try {
                var fileBytes = file.size ?: 0L
                val cachedDigest = history.fingerprint(destinationKey, file)
                // Probe likely duplicates before writing. Size and history names only select the read order.
                val digestBeforeCopy = cachedDigest ?: if (
                    file.size == null || file.name.lowercase(Locale.ROOT) in suppressedNames ||
                    presentCopies.hasPossibleSize(file.size) || filedCopies.hasPossibleSize(file.size)
                ) {
                    fingerprintMedia(resolver, file) { bytes -> fileBytes = bytes }
                } else {
                    null
                }

                val result = if (digestBeforeCopy != null && alreadyImported(digestBeforeCopy, file.size)) {
                    ImportResult(digestBeforeCopy)
                } else {
                    // Re-read the source fingerprint on retry if a cached fingerprint failed verification.
                    if (cachedDigest != null) history.forgetFingerprint(destinationKey, file)
                    progress = progress.copy(copying = true)
                    onProgress(progress)
                    copyFile(
                        file, digestBeforeCopy, destination, destinationFiles.keys, history, ::alreadyImported
                    ) { copiedBytes ->
                        val fraction = if (fileBytes > 0) {
                            (copiedBytes.toDouble() / fileBytes).coerceAtMost(1.0)
                        } else {
                            0.0
                        }
                        val percent = percentAt(weightBeforeFile + fileWeight * fraction)
                        if (percent > progress.percent) {
                            progress = progress.copy(percent = percent)
                            onProgress(progress)
                        }
                    }
                }
                val published = result.published
                if (published != null) {
                    destinationFiles[published.name.lowercase(Locale.ROOT)] = published
                    presentCopies.remember(result.digest)
                    progress = progress.copy(copied = progress.copied + 1)
                } else {
                    if (cachedDigest == null) history.rememberFingerprint(destinationKey, file, result.digest)
                    if (!recovered.remove(result.digest)) {
                        if (result.digest in clearedDigests) history.rememberPresentCopy(destinationKey, result.digest)
                        progress = progress.copy(skipped = progress.skipped + 1)
                    }
                }
            } catch (e: SyncException) {
                throw e
            } catch (e: IOException) {
                throw SyncException("Couldn’t import ${file.name}. Check the card and free space, then try again.", e)
            } catch (e: SecurityException) {
                throw SyncException("Access to ${file.name} was lost. Reconnect the card or select the folders again.", e)
            }
        }
        return progress.copy(currentFile = null, percent = 100, copying = false)
    }

    private inner class ExistingCopies(
        files: Collection<MediaDocument>,
        private val replacements: Map<String, List<EditedImport>>,
        private val destination: String,
        private val history: ImportHistory
    ) {
        private val editedSizes = replacements.values.asSequence().flatten().map { it.size }.toSet()
        private val copies = files.filter { it.mime != Document.MIME_TYPE_DIR && !it.isTemporary }
        // Only the files present when sync began influence whether to hash a source before copying.
        private val possibleSizes = copies.mapTo(mutableSetOf(), MediaDocument::size)
        private val uncheckedBySize = copies
            // Edited copies can match a source of a different size. Check them with unknown-size copies.
            .groupBy { file -> file.size?.takeUnless { it in editedSizes } }
            .toMutableMap()
        private val digests = mutableSetOf<String>()

        fun hasPossibleSize(size: Long): Boolean = size in possibleSizes || null in possibleSizes

        suspend fun contains(digest: String, size: Long?): Boolean =
            folderOperation("Couldn’t check existing files in the phone folder.") {
                if (digest in digests) return@folderOperation true
                val candidates = if (size == null) {
                    uncheckedBySize.values.flatten().also { uncheckedBySize.clear() }
                } else {
                    uncheckedBySize.remove(size).orEmpty() + uncheckedBySize.remove(null).orEmpty()
                }
                for (file in candidates) {
                    currentCoroutineContext().ensureActive()
                    val fingerprint = history.fingerprint(destination, file) ?: fingerprintMedia(resolver, file).also {
                        history.rememberFingerprint(destination, file, it)
                    }
                    digests.add(fingerprint)
                    replacements[fingerprint]?.forEach { digests.add(it.originalDigest) }
                }
                digest in digests
            }

        fun remember(digest: String) {
            digests.add(digest)
        }
    }

    private data class ImportResult(val digest: String, val published: MediaDocument? = null)

    private suspend fun copyFile(
        file: MediaDocument,
        expectedDigest: String?,
        destination: Uri,
        existingNames: Set<String>,
        history: ImportHistory,
        alreadyImported: suspend (String, Long) -> Boolean,
        onBytesCopied: (Long) -> Unit
    ): ImportResult {
        val destinationKey = destination.toString()
        val stageName = "$IMPORT_STAGING_PREFIX${UUID.randomUUID()}.part"
        history.recordUnverifiedStage(destinationKey, stageName)
        val destinationRoot = documentUri(destination, DocumentsContract.getTreeDocumentId(destination))
        val staging = DocumentsContract.createDocument(resolver, destinationRoot, STAGING_MIME, stageName)
            ?: throw IOException("Could not create a temporary file")

        var bytesCopied = 0L
        val digest: String
        val duplicate: Boolean
        try {
            digest = resolver.openOutputStream(staging, "wt")?.use { output ->
                fingerprintMedia(resolver, file, output) { bytes ->
                    bytesCopied = bytes
                    onBytesCopied(bytes)
                }
            } ?: throw IOException("Could not open the temporary file")
            if (expectedDigest != null && digest != expectedDigest) {
                throw IOException("The source file changed while copying")
            }
            if (expectedDigest == null) checkSourceAfterCopy(file, bytesCopied)

            duplicate = expectedDigest == null && alreadyImported(digest, bytesCopied)
            if (!duplicate) {
                val stagedFile = MediaDocument(staging, stageName, STAGING_MIME, bytesCopied)
                if (fingerprintMedia(resolver, stagedFile) != digest) {
                    throw IOException("Could not verify the temporary file")
                }
            }
        } catch (error: Exception) {
            try {
                deleteStaging(staging)
                history.removeUnverifiedStage(destinationKey, stageName)
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }

        if (duplicate) {
            deleteStaging(staging)
            history.removeUnverifiedStage(destinationKey, stageName)
            return ImportResult(digest)
        }

        // Replace the incomplete-stage record before exposing the verified file under its final name.
        history.commitVerifiedStage(destinationKey, file, PendingImport(digest, file.name, stageName))
        val published = publish(destination, staging, file.name, existingNames)
        history.finish(destinationKey, digest)
        if (published.size == bytesCopied) history.rememberFingerprint(destinationKey, published, digest)
        return ImportResult(digest, published)
    }

    private fun checkSourceAfterCopy(file: MediaDocument, bytesCopied: Long) {
        val current = documents.document(file.uri, file.uri)
        if ((current.size != null && current.size != bytesCopied) ||
            (file.modified > 0 && current.modified > 0 && file.modified != current.modified)
        ) {
            throw IOException("The source file changed while copying")
        }
    }

    private fun deleteStaging(uri: Uri) {
        if (!DocumentsContract.deleteDocument(resolver, uri)) {
            throw IOException("Could not remove an incomplete import")
        }
    }

    private fun publish(
        destination: Uri,
        staging: Uri,
        originalName: String,
        existingNames: Set<String>
    ): MediaDocument {
        val name = availableDocumentName(originalName, existingNames)
        val uri = DocumentsContract.renameDocument(resolver, staging, name)
            ?: throw IOException("Could not publish the completed file")
        return documents.documentOrNull(destination, uri) ?: MediaDocument(uri, name, "", null)
    }

    private suspend fun scanMedia(tree: Uri, rootId: String, destination: Uri): List<MediaDocument> {
        val remaining = ArrayDeque<String>().apply { add(rootId) }
        val visited = mutableSetOf<String>()
        val files = mutableListOf<MediaDocument>()
        val destinationId = DocumentsContract.getTreeDocumentId(destination)
        while (remaining.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val parent = remaining.removeFirst()
            if (!visited.add(parent)) continue
            for (document in documents.children(tree, parent)) {
                if (document.mime == Document.MIME_TYPE_DIR) {
                    val childId = DocumentsContract.getDocumentId(document.uri)
                    if (tree.authority != destination.authority || childId != destinationId) {
                        remaining.add(childId)
                    }
                } else if (document.isMedia()) {
                    files.add(document)
                }
            }
        }
        return files
    }

    private fun foldersOverlap(source: Uri, sourceId: String, destination: Uri, destinationId: String): Boolean {
        if (source.authority != destination.authority) return false
        if (sourceId == destinationId) return true
        if (source.authority != "com.android.externalstorage.documents") return false

        // Android's external storage documents use volume:path IDs.
        val sourcePath = sourceId.replace(':', '/').trimEnd('/') + "/"
        val destinationPath = destinationId.replace(':', '/').trimEnd('/') + "/"
        return sourcePath.startsWith(destinationPath, ignoreCase = true) ||
            destinationPath.startsWith(sourcePath, ignoreCase = true)
    }

    private fun documentUri(tree: Uri, id: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private inline fun <T> folderOperation(message: String, action: () -> T): T =
        try {
            action()
        } catch (e: IOException) {
            throw SyncException(message, e)
        } catch (e: SecurityException) {
            throw SyncException(message, e)
        }

    companion object {
        private const val STAGING_MIME = "application/octet-stream"

    }
}

internal class SyncException(message: String, cause: Throwable? = null) : IOException(message, cause)
