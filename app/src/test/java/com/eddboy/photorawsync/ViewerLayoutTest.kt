package com.eddboy.photorawsync

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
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

        val metrics = viewer.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        viewer.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        viewer.layout(0, 0, width, height)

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

    private fun assertCompactViewer() {
        val viewer = inflateViewer()
        assertNull(viewer.findViewById<View>(R.id.viewer_filmstrip))
        assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_filmstrip_toggle).visibility)
        assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_file_identity).visibility)
        assertEquals(View.GONE, viewer.requireViewById<View>(R.id.viewer_info).visibility)
        assertNotNull(viewer.findViewById<View>(R.id.viewer_stars))
        assertNotNull(viewer.findViewById<View>(R.id.viewer_reject))
        assertNotNull(viewer.findViewById<View>(R.id.viewer_select))
    }

    private fun inflateViewer(): View {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_PhotoRawSync_Viewer)
        return LayoutInflater.from(context).inflate(R.layout.activity_image_viewer, FrameLayout(context), false)
    }
}
