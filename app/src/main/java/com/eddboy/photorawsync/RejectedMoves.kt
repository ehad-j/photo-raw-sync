package com.eddboy.photorawsync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal val destinationOperations = Mutex()
internal val destinationFileChanges = MutableStateFlow(0L)

internal class RejectedMoveException(@get:StringRes val explanation: Int) : IOException()

internal data class RejectedMoveSummary(val moved: Int, val failed: Int, @get:StringRes val explanation: Int?)

internal class RejectedMoves(
    context: Context,
    private val ratings: GalleryRatings = GalleryRatings.get(context)
) {
    private val pairedSave = FujiPairSave(context.applicationContext)
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)

    suspend fun reject(folder: Uri, item: GalleryItem): GalleryItem = withContext(Dispatchers.IO) {
        destinationOperations.withLock {
            try {
                pairedSave.recoverLocked(folder)
                val root = directory(folder, DocumentsContract.getTreeDocumentId(folder))
                if (item.files.filterNot(MediaDocument::inRejectedFolder).any { !supportsMove(it) }) {
                    throw RejectedMoveException(R.string.cull_move_unsupported)
                }
                transfer(folder, item, root, archive(folder, root, create = true), intoArchive = true)
            } finally {
                destinationFileChanges.update { it + 1 }
            }
        }
    }

    /** Finish transfers for items marked by older versions or interrupted during a move. */
    suspend fun move(folder: Uri, items: List<GalleryItem>): RejectedMoveSummary = withContext(Dispatchers.IO) {
        destinationOperations.withLock {
            try {
                pairedSave.recoverLocked(folder)
                val pending = items.filter { it.rejected && !it.archived }
                if (pending.isEmpty()) return@withLock RejectedMoveSummary(0, 0, null)
                val root = directory(folder, DocumentsContract.getTreeDocumentId(folder))
                // Validate support before creating a folder for files the provider cannot move.
                val ready = pending.filter { item ->
                    item.files.filterNot(MediaDocument::inRejectedFolder).all(::supportsMove)
                }
                if (ready.isEmpty()) {
                    return@withLock RejectedMoveSummary(0, pending.size, R.string.cull_move_unsupported)
                }
                val archive = archive(folder, root, create = true)
                var moved = 0
                var reason = R.string.cull_move_unsupported.takeIf { ready.size != pending.size }
                for (item in ready) {
                    currentCoroutineContext().ensureActive()
                    try {
                        transfer(folder, item, root, archive, intoArchive = true)
                        moved++
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        reason = if (e is RejectedMoveException) e.explanation else R.string.cull_move_failed
                    }
                }
                RejectedMoveSummary(moved, pending.size - moved, reason)
            } finally {
                destinationFileChanges.update { it + 1 }
            }
        }
    }

    suspend fun restore(folder: Uri, item: GalleryItem): GalleryItem = withContext(Dispatchers.IO) {
        destinationOperations.withLock {
            try {
                pairedSave.recoverLocked(folder)
                val root = directory(folder, DocumentsContract.getTreeDocumentId(folder))
                transfer(folder, item, archive(folder, root, create = false), root, intoArchive = false)
            } finally {
                destinationFileChanges.update { it + 1 }
            }
        }
    }

    private suspend fun transfer(
        folder: Uri,
        item: GalleryItem,
        from: Directory,
        to: Directory,
        intoArchive: Boolean
    ): GalleryItem {
        val pending = item.files.filter { it.inRejectedFolder != intoArchive }.map { file ->
            from.files[file.uri]?.takeIf { it.size == file.size && it.modified == file.modified }
                ?: throw RejectedMoveException(R.string.cull_move_stale)
        }
        if (pending.any { !supportsMove(it) }) throw RejectedMoveException(R.string.cull_move_unsupported)
        val members = item.files.mapTo(mutableSetOf(), MediaDocument::uri)
        val occupied = to.files.values.filter { it.uri !in members }
        if (pending.any { file -> occupied.any { conflicts(file, it) } }) {
            throw RejectedMoveException(R.string.cull_move_conflict)
        }

        // Finish or roll back this item even when the user leaves the screen.
        return withContext(NonCancellable) {
            val moved = mutableListOf<Transfer>()
            try {
                ratings.prepareMove(folder, item)
                for (file in pending) {
                    val uri = moveDocument(folder, file.uri, from.uri, to.uri)
                    val transfer = Transfer(file, uri)
                    moved.add(transfer)
                    val current = documents.document(folder, uri).copy(inRejectedFolder = intoArchive)
                    transfer.current = current
                    ratings.relocate(folder, listOf(file), current)
                }
                val replacements = moved.associate { it.original.uri to requireNotNull(it.current) }
                val transferred = item.withDocuments(replacements).copy(rejected = intoArchive)
                if (!intoArchive) ratings.setRejected(folder, transferred, false).await()
                for ((original, current) in replacements) {
                    from.files.remove(original)
                    to.files[current.uri] = current
                }
                transferred
            } catch (error: Exception) {
                val rolledBack = mutableMapOf<Uri, MediaDocument>()
                for (transfer in moved.asReversed()) {
                    try {
                        val uri = moveDocument(folder, transfer.uri, to.uri, from.uri)
                        val restored = documents.document(folder, uri)
                            .copy(inRejectedFolder = transfer.original.inRejectedFolder)
                        ratings.relocate(folder, listOfNotNull(transfer.current, transfer.original), restored)
                        rolledBack[transfer.original.uri] = restored
                        from.files.remove(transfer.original.uri)
                        from.files[restored.uri] = restored
                    } catch (rollback: Exception) {
                        error.addSuppressed(rollback)
                        from.files.remove(transfer.original.uri)
                        transfer.current?.let { to.files[it.uri] = it }
                    }
                }
                // Keep an interrupted pair recoverable. If a fresh rejection failed cleanly,
                // return the item to its prior active state.
                if (intoArchive && !item.rejected && error.suppressed.isEmpty()) {
                    try {
                        ratings.setRejected(folder, item.withDocuments(rolledBack), false).await()
                    } catch (rollback: Exception) {
                        error.addSuppressed(rollback)
                    }
                }
                throw error
            }
        }
    }

    private fun GalleryItem.withDocuments(replacements: Map<Uri, MediaDocument>): GalleryItem =
        copy(
            primary = replacements[primary.uri] ?: primary,
            rawAlternative = rawAlternative?.let { replacements[it.uri] ?: it }
        )

    private fun supportsMove(file: MediaDocument): Boolean =
        file.flags and Document.FLAG_SUPPORTS_MOVE != 0

    private fun conflicts(file: MediaDocument, existing: MediaDocument): Boolean {
        if (file.name.equals(existing.name, ignoreCase = true)) return true
        if (!(file.isJpeg || file.isRaw) || !(existing.isJpeg || existing.isRaw)) return false
        return file.name.substringBeforeLast('.').lowercase(Locale.ROOT) ==
            existing.name.substringBeforeLast('.').lowercase(Locale.ROOT)
    }

    private fun archive(folder: Uri, root: Directory, create: Boolean): Directory {
        val existing = root.files.values.rejectedDirectory()
        if (existing != null) return directory(folder, DocumentsContract.getDocumentId(existing.uri))
        if (root.files.values.any { it.name.equals(REJECTED_FOLDER_NAME, ignoreCase = true) }) {
            throw RejectedMoveException(R.string.cull_folder_conflict)
        }
        if (!create) throw RejectedMoveException(R.string.cull_move_stale)
        val created = DocumentsContract.createDocument(resolver, root.uri, Document.MIME_TYPE_DIR, REJECTED_FOLDER_NAME)
            ?: throw RejectedMoveException(R.string.cull_move_failed)
        val document = documents.document(folder, created)
        if (document.name != REJECTED_FOLDER_NAME) throw RejectedMoveException(R.string.cull_folder_conflict)
        return directory(folder, DocumentsContract.getDocumentId(document.uri))
    }

    private fun directory(folder: Uri, id: String): Directory = Directory(
        DocumentsContract.buildDocumentUriUsingTree(folder, id),
        documents.children(folder, id).associateByTo(mutableMapOf(), MediaDocument::uri)
    )

    private fun moveDocument(folder: Uri, file: Uri, from: Uri, to: Uri): Uri {
        val result = DocumentsContract.moveDocument(resolver, file, from, to)
            ?: throw RejectedMoveException(R.string.cull_move_failed)
        return DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getDocumentId(result))
    }

    private data class Directory(val uri: Uri, val files: MutableMap<Uri, MediaDocument>)
    private data class Transfer(val original: MediaDocument, val uri: Uri, var current: MediaDocument? = null)

}
