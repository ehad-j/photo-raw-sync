package com.eddboy.photorawsync

import android.content.ContentResolver
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

internal suspend fun fingerprintMedia(
    resolver: ContentResolver,
    file: MediaDocument,
    output: OutputStream? = null,
    onBytesProcessed: ((Long) -> Unit)? = null
): String {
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
            onBytesProcessed?.invoke(size)
        }
    }
    if (file.size != null && size != file.size) throw IOException("Could not read the entire source file")
    return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}
