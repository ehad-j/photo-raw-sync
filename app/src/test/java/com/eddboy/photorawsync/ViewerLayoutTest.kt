package com.eddboy.photorawsync

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ViewerLayoutTest {
    @Test
    @Config(qualifiers = "sw825dp-w825dp-h900dp")
    fun unfoldedViewerShowsFilmstripAndFitsReviewControlsOnOneRow() {
        val viewer = inflateViewer()
        val filmstrip = viewer.requireViewById<RecyclerView>(R.id.viewer_filmstrip)
        val stripNavigation = viewer.requireViewById<View>(R.id.viewer_filmstrip_navigation)
        val previous = viewer.requireViewById<View>(R.id.viewer_rating_previous)
        val next = viewer.requireViewById<View>(R.id.viewer_rating_next)
        val stars = viewer.requireViewById<LinearLayout>(R.id.viewer_stars)
        val actions = viewer.requireViewById<View>(R.id.viewer_culling_actions)
        viewer.requireViewById<View>(R.id.viewer_rating_editor).visibility = View.VISIBLE
        stripNavigation.visibility = View.VISIBLE
        repeat(5) { LayoutInflater.from(stars.context).inflate(R.layout.item_rating_star, stars, true) }
        filmstrip.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = 24

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_viewer_thumbnail, parent, false)
                return object : RecyclerView.ViewHolder(view) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        }

        layoutViewer(viewer)

        assertTrue(filmstrip.width > 0 && filmstrip.canScrollHorizontally(1))
        assertTrue(previous.width > 0 && next.width > 0)
        assertTrue(previous.right <= filmstrip.left && filmstrip.right <= next.left)
        assertTrue(next.right <= stripNavigation.width)
        assertTrue(stars.width > 0 && actions.width > 0)
        assertTrue(stars.right < actions.left)
    }

    @Test
    @Config(qualifiers = "sw400dp-w400dp-h900dp")
    fun coverScreenUsesCompactReviewControls() = assertCompactViewer()

    @Test
    @Config(qualifiers = "sw400dp-w900dp-h400dp-land")
    fun standardPhoneInLandscapeUsesCompactReviewControls() = assertCompactViewer()

    @Test
    @Config(qualifiers = "sw825dp-w520dp-h900dp")
    fun narrowTabletWindowUsesCompactReviewControls() = assertCompactViewer()

    @Test
    @Config(qualifiers = "sw320dp-w320dp-h700dp")
    fun narrowCompactViewerKeepsThePairedControlsOnOneRow() {
        val controller = Robolectric.buildActivity(ImageViewerActivity::class.java).create()
        try {
            val viewer = controller.get().requireViewById<View>(R.id.viewer_root)
            val toolbar = viewer.requireViewById<LinearLayout>(R.id.viewer_controls)
            val format = viewer.requireViewById<View>(R.id.viewer_format)
            val back = viewer.requireViewById<View>(R.id.viewer_back)
            val hq = viewer.requireViewById<View>(R.id.viewer_hq)
            val info = viewer.requireViewById<View>(R.id.viewer_info)
            val more = viewer.requireViewById<View>(R.id.viewer_more)
            val edit = viewer.requireViewById<View>(R.id.viewer_edit_overlay)
            val navigation = viewer.requireViewById<View>(R.id.viewer_rating_navigation)
            val previous = viewer.requireViewById<View>(R.id.viewer_rating_previous)
            val next = viewer.requireViewById<View>(R.id.viewer_rating_next)
            val stars = viewer.requireViewById<LinearLayout>(R.id.viewer_stars)
            assertSame(toolbar, format.parent)
            assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_file_identity).visibility)

            info.visibility = View.VISIBLE
            edit.visibility = View.VISIBLE
            format.visibility = View.VISIBLE
            viewer.requireViewById<View>(R.id.viewer_rating_editor).visibility = View.VISIBLE
            repeat(5) { LayoutInflater.from(stars.context).inflate(R.layout.item_rating_star, stars, true) }
            layoutViewer(viewer)

            assertTrue(format.width > 0 && info.width > 0)
            assertTrue(back.right <= format.left && format.right <= hq.left)
            assertTrue(hq.right <= info.left && info.right <= more.left && more.right <= toolbar.width)
            val media = viewer.requireViewById<FrameLayout>(R.id.viewer_media)
            assertTrue(media.top >= toolbar.bottom)
            assertSame(media, edit.parent)
            assertTrue(edit.width == back.width && edit.height == back.height)
            assertTrue(edit.left >= 0 && edit.right <= media.width)
            assertTrue(stars.childCount == 5 && stars.width > 0)
            assertTrue(previous.left >= 0 && next.right <= navigation.width)
            assertTrue(previous.right <= stars.left && stars.right <= next.left)
            assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_filmstrip_toggle).visibility)
        } finally {
            controller.destroy()
        }
    }

    private fun assertCompactViewer() {
        val viewer = inflateViewer()
        assertNull(viewer.findViewById<View>(R.id.viewer_filmstrip))
        assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_filmstrip_toggle).visibility)
        assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_file_identity).visibility)
        assertNotNull(viewer.findViewById<View>(R.id.viewer_info))
        assertNotNull(viewer.findViewById<View>(R.id.viewer_stars))
        assertNotNull(viewer.requireViewById<MaterialButton>(R.id.viewer_reject).icon)
        assertNotNull(viewer.requireViewById<MaterialButton>(R.id.viewer_select).icon)
    }

    private fun layoutViewer(viewer: View) {
        val metrics = viewer.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        viewer.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        viewer.layout(0, 0, width, height)
    }

    private fun inflateViewer(): View {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_PhotoRawSync_Viewer)
        return LayoutInflater.from(context).inflate(R.layout.activity_image_viewer, FrameLayout(context), false)
    }
}
