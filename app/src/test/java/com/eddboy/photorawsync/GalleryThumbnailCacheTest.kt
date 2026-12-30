package com.eddboy.photorawsync

import android.graphics.Bitmap
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GalleryThumbnailCacheTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    @Config(qualifiers = "w390dp")
    fun coverGridUsesCompactThumbnails() {
        val resources = RuntimeEnvironment.getApplication().resources
        assertEquals(GalleryThumbnailSize.COMPACT, GalleryThumbnailSize.forGrid(resources))
    }

    @Test
    @Config(qualifiers = "w600dp")
    fun unfoldedGridUsesWideThumbnails() {
        val resources = RuntimeEnvironment.getApplication().resources
        assertEquals(GalleryThumbnailSize.WIDE, GalleryThumbnailSize.forGrid(resources))
    }

    @Test
    fun cacheEvictsTheLeastRecentlyUsedFileAfterReopening() {
        val directory = files.newFolder()
        val disk = ThumbnailDiskCache(directory, maximumBytes = 8)
        for (name in listOf("first.thumb", "second.thumb")) {
            disk.write(name) { output ->
                output.write(ByteArray(4))
                true
            }
        }
        assertTrue(directory.resolve("first.thumb").setLastModified(1_000L))
        assertTrue(directory.resolve("second.thumb").setLastModified(2_000L))
        assertNotNull(disk.file("first.thumb"))

        val reopened = ThumbnailDiskCache(directory, maximumBytes = 8)
        reopened.write("new.thumb") { output ->
            output.write(ByteArray(4))
            true
        }

        assertEquals(setOf("first.thumb", "new.thumb"), directory.list()!!.toSet())
        assertEquals(8L, directory.listFiles()!!.sumOf { it.length() })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bothDiskSizesSurviveReopeningAndAreInvalidatedTogether() {
        val directory = files.newFolder()
        val uri = Uri.parse("content://photos/shot.jpg")
        val document = MediaDocument(uri, "shot.jpg", "image/jpeg", size = 4096, modified = 1_000)
        val compact = GalleryThumbnailKey(document, GalleryThumbnailSize.COMPACT)
        val wide = GalleryThumbnailKey(document, GalleryThumbnailSize.WIDE)
        val cache = GalleryThumbnailCache(directory)
        for (key in listOf(compact, wide)) {
            val edge = key.variant.edge
            val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
            assertTrue(cache.put(key, bitmap, cache.revision()))
        }

        val reopened = GalleryThumbnailCache(directory)
        assertEquals(256, reopened.get(compact)?.width)
        assertEquals(384, reopened.get(wide)?.width)
        assertNull(reopened.get(wide.copy(modified = 2_000)))
        assertNull(reopened.get(wide.copy(fileSize = null)))

        val previousRevision = reopened.revision()
        val oldBitmap = requireNotNull(reopened.get(wide))
        reopened.invalidate(setOf(uri))
        assertFalse(reopened.put(wide, oldBitmap, previousRevision))
        assertNull(reopened.get(wide))
        assertNull(reopened.get(compact))
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
