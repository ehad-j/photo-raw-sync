package com.eddboy.photorawsync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal data class ImportProgress(
    val total: Int? = null,
    val copied: Int = 0,
    val skipped: Int = 0,
    val currentFile: String? = null
)

internal class MediaImporter(private val context: Context) {
    private val resolver = context.contentResolver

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
    ): ImportProgress = syncLock.withLock {
        ImportHistory(context).use { history ->
            syncFolders(source, destination, history, skipDeletedFiles, onProgress)
        }
    }

    suspend fun clearDeletedHistory() = syncLock.withLock {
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
            children(destination, destinationId).associateByTo(mutableMapOf()) { it.name.lowercase(Locale.ROOT) }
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
        var presentDigests: MutableSet<String>? = null

        for (file in media) {
            currentCoroutineContext().ensureActive()
            progress = progress.copy(currentFile = file.name)
            onProgress(progress)
            try {
                val digest = fingerprint(file)
                if (recovered.remove(digest)) continue
                val wasCleared = digest in clearedDigests
                val alreadyImported = if (skipDeletedFiles && !wasCleared) {
                    history.contains(destinationKey, digest)
                } else {
                    val existing = presentDigests ?: fingerprintDestination(destinationFiles.values, media).also {
                        presentDigests = it
                    }
                    digest in existing
                }
                if (alreadyImported) {
                    if (wasCleared) history.rememberPresentCopy(destinationKey, digest)
                    progress = progress.copy(skipped = progress.skipped + 1)
                } else {
                    val published = importFile(
                        file, digest, destinationRoot, destinationKey, destinationFiles.keys, history
                    )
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
        return progress.copy(currentFile = null)
    }

    private suspend fun fingerprintDestination(
        destinationFiles: Collection<MediaDocument>,
        sourceFiles: List<MediaDocument>
    ): MutableSet<String> = folderOperation("Couldn’t check existing files in the phone folder.") {
        val sourceSizes = sourceFiles.mapTo(mutableSetOf()) { it.size }
        val digests = mutableSetOf<String>()
        for (document in destinationFiles) {
            if (document.mime == Document.MIME_TYPE_DIR) continue
            if (document.name.startsWith(STAGING_PREFIX) || MEDIA_STORE_TEMP_NAME.matches(document.name)) continue
            if (document.size != null && null !in sourceSizes && document.size !in sourceSizes) continue
            digests.add(fingerprint(document))
        }
        digests
    }

    private suspend fun importFile(
        file: MediaDocument,
        digest: String,
        destinationRoot: Uri,
        destinationKey: String,
        existingNames: Set<String>,
        history: ImportHistory
    ): MediaDocument {
        val stageName = "$STAGING_PREFIX${UUID.randomUUID()}.part"
        val pending = PendingImport(digest, file.name, stageName)
        history.begin(destinationKey, pending)
        val staging = DocumentsContract.createDocument(resolver, destinationRoot, STAGING_MIME, stageName)
            ?: throw IOException("Could not create a temporary file")

        try {
            val copiedDigest = resolver.openOutputStream(staging, "wt")?.use { output ->
                fingerprint(file, output)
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
        val name = availableName(originalName, existingNames)
        val uri = DocumentsContract.renameDocument(resolver, staging, name)
            ?: throw IOException("Could not publish the completed file")
        val displayName = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: name
        return MediaDocument(uri, displayName, "", null)
    }

    private fun availableName(name: String, existingNames: Set<String>): String {
        if (name.lowercase(Locale.ROOT) !in existingNames) return name
        val stem = name.substringBeforeLast('.', name)
        val suffix = name.removePrefix(stem)
        var number = 2
        while (true) {
            val candidate = "$stem ($number)$suffix"
            if (candidate.lowercase(Locale.ROOT) !in existingNames) return candidate
            number++
        }
    }

    private suspend fun fingerprint(file: MediaDocument, output: OutputStream? = null): String {
        val job = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        var size = 0L
        val input = resolver.openInputStream(file.uri) ?: throw IOException("Could not open source file")
        input.use {
            while (true) {
                job.ensureActive()
                val count = it.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                size += count
            }
        }
        if (file.size != null && size != file.size) throw IOException("Could not read the entire source file")
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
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
            for (document in children(tree, parent)) {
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

    private fun children(tree: Uri, parentId: String): List<MediaDocument> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return resolver.query(uri, PROJECTION, null, null)?.use { cursor ->
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                cursor.extras.getString(DocumentsContract.EXTRA_ERROR) != null
            ) {
                throw IOException("Folder listing unavailable")
            }
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1)
                    val mime = cursor.getString(2).orEmpty()
                    val size = if (cursor.isNull(3)) null else cursor.getLong(3).takeIf { it >= 0 }
                    add(MediaDocument(documentUri(tree, id), name, mime, size))
                }
            }
        } ?: throw IOException("Could not read the folder")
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

    private data class MediaDocument(val uri: Uri, val name: String, val mime: String, val size: Long?) {
        fun isMedia(): Boolean = mime.startsWith("image/") || mime.startsWith("video/") ||
            name.substringAfterLast('.', "").lowercase(Locale.ROOT) in CAMERA_EXTENSIONS
    }

    companion object {
        private val syncLock = Mutex()
        private const val STAGING_MIME = "application/octet-stream"
        private const val STAGING_PREFIX = ".photorawsync-"
        // MediaStore may leave trashed or pending items beside the active copies.
        private val MEDIA_STORE_TEMP_NAME = Regex("""\.(pending|trashed)-\d+-.+""", RegexOption.IGNORE_CASE)
        private val CAMERA_EXTENSIONS = setOf("raf", "jpg", "jpeg", "heif", "heic", "mov", "mp4")
        private val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE
        )
    }
}

internal class SyncException(message: String, cause: Throwable? = null) : IOException(message, cause)
