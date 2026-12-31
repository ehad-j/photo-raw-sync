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

internal class GalleryMoveException(
    @get:StringRes val explanation: Int,
    val needsReload: Boolean = false,
    cause: Exception? = null
) : IOException(cause)

internal data class GalleryMoveSummary(val moved: Int, val failed: Int, @get:StringRes val explanation: Int?)

internal class GalleryMoves(
    context: Context,
    private val ratings: GalleryRatings = GalleryRatings.get(context)
) {
    private val replacement = GalleryFileReplacement(context.applicationContext)
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)

    suspend fun moveTo(folder: Uri, item: GalleryItem, target: GalleryFolder): GalleryItem =
        destinationOperations.withLock {
            withContext(Dispatchers.IO) {
                try {
                    replacement.recoverLocked(folder)
                    val root = directory(folder, DocumentsContract.getTreeDocumentId(folder))
                    if (target == GalleryFolder.ACTIVE) {
                        if (item.filedIn(GalleryFolder.ACTIVE)) {
                            val state = ratings.setCullingFolder(folder, item, target).await()
                            return@withContext item.withCulling(state)
                        }
                        val origin = item.cullingFolder
                        transfer(folder, item, filedDirectory(folder, root, origin, create = false), root, target)
                    } else {
                        if (item.files.filter { it.galleryFolder != target }.any { !supportsMove(it) }) {
                            throw GalleryMoveException(R.string.cull_move_unsupported)
                        }
                        transfer(folder, item, root, filedDirectory(folder, root, target, create = true), target)
                    }
                } finally {
                    destinationFileChanges.update { it + 1 }
                }
            }
        }

    /** Finish transfers for items marked before their files could be moved. */
    suspend fun movePending(folder: Uri, items: List<GalleryItem>, target: GalleryFolder): GalleryMoveSummary =
        withContext(Dispatchers.IO) {
            destinationOperations.withLock {
                try {
                    replacement.recoverLocked(folder)
                    val pending = items.filter { it.cullingFolder == target && !it.filedIn(target) }
                    if (pending.isEmpty()) return@withLock GalleryMoveSummary(0, 0, null)
                    val root = directory(folder, DocumentsContract.getTreeDocumentId(folder))
                    val ready = pending.filter { item ->
                        item.files.filter { it.galleryFolder != target }.all(::supportsMove)
                    }
                    if (ready.isEmpty()) {
                        return@withLock GalleryMoveSummary(0, pending.size, R.string.cull_move_unsupported)
                    }
                    val archive = filedDirectory(folder, root, target, create = true)
                    var moved = 0
                    var reason = R.string.cull_move_unsupported.takeIf { ready.size != pending.size }
                    for (item in ready) {
                        currentCoroutineContext().ensureActive()
                        try {
                            transfer(folder, item, root, archive, target)
                            moved++
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            reason = if (e is GalleryMoveException) e.explanation else R.string.cull_move_failed
                        }
                    }
                    GalleryMoveSummary(moved, pending.size - moved, reason)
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
        target: GalleryFolder
    ): GalleryItem {
        val pending = item.files.filter { it.galleryFolder != target }.map { file ->
            from.files[file.uri]?.takeIf { it.size == file.size && it.modified == file.modified }
                ?: throw GalleryMoveException(R.string.cull_move_stale)
        }
        if (pending.any { !supportsMove(it) }) throw GalleryMoveException(R.string.cull_move_unsupported)
        val members = item.files.mapTo(mutableSetOf(), MediaDocument::uri)
        val occupied = to.files.values.filter { it.uri !in members }
        if (pending.any { file -> occupied.any { conflicts(file, it) } }) {
            throw GalleryMoveException(R.string.cull_move_conflict)
        }

        // Finish or roll back this item even when the user leaves the screen.
        return withContext(NonCancellable) {
            val moved = mutableListOf<Transfer>()
            try {
                val requested = if (target == GalleryFolder.ACTIVE) item.cullingFolder else target
                val decision = ratings.prepareMove(folder, item, requested)
                for (file in pending) {
                    val uri = moveDocument(folder, file.uri, from.uri, to.uri)
                    val transfer = Transfer(file, uri)
                    moved.add(transfer)
                    val current = documents.document(folder, uri).copy(galleryFolder = target)
                    transfer.current = current
                    ratings.relocate(folder, listOf(file), current)
                }
                val replacements = moved.associate { it.original.uri to requireNotNull(it.current) }
                val transferred = item.withDocuments(replacements)
                val state = if (target == GalleryFolder.ACTIVE) {
                    ratings.setCullingFolder(folder, transferred, target).await()
                } else {
                    decision
                }
                for ((original, current) in replacements) {
                    from.files.remove(original)
                    to.files[current.uri] = current
                }
                transferred.withCulling(state)
            } catch (error: Exception) {
                val rolledBack = mutableMapOf<Uri, MediaDocument>()
                var incomplete = false
                for (transfer in moved.asReversed()) {
                    try {
                        val uri = moveDocument(folder, transfer.uri, to.uri, from.uri)
                        val restored = documents.document(folder, uri)
                            .copy(galleryFolder = transfer.original.galleryFolder)
                        ratings.relocate(folder, listOfNotNull(transfer.current, transfer.original), restored)
                        rolledBack[transfer.original.uri] = restored
                        from.files.remove(transfer.original.uri)
                        from.files[restored.uri] = restored
                    } catch (rollback: Exception) {
                        incomplete = true
                        error.addSuppressed(rollback)
                        from.files.remove(transfer.original.uri)
                        transfer.current?.let { to.files[it.uri] = it }
                    }
                }
                // Keep the decision for an interrupted pair. A clean rollback restores its prior state.
                if (target != GalleryFolder.ACTIVE && item.cullingFolder != target && !incomplete) {
                    try {
                        ratings.setCullingFolder(folder, item.withDocuments(rolledBack), item.cullingFolder).await()
                    } catch (rollback: Exception) {
                        incomplete = true
                        error.addSuppressed(rollback)
                    }
                }
                if (incomplete) {
                    val explanation = (error as? GalleryMoveException)?.explanation
                        ?: if (target == GalleryFolder.ACTIVE) R.string.cull_restore_failed else R.string.cull_move_failed
                    throw GalleryMoveException(explanation, needsReload = true, cause = error)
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

    private fun filedDirectory(folder: Uri, root: Directory, target: GalleryFolder, create: Boolean): Directory {
        val name = requireNotNull(target.directoryName)
        val existing = root.files.values.cullingDirectory(target)
        if (existing != null) return directory(folder, DocumentsContract.getDocumentId(existing.uri))
        val conflict = if (target == GalleryFolder.SELECTED) R.string.cull_selected_folder_conflict
            else R.string.cull_folder_conflict
        if (root.files.values.any { it.name.equals(name, ignoreCase = true) }) {
            throw GalleryMoveException(conflict)
        }
        if (!create) throw GalleryMoveException(R.string.cull_move_stale)
        val created = DocumentsContract.createDocument(resolver, root.uri, Document.MIME_TYPE_DIR, name)
            ?: throw GalleryMoveException(R.string.cull_move_failed)
        val document = documents.document(folder, created)
        if (document.name != name) throw GalleryMoveException(conflict)
        return directory(folder, DocumentsContract.getDocumentId(document.uri))
    }

    private fun directory(folder: Uri, id: String): Directory = Directory(
        DocumentsContract.buildDocumentUriUsingTree(folder, id),
        documents.children(folder, id).associateByTo(mutableMapOf(), MediaDocument::uri)
    )

    private fun moveDocument(folder: Uri, file: Uri, from: Uri, to: Uri): Uri {
        val result = DocumentsContract.moveDocument(resolver, file, from, to)
            ?: throw GalleryMoveException(R.string.cull_move_failed)
        return DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getDocumentId(result))
    }

    private data class Directory(val uri: Uri, val files: MutableMap<Uri, MediaDocument>)
    private data class Transfer(val original: MediaDocument, val uri: Uri, var current: MediaDocument? = null)

}
