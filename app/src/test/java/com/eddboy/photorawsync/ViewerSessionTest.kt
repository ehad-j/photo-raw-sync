package com.eddboy.photorawsync

import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
