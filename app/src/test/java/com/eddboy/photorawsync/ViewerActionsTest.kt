package com.eddboy.photorawsync

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ViewerActionsTest {
    private val photo = MediaDocument(
        "content://phone/1/DSCF0001.JPG".toUri(), "DSCF0001.JPG", "image/jpeg", 4096L
    )
    private val video = MediaDocument(
        "content://phone/2/DSCF0002.MP4".toUri(), "DSCF0002.MP4", "video/mp4", 8192L
    )

    @Test
    fun theMenuOffersTheSameOptionsForPhotosAndVideos() {
        assertEquals(
            listOf(ViewerAction.SHARE, ViewerAction.OPEN_WITH),
            ViewerAction.enabledFor(photo)
        )
        assertEquals(
            listOf(ViewerAction.SHARE, ViewerAction.OPEN_WITH),
            ViewerAction.enabledFor(video)
        )
    }

    @Test
    fun everyOptionHasItsOwnLabelIconAndFailureMessage() {
        for (action in ViewerAction.entries) {
            assertNotEquals(0, action.label)
            assertNotEquals(0, action.icon)
            assertNotEquals(0, action.unavailable)
        }
    }

    @Test
    fun sharingOpensTheSharesheetWithReadAccessToTheSelectedFile() {
        val raw = MediaDocument(
            "content://phone/3/DSCF0001.RAF".toUri(), "DSCF0001.RAF", "image/x-fuji-raf", 8192L
        )
        for (media in listOf(photo, raw, video)) {
            val chooser = ViewerAction.SHARE.intent(media)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(media.uri, chooser.clipData?.getItemAt(0)?.uri)

            val target = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, target.action)
            assertEquals(media.mime, target.type)
            assertTrue(target.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(media.uri, IntentCompat.getParcelableExtra(target, Intent.EXTRA_STREAM, Uri::class.java))
        }
    }

    @Test
    fun openingWithShowsOneGenericActionAndLetsAndroidChooseTheApp() {
        val context = RuntimeEnvironment.getApplication()
        val raw = MediaDocument(
            "content://phone/3/DSCF0001.RAF".toUri(), "DSCF0001.RAF", "image/x-fuji-raf", 8192L
        )
        assertEquals("Open with", context.getString(ViewerAction.OPEN_WITH.label))

        for (media in listOf(photo, raw, video)) {
            val chooser = ViewerAction.OPEN_WITH.intent(media)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertTrue(!chooser.getBooleanExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, true))
            assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(media.uri, chooser.clipData?.getItemAt(0)?.uri)

            val target = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_VIEW, target.action)
            assertEquals(media.uri, target.data)
            assertEquals(media.mime, target.type)
            assertNull(target.getPackage())
            assertNull(target.component)
            assertTrue(target.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        }
    }

    @Test
    fun filesWithoutAMimeStillTravelAsOctetStream() {
        val chooser = ViewerAction.SHARE.intent(photo.copy(mime = ""))
        val target = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)

        assertEquals("application/octet-stream", target?.type)
    }
}
