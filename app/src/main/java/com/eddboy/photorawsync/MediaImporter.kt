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
            FujiPairSave(context).recoverLocked(destination)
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

        val destinationRoot = documentUri(destination, destinationId)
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

        val recovered = mutableSetOf<String>()
        // Reconcile documents left by an app or device interruption before importing new files.
        for (entry in history.pending(destinationKey)) {
            val staging = destinationFiles.remove(entry.stagingName.lowercase(Locale.ROOT))
            if (entry.ready) {
                if (staging != null) {
                    val published = publish(staging.uri, entry.originalName, destinationFiles.keys)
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
        val replacements = history.replacements(destinationKey)
        var presentDigests: MutableSet<String>? = null
        var archivedDigests: Set<String>? = null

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
                val measureSize: ((Long) -> Unit)? = if (file.size == null) { bytes -> fileBytes = bytes } else null
                val digest = fingerprintMedia(resolver, file, onBytesProcessed = measureSize)
                if (recovered.remove(digest)) continue
                val wasCleared = digest in clearedDigests
                val alreadyInHistoryOrRoot = if (skipDeletedFiles && !wasCleared) {
                    history.contains(destinationKey, digest)
                } else {
                    val existing = presentDigests ?: fingerprintDestination(destinationFiles.values, media, replacements).also {
                        presentDigests = it
                    }
                    digest in existing
                }
                val alreadyImported = alreadyInHistoryOrRoot || run {
                    val existingArchives = archivedDigests ?: fingerprintArchives(
                        destination, destinationFiles.values, media, replacements
                    ).also { archivedDigests = it }
                    digest in existingArchives
                }
                if (alreadyImported) {
                    if (wasCleared) history.rememberPresentCopy(destinationKey, digest)
                    progress = progress.copy(skipped = progress.skipped + 1)
                } else {
                    progress = progress.copy(copying = true)
                    onProgress(progress)
                    val published = importFile(
                        file, digest, destinationRoot, destinationKey, destinationFiles.keys, history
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
                    destinationFiles[published.name.lowercase(Locale.ROOT)] = published
                    presentDigests?.add(digest)
                    progress = progress.copy(copied = progress.copied + 1)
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

    private suspend fun fingerprintArchives(
        folder: Uri,
        destinationFiles: Collection<MediaDocument>,
        sourceFiles: List<MediaDocument>,
        replacements: Map<String, List<EditedImport>>
    ): Set<String> {
        val archive = destinationFiles.rejectedDirectory() ?: return emptySet()
        val archivedFiles = folderOperation("Couldn’t check existing files in _rejected.") {
            documents.children(folder, DocumentsContract.getDocumentId(archive.uri))
        }
        return fingerprintDestination(archivedFiles, sourceFiles, replacements)
    }

    private suspend fun fingerprintDestination(
        destinationFiles: Collection<MediaDocument>,
        sourceFiles: List<MediaDocument>,
        replacements: Map<String, List<EditedImport>>
    ): MutableSet<String> = folderOperation("Couldn’t check existing files in the phone folder.") {
        val sourceSizes = sourceFiles.mapTo(mutableSetOf()) { it.size }
        replacements.values.flatten().mapTo(sourceSizes) { it.size }
        val digests = mutableSetOf<String>()
        for (document in destinationFiles) {
            if (document.mime == Document.MIME_TYPE_DIR) continue
            if (document.isTemporary) continue
            if (document.size != null && null !in sourceSizes && document.size !in sourceSizes) continue
            val digest = fingerprintMedia(resolver, document)
            digests.add(digest)
            replacements[digest]?.forEach { digests.add(it.originalDigest) }
        }
        digests
    }

    private suspend fun importFile(
        file: MediaDocument,
        digest: String,
        destinationRoot: Uri,
        destinationKey: String,
        existingNames: Set<String>,
        history: ImportHistory,
        onBytesCopied: (Long) -> Unit
    ): MediaDocument {
        val stageName = "$IMPORT_STAGING_PREFIX${UUID.randomUUID()}.part"
        val pending = PendingImport(digest, file.name, stageName)
        history.begin(destinationKey, pending)
        val staging = DocumentsContract.createDocument(resolver, destinationRoot, STAGING_MIME, stageName)
            ?: throw IOException("Could not create a temporary file")

        try {
            val copiedDigest = resolver.openOutputStream(staging, "wt")?.use { output ->
                fingerprintMedia(resolver, file, output, onBytesProcessed = onBytesCopied)
            } ?: throw IOException("Could not open the temporary file")
            if (copiedDigest != digest) throw IOException("The source file changed while copying")
        } catch (e: IOException) {
            discardIncomplete(staging, destinationKey, digest, history, e)
            throw e
        } catch (e: SecurityException) {
            discardIncomplete(staging, destinationKey, digest, history, e)
            throw e
        }

        // Commit the verified staging record before exposing the finished file under its real name.
        history.markReady(destinationKey, digest)
        val published = publish(staging, file.name, existingNames)
        history.finish(destinationKey, digest)
        return published
    }

    private fun discardIncomplete(
        staging: Uri,
        destination: String,
        digest: String,
        history: ImportHistory,
        error: Exception
    ) {
        try {
            deleteStaging(staging)
            history.discard(destination, digest)
        } catch (cleanupError: Exception) {
            error.addSuppressed(cleanupError)
        }
    }

    private fun deleteStaging(uri: Uri) {
        if (!DocumentsContract.deleteDocument(resolver, uri)) {
            throw IOException("Could not remove an incomplete import")
        }
    }

    private fun publish(staging: Uri, originalName: String, existingNames: Set<String>): MediaDocument {
        val name = availableDocumentName(originalName, existingNames)
        val uri = DocumentsContract.renameDocument(resolver, staging, name)
            ?: throw IOException("Could not publish the completed file")
        val displayName = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: name
        return MediaDocument(uri, displayName, "", null)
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
