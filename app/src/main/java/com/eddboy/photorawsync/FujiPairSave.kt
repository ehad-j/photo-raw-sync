package com.eddboy.photorawsync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

internal class FujiPairSave(private val context: Context) {
    private val resolver = context.contentResolver
    private val documents = FolderDocuments(resolver)
    private val replacement = GalleryFileReplacement(context)

    suspend fun save(folder: Uri, item: GalleryItem, raf: MediaDocument, jpeg: InputStream, edit: FujiSavedEdit): GalleryItem =
        withContext(Dispatchers.IO) {
            destinationOperations.withLock { saveLocked(folder, item, raf, jpeg, edit) }
        }

    private suspend fun saveLocked(
        folder: Uri,
        item: GalleryItem,
        raf: MediaDocument,
        jpeg: InputStream,
        edit: FujiSavedEdit
    ): GalleryItem {
        replacement.recoverLocked(folder)
        val rootId = DocumentsContract.getTreeDocumentId(folder)
        val parent = if (raf.galleryFolder != GalleryFolder.ACTIVE) {
            val archive = documents.children(folder, rootId).cullingDirectory(raf.galleryFolder)
                ?: throw IOException("Could not find the photo’s folder")
            DocumentsContract.getDocumentId(archive.uri)
        } else rootId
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
        try {
            val rafDigest = localRaf.outputStream().buffered().use { fingerprintMedia(resolver, originalRaf, it) }
            val jpegDigest = originalJpeg?.let { fingerprintMedia(resolver, it) }
            val updated = replacement.replaceLocked(folder, parent, listOf(
                GalleryFileReplacement.Replacement("raw", originalRaf.name, originalRaf, rafDigest) { output ->
                    RandomAccessFile(localRaf, "r").use { FujiRafEdits.write(it, output, edit) }
                },
                GalleryFileReplacement.Replacement("jpeg", jpegName, originalJpeg, jpegDigest) { output ->
                    jpeg.copyTo(output)
                }
            ))
            return item.copy(
                primary = updated[1].copy(galleryFolder = raf.galleryFolder),
                rawAlternative = updated[0].copy(galleryFolder = raf.galleryFolder)
            )
        } finally {
            localRaf.delete()
        }
    }
}
