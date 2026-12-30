package com.eddboy.photorawsync

import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ViewerSessionTest {
    @Test
    fun acceptedCullingMoveFinishesAfterTheViewerCloses() {
        val store = ViewModelStore()
        val viewer = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[ViewerSession::class.java]
        val file = MediaDocument(Uri.parse("content://photos/shot.raf"), "shot.raf", "image/x-fuji-raf", 10)
        val item = GalleryItem(file)
        val moved = item.copy(primary = file.copy(galleryFolder = GalleryFolder.SELECTED), selected = true)
        viewer.items = mutableListOf(item)
        val releaseMove = CompletableDeferred<Unit>()

        val move = requireNotNull(viewer.change(item, GalleryFolder.SELECTED) {
            releaseMove.await()
            moved
        })
        assertFalse(move.isCompleted)

        store.clear()
        releaseMove.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(move.isCancelled)
        assertEquals(listOf(moved), viewer.items)
    }

    @Test
    fun reviewSkipsRestoredPhotosAndRestoresStillInProgress() {
        for (folder in listOf(GalleryFolder.SELECTED, GalleryFolder.REJECTED)) {
            val viewer = ViewerSession()
            val current = photo("current", folder)
            val restored = photo("restored", GalleryFolder.ACTIVE)
            val pending = photo("pending", folder)
            val next = photo("next", folder)
            viewer.items = mutableListOf(current, restored, pending, next)
            val releaseRestore = CompletableDeferred<Unit>()
            val restore = requireNotNull(viewer.change(pending, GalleryFolder.ACTIVE) {
                releaseRestore.await()
                photo("pending", GalleryFolder.ACTIVE)
            })

            assertFalse(restore.isCompleted)
            assertEquals(3, viewer.nextReviewPosition(0, folder, GalleryItem::cullingFolder))

            releaseRestore.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(3, viewer.nextReviewPosition(0, folder, GalleryItem::cullingFolder))
        }
    }

    @Test
    fun reviewFindsAnEarlierFiledPhotoOrStopsWhenNoneRemain() {
        val viewer = ViewerSession()
        val folder = GalleryFolder.REJECTED
        val earlier = photo("earlier", folder)
        val restored = photo("restored", GalleryFolder.ACTIVE)
        val current = photo("current", folder)
        viewer.items = mutableListOf(earlier, restored, current)
        assertEquals(0, viewer.nextReviewPosition(2, folder, GalleryItem::cullingFolder))

        viewer.items = mutableListOf(photo("earlier", GalleryFolder.ACTIVE), restored, current)
        assertNull(viewer.nextReviewPosition(2, folder, GalleryItem::cullingFolder))
        assertNull(viewer.nextReviewPosition(1, GalleryFolder.ACTIVE, GalleryItem::cullingFolder))
    }

    private fun photo(name: String, folder: GalleryFolder): GalleryItem {
        val file = MediaDocument(
            Uri.parse("content://photos/$name.jpg"), "$name.jpg", "image/jpeg", 10, galleryFolder = folder
        )
        return GalleryItem(file).withCulling(CullingState().inFolder(folder))
    }
}
