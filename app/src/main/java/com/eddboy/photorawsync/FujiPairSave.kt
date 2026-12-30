package com.eddboy.photorawsync

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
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
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal class FujiPairSave(private val context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)

    suspend fun save(folder: Uri, item: GalleryItem, raf: MediaDocument, jpeg: InputStream, edit: FujiSavedEdit): GalleryItem =
        withContext(Dispatchers.IO) {
            destinationOperations.withLock {
                pairPublication.withLock { saveLocked(folder, item, raf, jpeg, edit) }
            }
        }

    suspend fun recoverLocked(folder: Uri) = pairPublication.withLock { recover(folder) }

    suspend fun <T> listConsistently(folder: Uri, list: () -> T): T = pairPublication.withLock {
        recover(folder)
        list()
    }

    private suspend fun recover(folder: Uri) {
        val journal = journal(folder)
        val pending = try {
            Transaction.decode(JSONObject(journal.readFully().toString(Charsets.UTF_8)))
        } catch (_: FileNotFoundException) {
            return
        }
        withContext(NonCancellable) {
            val directory = Directory(folder, pending.parent)
            when (pending.phase) {
                Phase.STAGING -> pending.members.forEach { directory.find(it.stage)?.let(directory::remove) }
                Phase.PUBLISHING -> rollback(folder, directory, pending.members)
                Phase.COMMITTED -> finish(folder, directory, pending.members, verify = true)
            }
            journal.delete()
            if (pending.phase != Phase.STAGING) destinationFileChanges.update { it + 1 }
        }
    }

    private suspend fun saveLocked(
        folder: Uri,
        item: GalleryItem,
        raf: MediaDocument,
        jpeg: InputStream,
        edit: FujiSavedEdit
    ): GalleryItem {
        recover(folder)
        val rootId = DocumentsContract.getTreeDocumentId(folder)
        val parent = if (raf.galleryFolder != GalleryFolder.ACTIVE) {
            val archive = documents.children(folder, rootId).cullingDirectory(raf.galleryFolder)
                ?: throw IOException("Could not find the photo’s folder")
            DocumentsContract.getDocumentId(archive.uri)
        } else rootId
        val directory = Directory(folder, parent)
        val siblings = documents.children(folder, parent)
        val stem = raf.name.substringBeforeLast('.')
        val sameStem = siblings.filter {
            it.isGalleryMedia() && it.name.substringBeforeLast('.').equals(stem, ignoreCase = true)
        }
        val originalRaf = sameStem.filter(MediaDocument::isRaw).singleOrNull()?.takeIf {
            it.uri == raf.uri && it.size == raf.size && it.modified == raf.modified
        } ?: throw IOException("The RAF changed or its filename is ambiguous")
        val jpegs = sameStem.filter(MediaDocument::isJpeg)
        val originalJpeg = jpegs.singleOrNull()
        val expectedJpeg = item.files.singleOrNull(MediaDocument::isJpeg)
        if (jpegs.size > 1 || originalJpeg?.uri != expectedJpeg?.uri ||
            originalJpeg?.size != expectedJpeg?.size || originalJpeg?.modified != expectedJpeg?.modified
        ) {
            throw IOException("The JPEG pairing changed or its filename is ambiguous")
        }
        for (original in listOfNotNull(originalRaf, originalJpeg)) {
            if (original.flags and Document.FLAG_SUPPORTS_RENAME == 0) {
                throw IOException("The phone folder does not support replacing these files")
            }
        }
        val jpegName = originalJpeg?.name ?: "$stem.jpg"
        if (originalJpeg == null && siblings.any { it.name.equals(jpegName, ignoreCase = true) }) {
            throw IOException("The JPEG filename is already in use")
        }

        val localRaf = File.createTempFile("fuji-pair-source-", ".raf", context.cacheDir)
        val journal = journal(folder)
        val token = "${IMPORT_STAGING_PREFIX}pair-${UUID.randomUUID()}"
        try {
            val rafDigest = localRaf.outputStream().buffered().use { fingerprintMedia(resolver, originalRaf, it) }
            val jpegDigest = originalJpeg?.let { fingerprintMedia(resolver, it) }
            val draft = Transaction(parent, Phase.STAGING, listOf(
                Member(originalRaf.name, originalRaf, rafDigest, "$token-raw.stage", "$token-raw.backup"),
                Member(jpegName, originalJpeg, jpegDigest, "$token-jpeg.stage", "$token-jpeg.backup")
            ))
            store(journal, draft)
            val editedRaf = directory.stage(draft.members[0]) { output ->
                RandomAccessFile(localRaf, "r").use { FujiRafEdits.write(it, output, edit) }
            }
            val editedJpeg = directory.stage(draft.members[1]) { jpeg.copyTo(it) }
            val publishing = draft.copy(phase = Phase.PUBLISHING, members = listOf(editedRaf, editedJpeg))
            currentCoroutineContext().ensureActive()

            return withContext(NonCancellable) {
                for (member in publishing.members) directory.checkOriginal(member)
                store(journal, publishing)
                for (member in publishing.members) {
                    member.original?.let { directory.rename(it, member.backup) }
                }
                for (member in publishing.members) {
                    val staged = directory.find(member.stage) ?: throw IOException("Lost a staged replacement")
                    directory.rename(staged, member.name)
                }
                val committed = publishing.copy(phase = Phase.COMMITTED)
                store(journal, committed)
                val updated = finish(folder, directory, committed.members, verify = false)
                journal.delete()
                destinationFileChanges.update { it + 1 }
                item.copy(
                    primary = updated[1].copy(galleryFolder = raf.galleryFolder),
                    rawAlternative = updated[0].copy(galleryFolder = raf.galleryFolder)
                )
            }
        } catch (error: Exception) {
            try {
                recover(folder)
            } catch (recoveryError: Exception) {
                error.addSuppressed(recoveryError)
            }
            if (error is SQLiteException) throw IOException("Could not update the gallery records", error)
            throw error
        } finally {
            localRaf.delete()
        }
    }

    private suspend fun rollback(folder: Uri, directory: Directory, members: List<Member>) {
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

        suspend fun stage(member: Member, write: suspend (OutputStream) -> Unit): Member {
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(folder, parent)
            val uri = DocumentsContract.createDocument(resolver, parentUri, "application/octet-stream", member.stage)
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
        if (!file.readFully().contentEquals(bytes)) throw IOException("Could not record the RAW save")
    }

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
        val pairPublication = Mutex()
    }
}
