package com.eddboy.photorawsync

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal class GalleryReplacementRolledBack(cause: Exception, val restored: List<MediaDocument>) : IOException(cause)

internal class GalleryFileReplacement(private val context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)

    data class Replacement(
        val role: String,
        val name: String,
        val original: MediaDocument?,
        val originalDigest: String?,
        val mime: String = "application/octet-stream",
        val write: suspend (OutputStream) -> Unit
    )

    suspend fun recoverLocked(folder: Uri) {
        publication.withLock { recover(folder) }
    }

    suspend fun <T> listConsistently(folder: Uri, list: () -> T): T = publication.withLock {
        recover(folder)
        list()
    }

    // Callers hold destinationOperations through preparation and replacement.
    suspend fun replaceLocked(folder: Uri, parent: String, replacements: List<Replacement>): List<MediaDocument> =
        publication.withLock {
            recover(folder)
            replace(folder, parent, replacements)
        }

    private suspend fun recover(folder: Uri): Recovery? {
        val journal = journal(folder)
        val pending = try {
            Transaction.decode(JSONObject(journal.readFully().toString(Charsets.UTF_8)))
        } catch (_: FileNotFoundException) {
            return null
        }
        return withContext(NonCancellable) {
            val directory = Directory(folder, pending.parent)
            val files = when (pending.phase) {
                Phase.STAGING -> {
                    pending.members.forEach { directory.find(it.stage)?.let(directory::remove) }
                    emptyList()
                }
                Phase.PUBLISHING -> rollback(folder, directory, pending.members)
                Phase.COMMITTED -> finish(folder, directory, pending.members, verify = true)
            }
            journal.delete()
            if (pending.phase != Phase.STAGING) destinationFileChanges.update { it + 1 }
            Recovery(pending.phase, files)
        }
    }

    private suspend fun replace(folder: Uri, parent: String, replacements: List<Replacement>): List<MediaDocument> {
        val directory = Directory(folder, parent)
        val journal = journal(folder)
        val token = "${IMPORT_STAGING_PREFIX}pair-${UUID.randomUUID()}"
        val draft = Transaction(parent, Phase.STAGING, replacements.map { file ->
            val prefix = "$token-${file.role}"
            val stage = if (file.mime == "image/jpeg") "$prefix.stage.jpg" else "$prefix.stage"
            Member(file.name, file.original, file.originalDigest, stage, "$prefix.backup")
        })
        try {
            store(journal, draft)
            val staged = draft.members.zip(replacements).map { (member, file) ->
                directory.stage(member, file.mime, file.write)
            }
            val publishing = draft.copy(phase = Phase.PUBLISHING, members = staged)
            currentCoroutineContext().ensureActive()

            return withContext(NonCancellable) {
                for (member in staged) directory.checkOriginal(member)
                store(journal, publishing)
                for (member in staged) {
                    member.original?.let { directory.rename(it, member.backup) }
                }
                for (member in staged) {
                    val file = directory.find(member.stage) ?: throw IOException("Lost a staged replacement")
                    val published = directory.rename(file, member.name)
                    directory.checkDigest(published, member.editedDigest)
                }
                val committed = publishing.copy(phase = Phase.COMMITTED)
                store(journal, committed)
                val updated = finish(folder, directory, committed.members, verify = false)
                journal.delete()
                destinationFileChanges.update { it + 1 }
                updated
            }
        } catch (error: Exception) {
            val recovery = try {
                recover(folder)
            } catch (recoveryError: Exception) {
                error.addSuppressed(recoveryError)
                null
            }
            if (error is CancellationException) throw error
            when (recovery?.phase) {
                Phase.COMMITTED -> return recovery.files
                Phase.PUBLISHING -> throw GalleryReplacementRolledBack(error, recovery.files)
                else -> Unit
            }
            if (error is SQLiteException) throw IOException("Could not update the gallery records", error)
            throw error
        }
    }

    private suspend fun rollback(
        folder: Uri,
        directory: Directory,
        members: List<Member>
    ): List<MediaDocument> {
        val restored = mutableMapOf<MediaDocument, String>()
        for (member in members.asReversed()) {
            val backup = directory.find(member.backup)
            val published = directory.find(member.name)
            if (backup != null || member.original == null) {
                if (backup != null) directory.checkDigest(backup, checkNotNull(member.originalDigest))
                if (published != null) {
                    directory.checkDigest(published, member.editedDigest)
                    directory.remove(published)
                }
                if (backup != null) {
                    val original = directory.rename(backup, member.name)
                    restored[original] = checkNotNull(member.originalDigest)
                }
            } else if (published != null) {
                val digest = checkNotNull(member.originalDigest)
                directory.checkDigest(published, digest)
                restored[published] = digest
            } else {
                throw IOException("Could not find the original ${member.name}")
            }
            directory.find(member.stage)?.let(directory::remove)
        }
        val originals = members.mapNotNull(Member::original)
        GalleryThumbnailCache.get(context).invalidate((originals + restored.keys).mapTo(mutableSetOf(), MediaDocument::uri))
        GalleryRatings.get(context).replaceDocuments(folder, originals, restored)
        return restored.keys.toList()
    }

    private suspend fun finish(
        folder: Uri,
        directory: Directory,
        members: List<Member>,
        verify: Boolean
    ): List<MediaDocument> {
        val updated = members.associate { member ->
            val file = directory.find(member.name) ?: throw IOException("Could not find the saved ${member.name}")
            if (verify) directory.checkDigest(file, member.editedDigest)
            file to member
        }
        ImportHistory(context).use { history ->
            val destination = folder.toString()
            for ((file, member) in updated) {
                if (file.size == member.editedSize) {
                    history.rememberFingerprint(destination, file, member.editedDigest)
                } else {
                    history.forgetFingerprint(destination, file)
                }
                val original = member.originalDigest ?: continue
                history.rememberReplacement(destination, file.name, original, member.editedDigest, member.editedSize)
            }
        }
        val originals = members.mapNotNull(Member::original)
        GalleryThumbnailCache.get(context).invalidate((originals + updated.keys).mapTo(mutableSetOf(), MediaDocument::uri))
        GalleryRatings.get(context).replaceDocuments(folder, originals, updated.mapValues { it.value.editedDigest })
        for (member in members) directory.find(member.backup)?.let(directory::remove)
        return updated.keys.toList()
    }

    private inner class Directory(private val folder: Uri, private val parent: String) {
        fun find(name: String): MediaDocument? = documents.children(folder, parent).singleOrNull { it.name == name }

        suspend fun checkOriginal(member: Member) {
            val file = find(member.name)
            if (file != member.original) throw IOException("The phone files changed while saving")
            if (file != null) checkDigest(file, checkNotNull(member.originalDigest))
        }

        suspend fun checkDigest(file: MediaDocument, digest: String) {
            if (fingerprintMedia(resolver, file) != digest) throw IOException("The phone files changed while saving")
        }

        suspend fun stage(member: Member, mime: String, write: suspend (OutputStream) -> Unit): Member {
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(folder, parent)
            val uri = DocumentsContract.createDocument(resolver, parentUri, mime, member.stage)
                ?: throw IOException("Could not stage ${member.name}")
            val file = documents.document(folder, uri)
            if (file.name != member.stage) {
                remove(file)
                throw IOException("The phone folder changed the staging filename")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Could not write ${member.name}")
            DigestOutputStream(output.buffered(), digest).use { write(it) }
            val expected = digest.digest().hex()
            var size = 0L
            val written = documents.document(folder, uri)
            if (fingerprintMedia(resolver, written, onBytesProcessed = { size = it }) != expected || size <= 0) {
                throw IOException("Could not verify the staged ${member.name}")
            }
            return member.copy(editedDigest = expected, editedSize = size)
        }

        fun rename(file: MediaDocument, name: String): MediaDocument {
            val uri = try {
                DocumentsContract.renameDocument(resolver, file.uri, name)
            } catch (error: IllegalArgumentException) {
                throw IOException("Could not rename ${file.name}", error)
            } ?: throw IOException("Could not rename ${file.name}")
            val renamed = documents.document(folder, uri)
            if (renamed.name != name) {
                DocumentsContract.renameDocument(resolver, renamed.uri, file.name)
                throw IOException("The phone folder changed the requested filename")
            }
            return renamed
        }

        fun remove(file: MediaDocument) {
            if (!DocumentsContract.deleteDocument(resolver, file.uri)) {
                throw IOException("Could not remove ${file.name}")
            }
        }
    }

    private fun journal(folder: Uri): AtomicFile {
        val key = MessageDigest.getInstance("SHA-256").digest(folder.toString().toByteArray()).hex()
        // Keep the existing name and encoding so upgrades recover pending RAW saves.
        return AtomicFile(File(context.filesDir, "fuji-pair-$key.json"))
    }

    private fun store(file: AtomicFile, transaction: Transaction) {
        val bytes = transaction.encode().toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        file.finishWrite(output)
        if (!file.readFully().contentEquals(bytes)) throw IOException("Could not record the file replacement")
    }

    private data class Recovery(val phase: Phase, val files: List<MediaDocument>)

    private enum class Phase { STAGING, PUBLISHING, COMMITTED }

    private data class Transaction(val parent: String, val phase: Phase, val members: List<Member>) {
        fun encode(): JSONObject = JSONObject()
            .put("parent", parent)
            .put("phase", phase.name)
            .put("members", JSONArray(members.map(Member::encode)))

        companion object {
            fun decode(json: JSONObject): Transaction {
                val members = json.getJSONArray("members")
                return Transaction(json.getString("parent"), Phase.valueOf(json.getString("phase")),
                    List(members.length()) { Member.decode(members.getJSONObject(it)) })
            }
        }
    }

    private data class Member(
        val name: String,
        val original: MediaDocument?,
        val originalDigest: String?,
        val stage: String,
        val backup: String,
        val editedDigest: String = "",
        val editedSize: Long = 0
    ) {
        fun encode(): JSONObject = JSONObject().put("name", name)
            .put("stage", stage).put("backup", backup)
            .put("digest", editedDigest).put("size", editedSize)
            .apply {
                original?.let {
                    put("original", JSONObject().put("uri", it.uri.toString()).put("mime", it.mime)
                        .put("size", it.size ?: JSONObject.NULL).put("modified", it.modified)
                        .put("flags", it.flags).put("digest", originalDigest))
                }
            }

        companion object {
            fun decode(json: JSONObject): Member {
                val name = json.getString("name")
                val original = json.optJSONObject("original")
                val file = original?.let {
                    MediaDocument(Uri.parse(it.getString("uri")), name, it.getString("mime"),
                        if (it.isNull("size")) null else it.getLong("size"),
                        it.getLong("modified"), it.getInt("flags"))
                }
                return Member(name, file, original?.getString("digest"), json.getString("stage"),
                    json.getString("backup"), json.getString("digest"), json.getLong("size"))
            }
        }
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

    private companion object {
        val publication = Mutex()
    }
}
