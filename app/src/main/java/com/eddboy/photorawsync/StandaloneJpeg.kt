package com.eddboy.photorawsync

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.util.UUID

// Callers hold destinationOperations from name allocation through publication.
internal suspend fun publishStandaloneJpeg(
    resolver: ContentResolver,
    folder: Uri,
    parentId: String,
    name: String,
    jpeg: File
): String {
    val parent = DocumentsContract.buildDocumentUriUsingTree(folder, parentId)
    val stage = DocumentsContract.createDocument(
        resolver, parent, "image/jpeg", "$IMPORT_STAGING_PREFIX${UUID.randomUUID()}.part"
    ) ?: throw IOException("Could not stage the JPEG in the phone folder")
    var published = false
    try {
        val expectedSize = jpeg.length()
        val expected = resolver.openOutputStream(stage, "wt")?.use { output ->
            jpeg.inputStream().use { input -> fingerprintStream(input, expectedSize, output) }
        } ?: throw IOException("Could not write the JPEG")
        val actual = resolver.openInputStream(stage)?.use { fingerprintStream(it, expectedSize) }
        if (actual != expected) throw IOException("Could not verify the staged JPEG")

        currentCoroutineContext().ensureActive()
        val result = DocumentsContract.renameDocument(resolver, stage, name)
            ?: throw IOException("Could not publish the JPEG in the phone folder")
        published = true
        destinationFileChanges.update { it + 1 }
        return runCatching { FolderDocuments(resolver).document(folder, result).name }.getOrDefault(name)
    } finally {
        if (!published) runCatching { DocumentsContract.deleteDocument(resolver, stage) }
    }
}
