package com.eddboy.photorawsync

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

internal enum class GalleryThumbnailSize(val edge: Int) {
    COMPACT(256), WIDE(384);

    companion object {
        fun forGrid(resources: Resources): GalleryThumbnailSize =
            if (resources.getBoolean(R.bool.gallery_wide_thumbnails)) WIDE else COMPACT
    }
}

internal data class GalleryThumbnailKey(
    val uri: Uri,
    val fileSize: Long?,
    val modified: Long,
    val variant: GalleryThumbnailSize
) {
    constructor(file: MediaDocument, variant: GalleryThumbnailSize) :
        this(file.uri, file.size, file.modified, variant)

    fun diskName(): String? =
        if (fileSize == null || modified <= 0) null
        else "${uriPrefix(uri)}$modified-$fileSize-${variant.edge}.thumb"

    companion object {
        fun uriPrefix(uri: Uri): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray())
            return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) + "-"
        }
    }
}

/** Shared by the visible Gallery and the Sync warmup. Cache operations run off the main thread. */
internal class GalleryThumbnailCache(directory: File) {
    private val disk = ThumbnailDiskCache(directory, 64 * 1024 * 1024)
    private val memory = object : LruCache<GalleryThumbnailKey, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: GalleryThumbnailKey, value: Bitmap): Int = value.allocationByteCount
    }
    private var revision = 0L

    @Synchronized
    fun revision(): Long = revision

    @Synchronized
    fun get(key: GalleryThumbnailKey): Bitmap? {
        memory.get(key)?.let { return it }
        val name = key.diskName() ?: return null
        val file = disk.file(name) ?: return null
        val bitmap = BitmapFactory.decodeFile(file.path)
        if (bitmap == null) disk.remove(name) else memory.put(key, bitmap)
        return bitmap
    }

    @Synchronized
    fun hasStored(key: GalleryThumbnailKey): Boolean = key.diskName()?.let { disk.file(it) != null } ?: false

    @Synchronized
    fun put(key: GalleryThumbnailKey, bitmap: Bitmap, expectedRevision: Long): Boolean {
        if (revision != expectedRevision) return false
        val name = key.diskName() ?: return true
        memory.put(key, bitmap)
        disk.write(name) { output ->
            val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            bitmap.compress(format, 86, output)
        }
        return true
    }

    @Synchronized
    fun invalidate(uris: Set<Uri>) {
        revision++
        memory.snapshot().keys.filter { it.uri in uris }.forEach(memory::remove)
        disk.removePrefixes(uris.map(GalleryThumbnailKey::uriPrefix))
    }

    companion object {
        @Volatile private var instance: GalleryThumbnailCache? = null

        fun get(context: Context): GalleryThumbnailCache = instance ?: synchronized(this) {
            instance ?: GalleryThumbnailCache(File(context.applicationContext.cacheDir, "gallery-thumbnails-v1"))
                .also { instance = it }
        }
    }
}

/** The caller serializes reads and writes. The on-disk timestamp maintains LRU order across restarts. */
internal class ThumbnailDiskCache(private val directory: File, private val maximumBytes: Int) {
    private data class Entry(val file: File, val bytes: Int)

    private val entries by lazy {
        object : LruCache<String, Entry>(maximumBytes) {
            override fun sizeOf(key: String, value: Entry): Int = value.bytes

            override fun entryRemoved(evicted: Boolean, key: String, oldValue: Entry, newValue: Entry?) {
                if (oldValue.file != newValue?.file) oldValue.file.delete()
            }
        }.apply {
            for (file in directory.listFiles().orEmpty().sortedBy(File::lastModified)) {
                val bytes = file.length()
                when {
                    file.isFile && file.name.endsWith(".thumb") && bytes in 1L..maximumBytes.toLong() ->
                        put(file.name, Entry(file, bytes.toInt()))
                    file.isFile -> file.delete()
                }
            }
        }
    }

    fun file(name: String): File? {
        val entry = entries.get(name) ?: return null
        if (!entry.file.isFile) {
            entries.remove(name)
            return null
        }
        entry.file.setLastModified(System.currentTimeMillis())
        return entry.file
    }

    fun write(name: String, encode: (OutputStream) -> Boolean) {
        val index = entries
        if (!directory.isDirectory && !directory.mkdirs()) return
        try {
            val temp = File.createTempFile("thumbnail-", ".tmp", directory)
            try {
                val encoded = temp.outputStream().buffered().use(encode)
                val bytes = temp.length()
                val published = File(directory, name)
                if (encoded && bytes in 1L..maximumBytes.toLong() && temp.renameTo(published)) {
                    index.put(name, Entry(published, bytes.toInt()))
                }
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            // A cache write failure leaves the already-decoded thumbnail usable in memory.
        }
    }

    fun remove(name: String) {
        entries.remove(name)
    }

    fun removePrefixes(prefixes: List<String>) {
        entries.snapshot().keys.filter { name -> prefixes.any(name::startsWith) }.forEach(entries::remove)
    }
}
