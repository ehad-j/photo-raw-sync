package com.eddboy.photorawsync

import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.exifinterface.media.ExifInterface
import androidx.fragment.app.FragmentActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.slider.Slider
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class MediaImporterTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun progressIsWeightedBySizeAndReaches100AfterPublishing() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        card.resolve("photo.JPG").writeBytes(ByteArray(1024 * 1024))
        card.resolve("clip.MP4").writeBytes(ByteArray(3 * 1024 * 1024))
        val sourceReads = mutableListOf<String>()
        registerTestDocuments(context, onRead = { if (it.startsWith("card/")) sourceReads.add(it) })
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val importer = MediaImporter(context)
        val updates = mutableListOf<ImportProgress>()

        val result = importer.sync(source, destination) { updates.add(it) }

        assertEquals(0, updates.first().percent)
        assertTrue(updates.zipWithNext().all { (previous, next) -> next.percent >= previous.percent })
        assertTrue(updates.all { it.percent < 100 })
        val videoProgress = updates.filter { it.copying && it.currentFile == "clip.MP4" }
        assertTrue(videoProgress.size > 2)
        // The video is three quarters of the bytes, with the last percent reserved for publication.
        assertTrue(videoProgress.last().percent - videoProgress.first().percent in 74..75)
        assertEquals(3L * 1024 * 1024, phone.resolve("clip.MP4").length())
        assertEquals(2, result.copied)
        assertEquals(listOf("card/clip.MP4", "card/photo.JPG"), sourceReads.sorted())
        assertEquals(100, result.percent)
        assertFalse(result.copying)

        updates.clear()
        val repeat = importer.sync(source, destination) { updates.add(it) }
        assertFalse(updates.any { it.copying })
        assertEquals(2, repeat.skipped)
        assertEquals(100, repeat.percent)
    }

    @Test
    fun copyProgressAdvancesWhenTheProviderOmitsFileSizes() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        files.newFolder("card").resolve("clip.MP4").writeBytes(ByteArray(768 * 1024))
        val phone = files.newFolder("phone")
        registerTestDocuments(context, omitSizes = true)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val updates = mutableListOf<ImportProgress>()

        val result = MediaImporter(context).sync(source, destination) { updates.add(it) }

        assertTrue(updates.any { it.copying && it.percent in 1..98 })
        assertEquals(768L * 1024, phone.resolve("clip.MP4").length())
        assertEquals(100, result.percent)
    }

    @Test
    fun deletedImportStaysDeletedWhenNewFilesAreSynced() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        val cameraFolder = card.resolve("DCIM/100_FUJI").apply { mkdirs() }
        cameraFolder.resolve("DSCF0001.RAF").writeText("raw bytes")
        cameraFolder.resolve("DSCF0001.JPG").writeText("jpeg bytes")
        cameraFolder.resolve("camera-note.txt").writeText("ignore")

        val sourceReads = mutableListOf<String>()
        registerTestDocuments(context, onRead = { if (it.startsWith("card/")) sourceReads.add(it) })

        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card/DCIM")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val initial = MediaImporter(context).sync(source, destination) {}
        assertEquals(2, initial.copied)
        assertEquals("raw bytes", phone.resolve("DSCF0001.RAF").readText())
        assertEquals("jpeg bytes", phone.resolve("DSCF0001.JPG").readText())

        assertTrue(phone.resolve("DSCF0001.RAF").delete())
        cameraFolder.resolve("DSCF0002.MOV").writeText("new video")
        sourceReads.clear()
        val next = MediaImporter(context).sync(source, destination) {}

        assertEquals(setOf("card/DCIM/100_FUJI/DSCF0002.MOV"), sourceReads.toSet())
        assertEquals(1, next.copied)
        assertEquals(2, next.skipped)
        assertFalse(phone.resolve("DSCF0001.RAF").exists())
        assertEquals(setOf("DSCF0001.JPG", "DSCF0002.MOV"), phone.list()!!.toSet())
        assertEquals("new video", phone.resolve("DSCF0002.MOV").readText())
        assertTrue(cameraFolder.resolve("DSCF0001.RAF").isFile)

        // A replacement at the same path can have the same byte count.
        val reusedJpeg = cameraFolder.resolve("DSCF0001.JPG")
        val previousModified = reusedJpeg.lastModified()
        reusedJpeg.writeText("new pixels")
        assertTrue(reusedJpeg.setLastModified(previousModified + 10_000))
        val reusedName = MediaImporter(context).sync(source, destination) {}
        assertEquals(1, reusedName.copied)
        assertEquals("jpeg bytes", phone.resolve("DSCF0001.JPG").readText())
        assertEquals("new pixels", phone.resolve("DSCF0001 (2).JPG").readText())

        val settings = SyncViewModel(context)
        assertTrue(settings.skipDeletedFiles)
        settings.skipDeletedFiles = false
        val savedSettings = SyncViewModel(context)
        assertFalse(savedSettings.skipDeletedFiles)

        // A trashed copy may still be listed by the folder provider.
        val trashedName = ".trashed-1900000000-DSCF0001.RAF"
        cameraFolder.resolve("DSCF0001.RAF").copyTo(phone.resolve(trashedName))

        // Existing copies still count when the user renames them in Files.
        assertTrue(phone.resolve("DSCF0001 (2).JPG").renameTo(phone.resolve("favorite.JPG")))
        val restored = MediaImporter(context).sync(source, destination, savedSettings.skipDeletedFiles) {}
        assertEquals(1, restored.copied)
        assertEquals(2, restored.skipped)
        assertEquals("raw bytes", phone.resolve("DSCF0001.RAF").readText())
        assertEquals(
            setOf("DSCF0001.RAF", "DSCF0001.JPG", "favorite.JPG", "DSCF0002.MOV", trashedName),
            phone.list()!!.toSet()
        )

        val repeat = MediaImporter(context).sync(source, destination, savedSettings.skipDeletedFiles) {}
        assertEquals(0, repeat.copied)
        assertEquals(3, repeat.skipped)

        settings.skipDeletedFiles = true
        assertTrue(phone.resolve("DSCF0001.RAF").delete())
        val protectedSync = MediaImporter(context).sync(source, destination, savedSettings.skipDeletedFiles) {}
        assertEquals(0, protectedSync.copied)
        assertFalse(phone.resolve("DSCF0001.RAF").exists())
    }

    @Test
    fun syncCachesExistingPhoneCopiesAndKeepsDifferentFilesWithMatchingSizes() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        card.resolve("photo.JPG").writeText("same photo")
        val existingPhoto = phone.resolve("renamed.JPG").apply { writeText("same photo") }
        card.resolve("clip.MP4").writeText("new video")
        phone.resolve("clip.MP4").writeText("old video")
        val reads = mutableListOf<String>()
        val stages = mutableListOf<String>()
        registerTestDocuments(context, onRead = { reads.add(it) }, onCreate = { stages.add(it) })
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")

        val first = MediaImporter(context).sync(source, destination) {}
        assertEquals(1, first.copied)
        assertEquals(1, first.skipped)
        assertEquals(1, stages.size)
        assertTrue("phone/renamed.JPG" in reads)
        assertFalse(phone.resolve("photo.JPG").exists())
        assertEquals("old video", phone.resolve("clip.MP4").readText())
        assertEquals("new video", phone.resolve("clip (2).MP4").readText())

        reads.clear()
        stages.clear()
        val repeat = MediaImporter(context).sync(source, destination, skipDeletedFiles = false) {}
        assertEquals(0, repeat.copied)
        assertEquals(2, repeat.skipped)
        assertTrue(reads.isEmpty())
        assertTrue(stages.isEmpty())

        val previousModified = existingPhoto.lastModified()
        existingPhoto.writeText("new pixels")
        assertTrue(existingPhoto.setLastModified(previousModified + 10_000))
        val afterEdit = MediaImporter(context).sync(source, destination, skipDeletedFiles = false) {}
        assertEquals(1, afterEdit.copied)
        assertEquals(1, afterEdit.skipped)
        assertEquals("same photo", phone.resolve("photo.JPG").readText())
        assertEquals("new pixels", existingPhoto.readText())
        assertTrue("phone/renamed.JPG" in reads)
    }

    @Test
    fun syncDiscardsAStagedDuplicateFoundDuringTheSameSync() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        card.resolve("photo.JPG").writeText("same photo")
        card.resolve("renamed.JPG").writeText("same photo")
        val sourceReads = mutableListOf<String>()
        registerTestDocuments(context, onRead = { if (it.startsWith("card/")) sourceReads.add(it) })
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")

        val result = MediaImporter(context).sync(source, destination) {}
        assertEquals(1, result.copied)
        assertEquals(1, result.skipped)
        assertEquals(listOf("card/photo.JPG", "card/renamed.JPG"), sourceReads.sorted())
        assertEquals("same photo", phone.listFiles()!!.single().readText())
        ImportHistory(context).use { assertTrue(it.unverifiedStages(destination.toString()).isEmpty()) }
    }

    @Test
    fun syncDiscardsIncompleteStagesAndRecoversVerifiedCopies() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        card.resolve("clip.MP4").writeText("new video")
        val abandoned = phone.resolve(".photorawsync-interrupted.part").apply { writeText("partial") }
        val sourceReads = mutableListOf<String>()
        var blockPublish = true
        registerTestDocuments(
            context,
            onRead = { if (it.startsWith("card/")) sourceReads.add(it) },
            rejectRename = { file, _ -> blockPublish && file.name.endsWith(".part") }
        )
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        ImportHistory(context).use { it.recordUnverifiedStage(destination.toString(), abandoned.name) }

        val failed = runCatching { MediaImporter(context).sync(source, destination) {} }
        assertTrue(failed.exceptionOrNull() is SyncException)
        assertFalse(abandoned.exists())
        assertEquals(listOf("card/clip.MP4"), sourceReads)
        ImportHistory(context).use {
            assertTrue(it.unverifiedStages(destination.toString()).isEmpty())
            assertTrue(it.pending(destination.toString()).single().ready)
        }

        blockPublish = false
        sourceReads.clear()
        val retry = MediaImporter(context).sync(source, destination) {}
        assertEquals(1, retry.copied)
        assertEquals(0, retry.skipped)
        assertTrue(sourceReads.isEmpty())
        assertEquals(listOf("clip.MP4"), phone.list()!!.toList())
        assertEquals("new video", phone.resolve("clip.MP4").readText())
    }

    @Test
    fun clearingDeletedHistoryRestoresMissingFilesWithoutDuplicatingKeepers() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        card.resolve("DSCF0001.RAF").writeText("raw bytes")
        card.resolve("DSCF0002.JPG").writeText("jpeg bytes")
        registerTestDocuments(context)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val importer = MediaImporter(context)

        assertEquals(2, importer.sync(source, destination) {}.copied)
        assertTrue(phone.resolve("DSCF0001.RAF").delete())
        assertTrue(phone.resolve("DSCF0002.JPG").renameTo(phone.resolve("favorite.JPG")))
        assertEquals(0, importer.sync(source, destination) {}.copied)

        importer.clearDeletedHistory()
        val restored = MediaImporter(context).sync(source, destination) {}
        assertEquals(1, restored.copied)
        assertEquals(1, restored.skipped)
        assertEquals("raw bytes", phone.resolve("DSCF0001.RAF").readText())
        assertEquals(setOf("DSCF0001.RAF", "favorite.JPG"), phone.list()!!.toSet())

        assertTrue(phone.resolve("favorite.JPG").delete())
        assertTrue(phone.resolve("DSCF0001.RAF").delete())
        val culledAgain = importer.sync(source, destination) {}
        assertEquals(0, culledAgain.copied)
        assertEquals(2, culledAgain.skipped)
        assertEquals(emptySet<String>(), phone.list()!!.toSet())
    }

    @Test
    fun galleryListsOnlyLiveMediaInTheSelectedPhoneFolder() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("phone")
        val older = phone.resolve("older.JPG").apply { writeText("jpeg bytes") }
        val newer = phone.resolve("newer.RAF").apply { writeText("raw bytes") }
        assertTrue(older.setLastModified(1_700_000_000_000))
        assertTrue(newer.setLastModified(1_700_000_001_000))
        val clip = phone.resolve("clip.MP4").apply { writeText("video bytes") }
        assertTrue(clip.setLastModified(1_700_000_002_000))
        phone.resolve(".pending-1900000000-clip.MOV").writeText("pending video")
        phone.resolve("notes.txt").writeText("other file")
        phone.resolve(".trashed-1900000000-removed.JPG").writeText("trash")
        phone.resolve(".pending-1900000000-pending.JPG").writeText("pending")
        phone.resolve(".photorawsync-test.part").writeText("incomplete")
        phone.resolve("subfolder.JPG").mkdir()
        files.newFolder("other").resolve("other.JPG").writeText("other folder")
        registerTestDocuments(context)

        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val gallery = GalleryImages(context).list(destination)
        assertEquals(listOf("clip.MP4", "newer.RAF", "older.JPG"), gallery.map { it.primary.name })
        assertEquals(gallery, GalleryFilter.ALL.applyTo(gallery))
        assertEquals(listOf("newer.RAF", "older.JPG"), GalleryFilter.PHOTOS.applyTo(gallery).map { it.primary.name })
        assertEquals(listOf("clip.MP4"), GalleryFilter.VIDEOS.applyTo(gallery).map { it.primary.name })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun galleryPrebuildsBothSizesForTheFirstTwelveItems() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("warm-thumbnails")
        val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        for (number in 1..13) {
            val file = phone.resolve("frame-$number.jpg")
            file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            assertTrue(file.setLastModified(1_700_000_000_000L + number * 10_000L))
        }
        phone.resolve("frame-13.raf").writeText("paired RAW")
        val reads = mutableListOf<String>()
        registerTestDocuments(context, onRead = { reads.add(it) })
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)

        images.prebuildFirstRows(folder)

        val cache = GalleryThumbnailCache.get(context)
        val items = images.list(folder)
        assertEquals("frame-13.jpg", items.first().primary.name)
        for (item in items.take(12)) {
            for (size in GalleryThumbnailSize.entries) {
                assertTrue(cache.hasStored(GalleryThumbnailKey(item.primary, size)))
            }
        }
        for (size in GalleryThumbnailSize.entries) {
            assertFalse(cache.hasStored(GalleryThumbnailKey(items.last().primary, size)))
        }
        assertTrue(reads.none { it.endsWith(".raf") })
        assertEquals(12, reads.size)
        for (size in GalleryThumbnailSize.entries) {
            val thumbnail = requireNotNull(images.thumbnail(items.first().primary, size))
            assertEquals(size.edge, thumbnail.width)
            assertEquals(size.edge, thumbnail.height)
        }
        assertEquals(12, reads.size)
    }

    @Test
    fun galleryGroupsMatchingJpegAndRawVersionsWithoutGuessingAtAmbiguousNames() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("phone")
        val pairs = listOf(
            "first.JPG" to "first.RAF",
            "SECOND.jpeg" to "second.dng",
            "third.jpg" to "third.NEF"
        )
        for ((jpeg, raw) in pairs) {
            phone.resolve(jpeg).writeText("jpeg bytes")
            phone.resolve(raw).writeText("raw bytes")
        }
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val images = GalleryImages(context)
        val paired = images.list(destination)

        assertEquals(3, paired.size)
        assertEquals(paired, GalleryFilter.PHOTOS.applyTo(paired))
        assertEquals(pairs.toMap(), paired.associate { it.variant(false).name to it.variant(true).name })
        assertTrue(paired.all { it.contains(it.variant(true).uri) })

        val ambiguous = setOf("conflict.JPG", "conflict.RAF", "conflict.DNG")
        val standalone = setOf("single.RAF", "single (1).JPG")
        for (name in ambiguous + standalone) phone.resolve(name).writeText("other bytes")

        val gallery = images.list(destination)
        assertEquals(8, gallery.size)
        assertEquals(ambiguous + standalone, gallery.filter { it.rawAlternative == null }.map { it.primary.name }.toSet())
    }

    @Test
    @Config(qualifiers = "sw320dp-w320dp-h700dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun jpegEditorRestoresRotationWithoutChangingSource() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-editor")
        val jpeg = phone.resolve("pair.JPG")
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        jpeg.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        val jpegBytes = jpeg.readBytes()
        phone.resolve("pair.RAF").writeText("paired RAW")
        registerTestDocuments(context, changingRenameIds = true)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val item = GalleryImages(context).list(folder).single()
        val intent = ImageViewerActivity.intent(context, folder, item.primary.uri, GallerySelection())
        val controller = Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
        val activity = controller.get()
        activity.setTheme(R.style.Theme_PhotoRawSync_Viewer)
        controller.setup()
        try {
            suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
                while (!condition()) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10.milliseconds)
                }
            }

            val edit = activity.requireViewById<View>(R.id.viewer_edit_overlay)
            await { edit.visibility == View.VISIBLE }
            activity.requireViewById<MaterialButton>(R.id.viewer_raw).performClick()
            assertEquals(View.GONE, edit.visibility)
            activity.requireViewById<MaterialButton>(R.id.viewer_jpeg).performClick()
            assertEquals(View.VISIBLE, edit.visibility)

            val manager = activity.supportFragmentManager
            edit.performClick()
            val editor = manager.findFragmentByTag(JpegEditorDialog.TAG) as JpegEditorDialog
            val rotate = editor.requireView().requireViewById<View>(R.id.jpeg_editor_rotate)
            await { rotate.isEnabled }
            rotate.performClick()
            val preview = editor.requireView().requireViewById<ImageView>(R.id.jpeg_editor_preview)
            assertEquals(32, preview.drawable?.intrinsicWidth)
            assertEquals(64, preview.drawable?.intrinsicHeight)
            assertTrue(editor.requireView().requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)

            val state = manager.saveFragmentInstanceState(editor)
            editor.dismiss()
            manager.executePendingTransactions()
            val restored = JpegEditorDialog.create(folder, item.primary)
            restored.setInitialSavedState(state)
            restored.showNow(manager, JpegEditorDialog.TAG)
            val view = restored.requireView()
            await { view.requireViewById<View>(R.id.jpeg_editor_rotate).isEnabled }
            val restoredPreview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            assertEquals(32, restoredPreview.drawable?.intrinsicWidth)
            assertEquals(64, restoredPreview.drawable?.intrinsicHeight)

            view.requireViewById<View>(R.id.jpeg_editor_cancel).performClick()
            val discard = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(discard.isShowing)
            discard.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { !restored.isAdded }

            edit.performClick()
            val export = manager.findFragmentByTag(JpegEditorDialog.TAG) as JpegEditorDialog
            val exportView = export.requireView()
            val save = exportView.requireViewById<View>(R.id.jpeg_editor_save_copy)
            await { exportView.requireViewById<View>(R.id.jpeg_editor_rotate).isEnabled }
            assertTrue(save.isEnabled)
            exportView.requireViewById<View>(R.id.jpeg_editor_rotate).performClick()
            save.performClick()
            await { !export.isAdded }
            assertTrue(phone.resolve("pair-edited.jpg").isFile)
            assertEquals(View.VISIBLE, edit.visibility)
            assertArrayEquals(jpegBytes, jpeg.readBytes())

            edit.performClick()
            val overwrite = manager.findFragmentByTag(JpegEditorDialog.TAG) as JpegEditorDialog
            val overwriteView = overwrite.requireView()
            val overwriteButton = overwriteView.requireViewById<View>(R.id.jpeg_editor_save)
            val overwriteRotate = overwriteView.requireViewById<View>(R.id.jpeg_editor_rotate)
            await { overwriteRotate.isEnabled }
            assertFalse(overwriteButton.isEnabled)
            overwriteRotate.performClick()
            assertTrue(overwriteButton.isEnabled)
            overwriteButton.performClick()
            await { !overwrite.isAdded }

            val updated = GalleryImages(context).list(folder).single { it.primary.name == jpeg.name }
            assertTrue(item.primary.uri != updated.primary.uri)
            assertEquals("pair.RAF", updated.rawAlternative?.name)
            assertEquals(32, BitmapFactory.decodeFile(jpeg.path).width)
            assertEquals("paired RAW", phone.resolve("pair.RAF").readText())

            // This would fail to load if the viewer kept the invalid pre-rename document ID.
            edit.performClick()
            val reopened = manager.findFragmentByTag(JpegEditorDialog.TAG) as JpegEditorDialog
            val reopenedView = reopened.requireView()
            await { reopenedView.requireViewById<View>(R.id.jpeg_editor_rotate).isEnabled }
            assertFalse(reopenedView.requireViewById<View>(R.id.jpeg_editor_save).isEnabled)
            reopened.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun editedJpegCopiesUseFullResolutionAndPreserveTheArchivedPair() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-exports")
        val selected = phone.resolve("_selected").apply { mkdir() }
        val jpeg = selected.resolve("pair.JPG")
        val raw = selected.resolve("pair.RAF").apply { writeText("original RAW") }
        val bitmap = Bitmap.createBitmap(3000, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        Canvas(bitmap).drawRect(1500f, 0f, 3000f, 64f, Paint().apply { color = Color.BLUE })
        jpeg.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        val originalDate = "2025:12:30 12:34:56"
        ExifInterface(jpeg).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_FLIP_HORIZONTAL.toString())
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, originalDate)
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "-06:00")
            setAttribute(ExifInterface.TAG_MAKE, "FUJIFILM")
            setLatLong(41.5, -87.5)
            saveAttributes()
        }
        val jpegBytes = jpeg.readBytes()
        phone.resolve("PAIR-EDITED.RAF").writeText("unpaired RAW")
        phone.resolve("PAIR-EDITED (1).JPG").writeText("existing JPEG")
        var damageStage = true
        registerTestDocuments(context, onRead = { id ->
            if (damageStage && id.endsWith(".part")) files.root.resolve(id).writeText("interrupted write")
        })
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val pair = images.list(folder).single { it.primary.name == jpeg.name }
        val ratings = GalleryRatings.get(context)
        ratings.toggleRating(folder, pair, 4).await()
        val exporter = JpegEditExport(context)

        val failure = runCatching { exporter.saveCopy(folder, pair.primary.uri, listOf(JpegEditOperation.RotateQuarter)) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(setOf("_selected", "PAIR-EDITED.RAF", "PAIR-EDITED (1).JPG"), phone.list().orEmpty().toSet())
        damageStage = false
        val first = exporter.saveCopy(folder, pair.primary.uri, listOf(JpegEditOperation.RotateQuarter))
        val second = exporter.saveCopy(folder, pair.primary.uri, listOf(JpegEditOperation.RotateQuarter))
        assertEquals("pair-edited (2).jpg", first)
        assertEquals("pair-edited (3).jpg", second)
        assertEquals("original RAW", raw.readText())
        assertArrayEquals(jpegBytes, jpeg.readBytes())

        val output = phone.resolve(first)
        val copyBitmap = requireNotNull(BitmapFactory.decodeFile(output.absolutePath))
        assertEquals(64, copyBitmap.width)
        assertEquals(3000, copyBitmap.height)
        assertTrue(Color.blue(copyBitmap.getPixel(32, 100)) > 220)
        assertTrue(Color.red(copyBitmap.getPixel(32, 2900)) > 220)
        assertTrue(copyBitmap.colorSpace?.isSrgb == true)
        val metadata = ExifInterface(output)
        assertEquals(ExifInterface.ORIENTATION_NORMAL, metadata.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertEquals(64, metadata.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0))
        assertEquals(3000, metadata.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0))
        assertEquals(originalDate, metadata.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals("-06:00", metadata.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
        assertEquals("FUJIFILM", metadata.getAttribute(ExifInterface.TAG_MAKE))
        assertArrayEquals(doubleArrayOf(41.5, -87.5), metadata.latLong, 0.0001)
        assertFalse(metadata.hasThumbnail())

        val gallery = ratings.applyTo(folder, images.list(folder))
        val source = gallery.single { it.primary.name == jpeg.name }
        assertEquals(raw.name, source.rawAlternative?.name)
        assertEquals(4, source.rating)
        assertTrue(source.selected)
        for (name in listOf(first, second)) {
            val copy = gallery.single { it.primary.name == name }
            assertEquals(GalleryFolder.ACTIVE, copy.cullingFolder)
            assertEquals(null, copy.rating)
            assertEquals(null, copy.rawAlternative)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun replacingArchivedJpegPreservesRatingPairAndOriginalImportAcrossRepeatedEdits() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("jpeg-replacement-card")
        val phone = files.newFolder("jpeg-replacement-phone")
        val sourceJpeg = card.resolve("frame.JPG")
        writeTestJpeg(sourceJpeg)
        val rawBytes = "camera RAW".toByteArray()
        card.resolve("frame.RAF").writeBytes(rawBytes)
        registerTestDocuments(context)

        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, card.name)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val importer = MediaImporter(context)
        importer.sync(source, folder) {}
        val images = GalleryImages(context)
        val initial = images.list(folder).single()
        val ratings = GalleryRatings.get(context)
        ratings.toggleRating(folder, initial, 4).await()
        val archived = GalleryMoves(context).moveTo(folder, initial.copy(rating = 4), GalleryFolder.SELECTED)
        val cache = GalleryThumbnailCache.get(context)
        for (size in GalleryThumbnailSize.entries) {
            assertTrue(images.thumbnail(archived.primary, size) != null)
            assertTrue(cache.hasStored(GalleryThumbnailKey(archived.primary, size)))
        }

        val export = JpegEditExport(context)
        suspend fun rotateOnce(file: MediaDocument): MediaDocument {
            val digest = fingerprintMedia(context.contentResolver, file)
            return export.replace(
                folder,
                JpegEditTarget(file.uri, file.name, file.galleryFolder),
                listOf(JpegEditOperation.RotateQuarter),
                digest
            )
        }

        val first = rotateOnce(archived.primary)
        val archive = phone.resolve("_selected")
        val jpeg = archive.resolve("frame.JPG")
        assertEquals("frame.JPG", first.name)
        assertEquals(GalleryFolder.SELECTED, first.galleryFolder)
        assertEquals(32, BitmapFactory.decodeFile(jpeg.path).width)
        for (size in GalleryThumbnailSize.entries) {
            assertFalse(cache.hasStored(GalleryThumbnailKey(archived.primary, size)))
        }
        assertArrayEquals(rawBytes, archive.resolve("frame.RAF").readBytes())
        assertEquals(2, importer.sync(source, folder) {}.skipped)

        val firstBytes = jpeg.readBytes()
        rotateOnce(first)
        assertFalse(firstBytes.contentEquals(jpeg.readBytes()))
        assertEquals(64, BitmapFactory.decodeFile(jpeg.path).width)
        val item = ratings.applyTo(folder, images.list(folder)).single()
        assertEquals("frame.RAF", item.rawAlternative?.name)
        assertEquals(4, item.rating)
        assertTrue(item.selected)
        assertTrue(item.filedIn(GalleryFolder.SELECTED))
        assertArrayEquals(rawBytes, archive.resolve("frame.RAF").readBytes())
        importer.clearDeletedHistory()
        assertEquals(2, importer.sync(source, folder, skipDeletedFiles = false) {}.skipped)
        assertEquals(setOf("_selected"), phone.list().orEmpty().toSet())
        assertEquals(setOf("frame.JPG", "frame.RAF"), archive.list().orEmpty().toSet())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun replacingJpegRejectsStaleBytesAndRecoversAnInterruptedPublish() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-replacement-recovery")
        val jpeg = phone.resolve("photo.jpeg")
        writeTestJpeg(jpeg)
        val original = jpeg.readBytes()
        var blockPublish = true
        var blockRestore = true
        var blockCleanup = false
        registerTestDocuments(
            context,
            rejectRename = { file, name ->
                name == jpeg.name && ((blockPublish && file.name.endsWith(".stage.jpg")) ||
                    (blockRestore && file.name.endsWith(".backup")))
            },
            rejectDelete = { blockCleanup && it.name.endsWith(".backup") }
        )
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val file = images.list(folder).single().primary
        val digest = fingerprintMedia(context.contentResolver, file)
        val target = JpegEditTarget(file.uri, file.name, file.galleryFolder)
        val export = JpegEditExport(context)

        val changed = original.copyOf().apply { this[lastIndex - 2] = (this[lastIndex - 2].toInt() xor 1).toByte() }
        jpeg.writeBytes(changed)
        assertTrue(jpeg.setLastModified(file.modified))
        assertTrue(runCatching { export.replace(folder, target, listOf(JpegEditOperation.RotateQuarter), digest) }.exceptionOrNull() is JpegSourceChanged)
        assertArrayEquals(changed, jpeg.readBytes())
        assertEquals(setOf(jpeg.name), phone.list().orEmpty().toSet())
        jpeg.writeBytes(original)

        assertTrue(runCatching { export.replace(folder, target, listOf(JpegEditOperation.RotateQuarter), digest) }.exceptionOrNull() is IOException)
        val backup = phone.listFiles().orEmpty().single { it.name.endsWith(".backup") }
        assertArrayEquals(original, backup.readBytes())
        assertFalse(jpeg.exists())

        blockRestore = false
        val restored = images.list(folder).single().primary
        assertEquals(target.uri, restored.uri)
        assertArrayEquals(original, jpeg.readBytes())
        assertEquals(setOf(jpeg.name), phone.list().orEmpty().toSet())

        blockPublish = false
        blockCleanup = true
        assertTrue(runCatching { export.replace(folder, target, listOf(JpegEditOperation.RotateQuarter), digest) }.exceptionOrNull() is IOException)
        assertEquals(32, BitmapFactory.decodeFile(jpeg.path).width)
        assertArrayEquals(original, phone.listFiles().orEmpty().single { it.name.endsWith(".backup") }.readBytes())

        blockCleanup = false
        val saved = images.list(folder).single().primary
        assertEquals(jpeg.name, saved.name)
        assertEquals(32, BitmapFactory.decodeFile(jpeg.path).width)
        assertEquals(setOf(jpeg.name), phone.list().orEmpty().toSet())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cropFlipAndStraightenMatchThePreviewOnPortraitDecodes() = runBlocking {
        verifyGeometryFixture(Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cropFlipAndStraightenMatchThePreviewOnLandscapeDecodes() = runBlocking {
        verifyGeometryFixture(Bitmap.createBitmap(32, 64, Bitmap.Config.ARGB_8888))
    }

    /**
     * Both fixtures carry EXIF ROTATE_90, so the landscape file decodes portrait and the
     * portrait file decodes landscape. Preview and export framing must agree on both.
     */
    private suspend fun verifyGeometryFixture(source: Bitmap) {
        val context = RuntimeEnvironment.getApplication()
        val sourceWidth = source.width
        val sourceHeight = source.height
        val phone = files.newFolder(
            if (sourceWidth > sourceHeight) "jpeg-geometry-landscape" else "jpeg-geometry-portrait"
        )
        val jpeg = phone.resolve("frame.JPG")
        val width = sourceWidth.toFloat()
        val height = sourceHeight.toFloat()
        Canvas(source).apply {
            drawRect(0f, 0f, width / 2, height / 2, Paint().apply { color = Color.RED })
            drawRect(width / 2, 0f, width, height / 2, Paint().apply { color = Color.GREEN })
            drawRect(0f, height / 2, width / 2, height, Paint().apply { color = Color.BLUE })
            drawRect(width / 2, height / 2, width, height, Paint().apply { color = Color.YELLOW })
        }
        jpeg.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        ExifInterface(jpeg).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        source.recycle()
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val digest = fingerprintMedia(context.contentResolver, file)
        val export = JpegEditExport(context)

        // EXIF orientation is applied while decoding, swapping the source dimensions.
        val preview = requireNotNull(GalleryImages(context).jpegEditorPreview(jpeg))
        assertEquals(Bitmap.Config.ARGB_8888, preview.config)
        assertEquals(sourceHeight, preview.width)
        assertEquals(sourceWidth, preview.height)
        val operations = listOf(
            JpegEditOperation.Crop(RectF(0f, 0.5f, 1f, 1f)),
            JpegEditOperation.FlipHorizontal,
            JpegEditOperation.RotateQuarter,
            JpegEditOperation.Straighten(15f)
        )
        val copyName = export.saveCopy(folder, file.uri, operations)
        val expected = renderJpegEdit(preview, operations, Long.MAX_VALUE)
        val actual = requireNotNull(BitmapFactory.decodeFile(phone.resolve(copyName).absolutePath))
        assertEquals(expected.width, actual.width)
        assertEquals(expected.height, actual.height)
        // Compare downsampled summaries by mean channel difference so JPEG ringing near adjusted
        // edges cannot fail the comparison, while any framing shift still would.
        val expectedSummary = summarise(expected)
        val actualSummary = summarise(actual)
        var difference = 0L
        for (y in 0 until SUMMARY_EDGE) {
            for (x in 0 until SUMMARY_EDGE) {
                val exported = actualSummary.getPixel(x, y)
                val previewed = expectedSummary.getPixel(x, y)
                difference += abs(Color.red(previewed) - Color.red(exported))
                difference += abs(Color.green(previewed) - Color.green(exported))
                difference += abs(Color.blue(previewed) - Color.blue(exported))
            }
        }
        expectedSummary.recycle()
        actualSummary.recycle()
        expected.recycle()
        actual.recycle()
        assertTrue(
            "Preview and export framings differ by $difference",
            difference < 12.0 * SUMMARY_EDGE * SUMMARY_EDGE * 3
        )

        val replaced = export.replace(
            folder,
            JpegEditTarget(file.uri, file.name, file.galleryFolder),
            listOf(operations.first()),
            digest
        )
        assertEquals("frame.JPG", replaced.name)
        val cropped = requireNotNull(BitmapFactory.decodeFile(phone.resolve("frame.JPG").absolutePath))
        assertEquals(sourceHeight, cropped.width)
        assertEquals(sourceWidth / 2, cropped.height)
        // The bottom half of the decoded frame holds the yellow and green quadrants.
        val sample = cropped.getPixel(4, 4)
        assertTrue(Color.red(sample) > 200 && Color.green(sample) > 200 && Color.blue(sample) < 100)
        cropped.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun straightenExpandsTheCanvasAndFillsNewCornersWhite() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-straighten")
        val jpeg = phone.resolve("tilt.jpeg")
        val red = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        red.eraseColor(Color.RED)
        jpeg.outputStream().use { assertTrue(red.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        red.recycle()
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val digest = fingerprintMedia(context.contentResolver, file)
        val saved = JpegEditExport(context).replace(
            folder,
            JpegEditTarget(file.uri, file.name, file.galleryFolder),
            listOf(JpegEditOperation.Straighten(30f)),
            digest
        )
        assertEquals("tilt.jpeg", saved.name)
        val output = requireNotNull(BitmapFactory.decodeFile(phone.resolve(saved.name).absolutePath))
        assertEquals(72, output.width)
        assertEquals(60, output.height)
        val corner = output.getPixel(0, 0)
        assertTrue(Color.red(corner) > 230 && Color.green(corner) > 230 && Color.blue(corner) > 230)
        val center = output.getPixel(36, 30)
        assertTrue(Color.red(center) > 200 && Color.green(center) < 60 && Color.blue(center) < 60)
        val metadata = ExifInterface(phone.resolve(saved.name))
        assertEquals(ExifInterface.ORIENTATION_NORMAL, metadata.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        output.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun jpegEditorUndoAndResetRestoreEarlierStates() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-history")
        val jpeg = phone.resolve("frame.JPG")
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        jpeg.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        val activity = controller.setup().get()
        val manager = activity.supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            val saveCopy = view.requireViewById<View>(R.id.jpeg_editor_save_copy)
            await { view.requireViewById<View>(R.id.jpeg_editor_rotate).isEnabled }
            assertTrue(saveCopy.isEnabled)
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_save).isEnabled)

            view.requireViewById<View>(R.id.jpeg_editor_rotate).performClick()
            assertEquals(32, preview.drawable?.intrinsicWidth)
            assertEquals(64, preview.drawable?.intrinsicHeight)

            view.requireViewById<View>(R.id.jpeg_editor_crop).performClick()
            preview.layout(0, 0, 320, 480)
            val overlay = view.requireViewById<CropOverlayView>(R.id.jpeg_editor_crop_overlay)
            overlay.setCropRectNormalized(RectF(0f, 0f, 1f, 0.25f))
            view.requireViewById<View>(R.id.jpeg_editor_crop_cancel).performClick()
            view.requireViewById<View>(R.id.jpeg_editor_crop).performClick()
            assertEquals(RectF(0f, 0f, 1f, 1f), overlay.normalizedCrop())

            overlay.setCropRectNormalized(RectF(0f, 0f, 1f, 0.5f))
            view.requireViewById<View>(R.id.jpeg_editor_crop_apply).performClick()
            assertEquals(32, preview.drawable?.intrinsicWidth)
            assertEquals(32, preview.drawable?.intrinsicHeight)

            view.requireViewById<View>(R.id.jpeg_editor_flip).performClick()
            assertTrue(saveCopy.isEnabled)

            saveCopy.performClick()
            await { !editor.isAdded }
            val copy = requireNotNull(BitmapFactory.decodeFile(phone.resolve("frame-edited.jpg").absolutePath))
            assertEquals(32, copy.width)
            assertEquals(32, copy.height)
            copy.recycle()

            val second = JpegEditorDialog.create(folder, file)
            second.showNow(manager, JpegEditorDialog.TAG)
            val secondView = second.requireView()
            val secondPreview = secondView.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            val secondSave = secondView.requireViewById<View>(R.id.jpeg_editor_save_copy)
            await { secondView.requireViewById<View>(R.id.jpeg_editor_rotate).isEnabled }
            val undo = secondView.requireViewById<View>(R.id.jpeg_editor_undo)
            val reset = secondView.requireViewById<View>(R.id.jpeg_editor_reset)
            assertFalse(undo.isEnabled)
            assertFalse(reset.isEnabled)

            secondView.requireViewById<View>(R.id.jpeg_editor_rotate).performClick()
            assertEquals(32, secondPreview.drawable?.intrinsicWidth)
            assertTrue(undo.isEnabled)
            undo.performClick()
            assertEquals(64, secondPreview.drawable?.intrinsicWidth)
            assertEquals(32, secondPreview.drawable?.intrinsicHeight)
            assertTrue(secondSave.isEnabled)
            assertFalse(secondView.requireViewById<View>(R.id.jpeg_editor_save).isEnabled)
            assertFalse(undo.isEnabled)
            assertFalse(reset.isEnabled)

            secondView.requireViewById<View>(R.id.jpeg_editor_rotate).performClick()
            assertEquals(32, secondPreview.drawable?.intrinsicWidth)
            reset.performClick()
            assertEquals(64, secondPreview.drawable?.intrinsicWidth)
            assertEquals(32, secondPreview.drawable?.intrinsicHeight)
            assertTrue(secondSave.isEnabled)
            assertFalse(secondView.requireViewById<View>(R.id.jpeg_editor_save).isEnabled)
            secondSave.performClick()
            await { !second.isAdded }
            val unedited = requireNotNull(BitmapFactory.decodeFile(phone.resolve("frame-edited (2).jpg").path))
            assertEquals(64, unedited.width)
            assertEquals(32, unedited.height)
            unedited.recycle()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun cropOverlayClampsDragsAndHonoursTheRatioLock() {
        val context = RuntimeEnvironment.getApplication()
        val overlay = CropOverlayView(context)
        overlay.setImageRect(RectF(0f, 0f, 200f, 400f))

        touch(overlay, MotionEvent.ACTION_DOWN, 200f, 200f)
        touch(overlay, MotionEvent.ACTION_MOVE, 500f, 200f)
        touch(overlay, MotionEvent.ACTION_UP, 500f, 200f)
        val dragged = overlay.normalizedCrop()
        assertEquals(0f, dragged.left, 0.001f)
        assertEquals(1f, dragged.right, 0.001f)

        overlay.setRatio(1f)
        val square = overlay.normalizedCrop()
        assertEquals(0f, square.left, 0.001f)
        assertEquals(0.25f, square.top, 0.001f)
        assertEquals(1f, square.right, 0.001f)
        assertEquals(0.75f, square.bottom, 0.001f)

        touch(overlay, MotionEvent.ACTION_DOWN, 200f, 300f)
        touch(overlay, MotionEvent.ACTION_MOVE, 100f, 200f)
        touch(overlay, MotionEvent.ACTION_UP, 100f, 200f)
        val corner = overlay.normalizedCrop()
        assertEquals(1f, (corner.right - corner.left) * 200f / ((corner.bottom - corner.top) * 400f), 0.001f)
        assertEquals(0f, corner.left, 0.001f)
        assertEquals(0.25f, corner.top, 0.001f)

        touch(overlay, MotionEvent.ACTION_DOWN, 50f, 150f)
        touch(overlay, MotionEvent.ACTION_MOVE, 500f, 500f)
        touch(overlay, MotionEvent.ACTION_UP, 500f, 500f)
        val moved = overlay.normalizedCrop()
        assertEquals(0.5f, moved.left, 0.001f)
        assertEquals(0.75f, moved.top, 0.001f)
        assertEquals(1f, moved.right, 0.001f)
        assertEquals(1f, moved.bottom, 0.001f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun straightenKeepsTheWholePhotoInsideTheExpandedCanvas() {
        val source = Bitmap.createBitmap(100, 20, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.RED)
        try {
            for (angle in listOf(-45f, 45f)) {
                val result = applyJpegOperation(source, JpegEditOperation.Straighten(angle), Long.MAX_VALUE)
                try {
                    assertEquals(85, result.width)
                    assertEquals(85, result.height)
                    val retained = (0 until result.height).sumOf { y ->
                        (0 until result.width).count { x ->
                            val color = result.getPixel(x, y)
                            Color.red(color) > 200 && Color.green(color) < 80 && Color.blue(color) < 80
                        }
                    }
                    assertTrue("$angle degrees retained $retained of 2000 source pixels", retained >= 1850)
                } finally {
                    result.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun freeCropKeepsTheOppositeEdgeFixedAcrossMoveEvents() {
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication())
        overlay.setImageRect(RectF(0f, 0f, 200f, 200f))
        overlay.setCropRectNormalized(RectF(0.1f, 0.1f, 0.9f, 0.9f))
        touch(overlay, MotionEvent.ACTION_DOWN, 20f, 100f)
        touch(overlay, MotionEvent.ACTION_MOVE, 30f, 100f)
        touch(overlay, MotionEvent.ACTION_MOVE, 40f, 100f)
        assertEquals(0.2f, overlay.normalizedCrop().left, 0.001f)
        touch(overlay, MotionEvent.ACTION_MOVE, 200f, 100f)
        touch(overlay, MotionEvent.ACTION_UP, 200f, 100f)
        val crop = overlay.normalizedCrop()
        assertEquals(0.8f, crop.left, 0.001f)
        assertEquals(0.9f, crop.right, 0.001f)
    }

    @Test
    fun lockedCropStaysInsideTheImageWhenACornerReachesAnEdge() {
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication())
        overlay.setImageRect(RectF(0f, 0f, 200f, 400f))
        overlay.setRatio(1f)
        overlay.setCropRectNormalized(RectF(0.5f, 0f, 1f, 0.25f))
        touch(overlay, MotionEvent.ACTION_DOWN, 100f, 0f)
        touch(overlay, MotionEvent.ACTION_MOVE, 0f, 20f)
        touch(overlay, MotionEvent.ACTION_UP, 0f, 20f)
        val crop = overlay.normalizedCrop()
        assertEquals(0f, crop.top, 0.001f)
        assertEquals(1f, crop.right, 0.001f)
        assertEquals(0.25f, crop.bottom, 0.001f)
        assertEquals(crop.height() * 400f, crop.width() * 200f, 0.001f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun jpegEditorRestoresThePendingStraightenAngle() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-straighten-draft")
        writeTestJpeg(phone.resolve("frame.jpg"))
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val straighten = view.requireViewById<View>(R.id.jpeg_editor_straighten)
            await { straighten.isEnabled }
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            preview.layout(0, 0, 640, 320)
            straighten.performClick()
            val slider = view.requireViewById<Slider>(R.id.jpeg_editor_straighten_slider)
            slider.value = 18f

            val corners = floatArrayOf(0f, 0f, 64f, 0f, 64f, 32f, 0f, 32f)
            preview.imageMatrix.mapPoints(corners)
            assertTrue(corners.indices.all { index ->
                val limit = if (index % 2 == 0) 640f else 320f
                corners[index] in -0.001f..limit + 0.001f
            })

            val state = manager.saveFragmentInstanceState(editor)
            editor.dismiss()
            manager.executePendingTransactions()

            val restored = JpegEditorDialog.create(folder, file)
            restored.setInitialSavedState(state)
            restored.showNow(manager, JpegEditorDialog.TAG)
            val restoredView = restored.requireView()
            await { restoredView.requireViewById<View>(R.id.jpeg_editor_loading).visibility == View.GONE }
            val restoredSlider = restoredView.requireViewById<Slider>(R.id.jpeg_editor_straighten_slider)
            assertEquals(18f, restoredSlider.value, 0.001f)
            restoredView.requireViewById<View>(R.id.jpeg_editor_straighten_apply).performClick()
            assertTrue(restoredView.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
            restored.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun lightLutShapesEachTonalRange() {
        val neutral = jpegLightLut(JpegEditOperation.Light(0f, 0f, 0f, 0f))
        assertTrue(neutral.indices.all { neutral[it] == it })

        val exposure = jpegLightLut(JpegEditOperation.Light(1f, 0f, 0f, 0f))
        assertEquals(0, exposure[0])
        assertTrue(exposure[64] > 64)
        assertTrue(exposure[128] > 128)
        assertEquals(255, exposure[255])
        val twoStops = jpegLightLut(JpegEditOperation.Light(2f, 0f, 0f, 0f))
        assertTrue(twoStops[64] > exposure[64])

        val shadows = jpegLightLut(JpegEditOperation.Light(0f, 0f, 0f, 1f))
        assertTrue(shadows[32] > 32)
        assertEquals(128, shadows[128])
        assertEquals(224, shadows[224])
        val pressed = jpegLightLut(JpegEditOperation.Light(0f, 0f, 0f, -1f))
        assertTrue(pressed[32] < 32)

        val highlights = jpegLightLut(JpegEditOperation.Light(0f, 0f, 1f, 0f))
        assertTrue(highlights[192] > 192)
        assertEquals(32, highlights[32])
        assertEquals(128, highlights[128])
        assertEquals(255, highlights[255])

        val contrast = jpegLightLut(JpegEditOperation.Light(0f, 1f, 0f, 0f))
        assertTrue(contrast[64] < 64)
        assertTrue(contrast[192] > 192)
        assertEquals(128, contrast[128])
        val softened = jpegLightLut(JpegEditOperation.Light(0f, -1f, 0f, 0f))
        assertTrue(softened[64] > 64)
        assertTrue(softened[192] < 192)
    }

    @Test
    fun lightOperationSurvivesDraftEncodingAndSumsPerChannel() {
        val gesture = JpegEditOperation.Light(0.5f, -0.25f, 0.75f, -1f)
        assertEquals(gesture, decodeJpegOperation(gesture.encode()))
        assertTrue(JpegEditOperation.Light(0f, 0f, 0f, 0f).isNeutral)
        assertFalse(gesture.isNeutral)
        val totals = jpegLightTotals(
            listOf(
                JpegEditOperation.Light(0.5f, 0f, 0f, 0f),
                JpegEditOperation.RotateQuarter,
                JpegEditOperation.Light(-0.2f, 0.1f, 0f, 0f)
            )
        )
        assertEquals(0.3f, totals[0], 0.0001f)
        assertEquals(0.1f, totals[1], 0.0001f)
        assertEquals(0f, totals[2], 0.0001f)
        assertEquals(0f, totals[3], 0.0001f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lightAdjustmentsExportThroughSaveCopyAndReplace() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-light-export")
        writeGrayJpeg(phone.resolve("gray.jpg"), 128)
        writeGrayJpeg(phone.resolve("dark.jpg"), 40)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val listed = GalleryImages(context).list(folder)
        val gray = listed.single { it.primary.name == "gray.jpg" }.primary
        val dark = listed.single { it.primary.name == "dark.jpg" }.primary
        val export = JpegEditExport(context)

        val copyName = export.saveCopy(folder, gray.uri, listOf(JpegEditOperation.Light(1f, 0f, 0f, 0f)))
        val copy = requireNotNull(BitmapFactory.decodeFile(phone.resolve(copyName).absolutePath))
        assertEquals(64, copy.width)
        assertEquals(32, copy.height)
        val lifted = Color.red(copy.getPixel(32, 16))
        copy.recycle()
        assertTrue("Exposure export stayed at $lifted", lifted in 150..200)

        val digest = fingerprintMedia(context.contentResolver, dark)
        val replaced = export.replace(
            folder,
            JpegEditTarget(dark.uri, dark.name, dark.galleryFolder),
            listOf(JpegEditOperation.Light(0f, 0f, 0f, 1f)),
            digest
        )
        assertEquals("dark.jpg", replaced.name)
        val output = requireNotNull(BitmapFactory.decodeFile(phone.resolve(replaced.name).absolutePath))
        val shadowed = Color.red(output.getPixel(32, 16))
        output.recycle()
        assertTrue("Shadows export stayed at $shadowed", shadowed in 70..130)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lightSliderGestureCommitsOneEditAndUndoRevertsIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-light")
        writeGrayJpeg(phone.resolve("frame.jpg"), 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            await { view.requireViewById<View>(R.id.jpeg_editor_light).isEnabled }
            val baseline = Color.red(previewPixel(preview, 32, 16))

            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_light_controls).isVisible)
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            dragToneSlider(exposure, 1f)
            assertTrue(
                "The exposure gesture did not brighten the preview",
                Color.red(previewPixel(preview, 32, 16)) > baseline + 30
            )

            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_light_controls).isVisible)
            val undo = view.requireViewById<View>(R.id.jpeg_editor_undo)
            val save = view.requireViewById<View>(R.id.jpeg_editor_save)
            assertTrue(undo.isEnabled)
            assertTrue(save.isEnabled)
            undo.performClick()
            assertEquals(
                baseline.toFloat(),
                Color.red(previewPixel(preview, 32, 16)).toFloat(),
                0f
            )
            assertFalse(undo.isEnabled)
            assertFalse(save.isEnabled)

            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            assertEquals(0f, exposure.value, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lightCommittedGesturesRestoreSlidersAfterRecreation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-light-draft")
        writeGrayJpeg(phone.resolve("frame.jpg"), 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            await { view.requireViewById<View>(R.id.jpeg_editor_light).isEnabled }
            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            dragToneSlider(exposure, 0.5f)

            val state = manager.saveFragmentInstanceState(editor)
            editor.dismiss()
            manager.executePendingTransactions()

            val restored = JpegEditorDialog.create(folder, file)
            restored.setInitialSavedState(state)
            restored.showNow(manager, JpegEditorDialog.TAG)
            val restoredView = restored.requireView()
            await { restoredView.requireViewById<View>(R.id.jpeg_editor_loading).visibility == View.GONE }
            assertTrue(restoredView.requireViewById<View>(R.id.jpeg_editor_light_controls).isVisible)
            val restoredExposure = restoredView.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            assertEquals(0.5f, restoredExposure.value, 0.001f)
            restoredView.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertTrue(restoredView.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
            restored.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun colorLutShapesWarmthAndTint() {
        val neutral = jpegColorLut(JpegEditOperation.Color(0f, 0f, 0f))
        assertTrue(neutral.indices.all { neutral[it] == it % 256 })

        val warm = jpegColorLut(JpegEditOperation.Color(1f, 0f, 0f))
        assertTrue(warm[128] > 128)
        assertEquals(128, warm[256 + 128])
        assertTrue(warm[512 + 128] < 128)
        assertEquals(0, warm[0])
        assertEquals(255, warm[255])
        assertTrue(warm[512 + 255] < 255)

        val cool = jpegColorLut(JpegEditOperation.Color(-1f, 0f, 0f))
        assertTrue(cool[128] < 128)
        assertTrue(cool[512 + 128] > 128)

        val green = jpegColorLut(JpegEditOperation.Color(0f, -1f, 0f))
        assertTrue(green[256 + 128] > 128)
        val magenta = jpegColorLut(JpegEditOperation.Color(0f, 1f, 0f))
        assertTrue(magenta[256 + 128] < 128)
        assertEquals(128, magenta[128])
    }

    @Test
    fun colorOperationSurvivesDraftEncodingAndSumsPerChannel() {
        val gesture = JpegEditOperation.Color(0.5f, -0.25f, 0.75f)
        assertEquals(gesture, decodeJpegOperation(gesture.encode()))
        assertTrue(JpegEditOperation.Color(0f, 0f, 0f).isNeutral)
        assertFalse(gesture.isNeutral)
        val totals = jpegColorTotals(
            listOf(
                JpegEditOperation.Color(0.5f, 0f, 0f),
                JpegEditOperation.RotateQuarter,
                JpegEditOperation.Color(-0.2f, 0.1f, 0f)
            )
        )
        assertEquals(0.3f, totals[0], 0.0001f)
        assertEquals(0.1f, totals[1], 0.0001f)
        assertEquals(0f, totals[2], 0.0001f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun colorAdjustmentsExportThroughSaveCopyAndReplace() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-color-export")
        writeGrayJpeg(phone.resolve("gray.jpg"), 128)
        writeSolidJpeg(phone.resolve("red.jpg"), Color.rgb(200, 40, 40))
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val listed = GalleryImages(context).list(folder)
        val gray = listed.single { it.primary.name == "gray.jpg" }.primary
        val red = listed.single { it.primary.name == "red.jpg" }.primary
        val export = JpegEditExport(context)

        val copyName = export.saveCopy(folder, gray.uri, listOf(JpegEditOperation.Color(1f, 0f, 0f)))
        val copy = requireNotNull(BitmapFactory.decodeFile(phone.resolve(copyName).absolutePath))
        val warmed = copy.getPixel(32, 16)
        copy.recycle()
        assertTrue("Warmth export kept red at ${Color.red(warmed)}", Color.red(warmed) in 138..162)
        assertTrue("Warmth export kept blue at ${Color.blue(warmed)}", Color.blue(warmed) in 90..112)

        val digest = fingerprintMedia(context.contentResolver, red)
        val replaced = export.replace(
            folder,
            JpegEditTarget(red.uri, red.name, red.galleryFolder),
            listOf(JpegEditOperation.Color(0f, 0f, -1f)),
            digest
        )
        assertEquals("red.jpg", replaced.name)
        val output = requireNotNull(BitmapFactory.decodeFile(phone.resolve(replaced.name).absolutePath))
        val drained = output.getPixel(32, 16)
        output.recycle()
        assertTrue(
            "Desaturation export kept channels apart at $drained",
            abs(Color.red(drained) - Color.green(drained)) <= 6 &&
                abs(Color.green(drained) - Color.blue(drained)) <= 6
        )
        assertTrue("Desaturation export landed at $drained", Color.green(drained) in 68..80)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun colorAndLightAdjustmentsCombineInCommitOrder() {
        val context = RuntimeEnvironment.getApplication()
        val source = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(128, 128, 128))
        val rendered = renderJpegEdit(
            source,
            listOf(JpegEditOperation.Light(1f, 0f, 0f, 0f), JpegEditOperation.Color(1f, 0f, 0f)),
            jpegEditPixelBudget(context)
        )
        val pixel = rendered.getPixel(32, 16)
        rendered.recycle()
        source.recycle()
        assertTrue("Exposure did not lift the red channel", Color.red(pixel) in 194..214)
        assertTrue("Exposure and warmth did not stack", Color.red(pixel) > Color.green(pixel))
        assertTrue("Warmth did not cool the blue channel", Color.blue(pixel) in 129..149)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun colorSliderGestureCommitsOneEditAndUndoRevertsIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-color")
        writeGrayJpeg(phone.resolve("frame.jpg"), 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            await { view.requireViewById<View>(R.id.jpeg_editor_color).isEnabled }
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_compare).isEnabled)
            val baseline = Color.red(previewPixel(preview, 32, 16))

            view.requireViewById<View>(R.id.jpeg_editor_color).performClick()
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_color_controls).isVisible)
            val warmth = view.requireViewById<Slider>(R.id.jpeg_editor_color_warmth_slider)
            warmth.layout(0, 0, 400, 60)
            dragToneSlider(warmth, 1f)
            val warmed = previewPixel(preview, 32, 16)
            assertTrue("The warmth gesture did not redden the preview", Color.red(warmed) > baseline + 10)
            assertTrue("The warmth gesture did not cool the blue channel", Color.blue(warmed) < baseline - 10)

            view.requireViewById<View>(R.id.jpeg_editor_color_done).performClick()
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_color_controls).isVisible)
            val undo = view.requireViewById<View>(R.id.jpeg_editor_undo)
            val save = view.requireViewById<View>(R.id.jpeg_editor_save)
            assertTrue(undo.isEnabled)
            assertTrue(save.isEnabled)
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_compare).isEnabled)
            undo.performClick()
            assertEquals(baseline.toFloat(), Color.red(previewPixel(preview, 32, 16)).toFloat(), 0f)
            assertFalse(undo.isEnabled)
            assertFalse(save.isEnabled)
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_compare).isEnabled)

            view.requireViewById<View>(R.id.jpeg_editor_color).performClick()
            assertEquals(0f, warmth.value, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compareHoldShowsSourceAndSaveStillExportsTheEdit() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-compare")
        writeGrayJpeg(phone.resolve("frame.jpg"), 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            await { view.requireViewById<View>(R.id.jpeg_editor_color).isEnabled }
            val baseline = Color.red(previewPixel(preview, 32, 16))

            view.requireViewById<View>(R.id.jpeg_editor_color).performClick()
            val warmth = view.requireViewById<Slider>(R.id.jpeg_editor_color_warmth_slider)
            warmth.layout(0, 0, 400, 60)
            dragToneSlider(warmth, 1f)
            view.requireViewById<View>(R.id.jpeg_editor_color_done).performClick()
            val edited = Color.red(previewPixel(preview, 32, 16))
            assertTrue("The warmth gesture did not redden the preview", edited > baseline + 10)

            val compare = view.requireViewById<View>(R.id.jpeg_editor_compare)
            assertTrue(compare.isEnabled)
            touch(compare, MotionEvent.ACTION_DOWN, 10f, 10f)
            assertEquals(baseline.toFloat(), Color.red(previewPixel(preview, 32, 16)).toFloat(), 0f)
            touch(compare, MotionEvent.ACTION_CANCEL, 10f, 10f)
            assertEquals(edited, Color.red(previewPixel(preview, 32, 16)))
            assertTrue(compare.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(baseline, Color.red(previewPixel(preview, 32, 16)))
            assertTrue(compare.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(edited, Color.red(previewPixel(preview, 32, 16)))

            assertTrue("Comparing consumed the draft", view.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
            view.requireViewById<View>(R.id.jpeg_editor_save).performClick()
            await { !editor.isVisible }
            val saved = requireNotNull(BitmapFactory.decodeFile(phone.resolve("frame.jpg").absolutePath))
            val savedRed = Color.red(saved.getPixel(32, 16))
            saved.recycle()
            assertTrue("Save after comparing stayed at $savedRed", savedRed > baseline + 10)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun colorCommittedGesturesRestoreSlidersAfterRecreation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-color-draft")
        writeGrayJpeg(phone.resolve("frame.jpg"), 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            await { view.requireViewById<View>(R.id.jpeg_editor_color).isEnabled }
            view.requireViewById<View>(R.id.jpeg_editor_color).performClick()
            val warmth = view.requireViewById<Slider>(R.id.jpeg_editor_color_warmth_slider)
            warmth.layout(0, 0, 400, 60)
            dragToneSlider(warmth, 0.5f)

            val state = manager.saveFragmentInstanceState(editor)
            editor.dismiss()
            manager.executePendingTransactions()

            val restored = JpegEditorDialog.create(folder, file)
            restored.setInitialSavedState(state)
            restored.showNow(manager, JpegEditorDialog.TAG)
            val restoredView = restored.requireView()
            await { restoredView.requireViewById<View>(R.id.jpeg_editor_loading).visibility == View.GONE }
            assertTrue(restoredView.requireViewById<View>(R.id.jpeg_editor_color_controls).isVisible)
            val restoredWarmth = restoredView.requireViewById<Slider>(R.id.jpeg_editor_color_warmth_slider)
            assertEquals(0.5f, restoredWarmth.value, 0.001f)
            restoredView.requireViewById<View>(R.id.jpeg_editor_color_done).performClick()
            assertTrue(restoredView.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
            restored.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun toneSliderDragPreviewsLiveFromTheDownsampledDraft() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-live-draft")
        // Keep the fixture inside the editor pixel budget so the committed render succeeds.
        val height = (jpegEditPixelBudget(context) * 9 / 10 / 1600).toInt().coerceIn(200, 1200)
        writeLargeGrayJpeg(phone.resolve("frame.jpg"), 1600, height, 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            fun previewWidth() = (requireNotNull(preview.drawable) as BitmapDrawable).bitmap.width
            await { view.requireViewById<View>(R.id.jpeg_editor_light).isEnabled }
            assertEquals(1600, previewWidth())
            val baseline = Color.red(previewPixel(preview, 32, 16))

            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            // Touching past the track saturates the exposure range regardless of track padding.
            touch(exposure, MotionEvent.ACTION_DOWN, 9900f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 10000f, 30f)
            // The preview follows the drag at draft resolution before the gesture ends.
            await {
                preview.drawable != null &&
                    previewWidth() <= JpegEditorDialog.TONE_DRAFT_EDGE &&
                    Color.red(previewPixel(preview, 32, 16)) > baseline + 30
            }
            assertTrue(
                "The live preview did not brighten while dragging",
                Color.red(previewPixel(preview, 32, 16)) > baseline + 30
            )

            touch(exposure, MotionEvent.ACTION_UP, 10000f, 30f)
            assertEquals(1600, previewWidth())
            assertTrue(
                "The committed gesture did not brighten the preview",
                Color.red(previewPixel(preview, 32, 16)) > baseline + 30
            )

            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            val undo = view.requireViewById<View>(R.id.jpeg_editor_undo)
            assertTrue(undo.isEnabled)
            undo.performClick()
            assertEquals(1600, previewWidth())
            assertEquals(baseline.toFloat(), Color.red(previewPixel(preview, 32, 16)).toFloat(), 0f)
            assertFalse(undo.isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningDragToTheCommittedValueRestoresThePreview() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("jpeg-neutral-return")
        writeGrayJpeg(phone.resolve("frame.jpg"), 128)
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        suspend fun await(condition: () -> Boolean) = withTimeout(5.seconds) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
        }
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            await { view.requireViewById<View>(R.id.jpeg_editor_light).isEnabled }
            val baseline = Color.red(previewPixel(preview, 32, 16))

            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            // Commit one brightening gesture first; touching past the track saturates the range.
            touch(exposure, MotionEvent.ACTION_DOWN, 9900f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 10000f, 30f)
            touch(exposure, MotionEvent.ACTION_UP, 10000f, 30f)
            val committed = Color.red(previewPixel(preview, 32, 16))
            assertTrue("The first gesture did not brighten the preview", committed > baseline + 30)
            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)

            // A second gesture leaves and returns to the committed value: it adds no undo entry,
            // and the live draft from the excursion must not linger in the preview.
            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            touch(exposure, MotionEvent.ACTION_DOWN, 10000f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 0f, 30f)
            await { Color.red(previewPixel(preview, 32, 16)) < baseline - 30 }
            touch(exposure, MotionEvent.ACTION_MOVE, 10000f, 30f)
            touch(exposure, MotionEvent.ACTION_UP, 10000f, 30f)
            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertEquals(committed.toFloat(), Color.red(previewPixel(preview, 32, 16)).toFloat(), 0f)
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun toneSlidersReopenAtTheirExactEndpoints() = runBlocking {
        withToneEditor("jpeg-tone-endpoint") { view ->
            val color = view.requireViewById<View>(R.id.jpeg_editor_color)
            color.performClick()
            val warmth = view.requireViewById<Slider>(R.id.jpeg_editor_color_warmth_slider)
            warmth.layout(0, 0, 400, 60)
            for (value in listOf(-0.9f, 0.18f, -1f)) {
                dragToneSlider(warmth, value)
                assertEquals(value, warmth.value, 0.000001f)
            }
            view.requireViewById<View>(R.id.jpeg_editor_color_done).performClick()
            color.performClick()
            assertEquals(-1f, warmth.value, 0f)
            val drawing = Bitmap.createBitmap(400, 60, Bitmap.Config.ARGB_8888)
            try {
                warmth.draw(Canvas(drawing))
            } finally {
                drawing.recycle()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningSaturationToZeroRestoresColorAndPreservesBothUndoEntries() = runBlocking {
        withToneEditor("jpeg-tone-neutral") { view ->
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            val original = previewPixel(preview, 32, 16)
            view.requireViewById<View>(R.id.jpeg_editor_color).performClick()
            val saturation = view.requireViewById<Slider>(R.id.jpeg_editor_color_saturation_slider)
            saturation.layout(0, 0, 400, 60)
            dragToneSlider(saturation, -1f)
            val gray = previewPixel(preview, 32, 16)
            assertEquals(Color.red(gray), Color.blue(gray))

            dragToneSlider(saturation, 0f)
            assertEquals(original, previewPixel(preview, 32, 16))
            view.requireViewById<View>(R.id.jpeg_editor_color_done).performClick()
            val undo = view.requireViewById<View>(R.id.jpeg_editor_undo)
            undo.performClick()
            assertEquals(gray, previewPixel(preview, 32, 16))
            undo.performClick()
            assertEquals(original, previewPixel(preview, 32, 16))
            assertFalse(undo.isEnabled)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningToZeroBeforeTheDraftDisplaysInvalidatesTheQueuedPreview() = runBlocking {
        withToneEditor("jpeg-tone-stale") { view ->
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            val original = previewPixel(preview, 32, 16)
            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            touch(exposure, MotionEvent.ACTION_DOWN, 200f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 10000f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 200f, 30f)
            touch(exposure, MotionEvent.ACTION_UP, 200f, 30f)
            assertEquals(0f, exposure.value, 0.001f)
            repeat(30) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
            assertEquals(original, previewPixel(preview, 32, 16))
            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun toneGestureUsesTheReleasePositionAndDiscardsCancellation() = runBlocking {
        withToneEditor("jpeg-tone-release") { view ->
            val preview = view.requireViewById<ImageView>(R.id.jpeg_editor_preview)
            val original = previewPixel(preview, 32, 16)
            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            touch(exposure, MotionEvent.ACTION_DOWN, 200f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 10000f, 30f)
            touch(exposure, MotionEvent.ACTION_UP, 200f, 30f)
            assertEquals(0f, exposure.value, 0.001f)
            assertEquals(original, previewPixel(preview, 32, 16))

            touch(exposure, MotionEvent.ACTION_DOWN, 200f, 30f)
            touch(exposure, MotionEvent.ACTION_MOVE, 10000f, 30f)
            touch(exposure, MotionEvent.ACTION_CANCEL, 10000f, 30f)
            assertEquals(0f, exposure.value, 0.001f)
            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertFalse(view.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
            assertEquals(original, previewPixel(preview, 32, 16))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardToneChangesEnterUndoHistory() = runBlocking {
        withToneEditor("jpeg-tone-keyboard") { view ->
            view.requireViewById<View>(R.id.jpeg_editor_light).performClick()
            val exposure = view.requireViewById<Slider>(R.id.jpeg_editor_light_exposure_slider)
            exposure.layout(0, 0, 400, 60)
            val key = KeyEvent.KEYCODE_DPAD_RIGHT
            assertTrue(exposure.onKeyDown(key, KeyEvent(KeyEvent.ACTION_DOWN, key)))
            assertTrue(exposure.value > 0f)
            view.requireViewById<View>(R.id.jpeg_editor_light_done).performClick()
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_undo).isEnabled)
            assertTrue(view.requireViewById<View>(R.id.jpeg_editor_save).isEnabled)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun toneRenderingProcessesTheFinalPartialBlockWithoutChangingTheSource() {
        val source = Bitmap.createBitmap(317, 500, Bitmap.Config.ARGB_8888)
        val original = Color.rgb(130, 95, 70)
        source.eraseColor(original)
        val exposure = JpegEditOperation.Light(1f, 0f, 0f, 0f)
        val warm = JpegEditOperation.Color(1f, 0f, 0f)
        val pixels = source.width.toLong() * source.height
        val rendered = renderJpegEdit(source, listOf(exposure, warm), pixels)
        try {
            val light = jpegLightLut(exposure)
            val color = jpegColorLut(warm)
            val expected = Color.rgb(color[light[130]], color[256 + light[95]], color[512 + light[70]])
            assertEquals(expected, rendered.getPixel(0, 0))
            assertEquals(expected, rendered.getPixel(316, 499))
            assertEquals(original, source.getPixel(316, 499))
        } finally {
            rendered.recycle()
            source.recycle()
        }
    }

    private suspend fun withToneEditor(name: String, check: suspend (View) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder(name)
        writeSolidJpeg(phone.resolve("frame.jpg"), Color.rgb(170, 90, 50))
        registerTestDocuments(context)
        val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val file = GalleryImages(context).list(folder).single().primary
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val manager = controller.get().supportFragmentManager
        try {
            val editor = JpegEditorDialog.create(folder, file)
            editor.showNow(manager, JpegEditorDialog.TAG)
            val view = editor.requireView()
            withTimeout(5.seconds) {
                while (!view.requireViewById<View>(R.id.jpeg_editor_light).isEnabled) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10.milliseconds)
                }
            }
            check(view)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun dragToneSlider(slider: Slider, value: Float) {
        fun xFor(setting: Float): Float = slider.trackSidePadding +
            (setting - slider.valueFrom) / (slider.valueTo - slider.valueFrom) * slider.trackWidth
        touch(slider, MotionEvent.ACTION_DOWN, xFor(slider.value), 30f)
        touch(slider, MotionEvent.ACTION_MOVE, xFor(value), 30f)
        touch(slider, MotionEvent.ACTION_UP, xFor(value), 30f)
    }

    private fun previewPixel(preview: ImageView, x: Int, y: Int): Int {
        val drawable = requireNotNull(preview.drawable)
        return (drawable as BitmapDrawable).bitmap.getPixel(x, y)
    }

    private fun touch(view: View, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        view.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun summarise(bitmap: Bitmap): Bitmap {
        val edge = SUMMARY_EDGE.toFloat()
        val summary = Bitmap.createBitmap(SUMMARY_EDGE, SUMMARY_EDGE, Bitmap.Config.ARGB_8888)
        Canvas(summary).drawBitmap(
            bitmap, null, RectF(0f, 0f, edge, edge), Paint(Paint.FILTER_BITMAP_FLAG)
        )
        return summary
    }

    private fun writeTestJpeg(file: File) {
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
    }

    private fun writeGrayJpeg(file: File, level: Int) = writeSolidJpeg(file, Color.rgb(level, level, level))

    private fun writeLargeGrayJpeg(file: File, width: Int, height: Int, level: Int) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(level, level, level))
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
    }

    private fun writeSolidJpeg(file: File, color: Int) {
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
    }

    @Test
    fun developedJpegCopiesStayStandaloneAndPreserveBothFilesInTheOriginalPair() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("phone")
        val sourceRaw = phone.resolve("DSCF0001.RAF").apply { writeText("original raw") }
        val pairedJpeg = phone.resolve("DSCF0001.JPG").apply { writeText("original jpeg") }
        val unrelatedRaw = phone.resolve("dscf0001-classic-chrome.DNG").apply { writeText("other raw") }
        val render = files.newFile("render.jpg").apply { writeText("developed jpeg") }
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val images = GalleryImages(context)
        val raw = requireNotNull(images.list(destination).single { it.primary.name == pairedJpeg.name }.rawAlternative)
        val settings = FujiFilmSimulation.CLASSIC_CHROME.settings()
        val exporter = FujiJpegExporter(context)

        val first = exporter.saveCopy(destination, raw, settings, render)
        val second = exporter.saveCopy(destination, raw, settings, render)

        assertEquals("DSCF0001-classic-chrome (2).jpg", first)
        assertEquals("DSCF0001-classic-chrome (3).jpg", second)
        assertEquals("original raw", sourceRaw.readText())
        assertEquals("original jpeg", pairedJpeg.readText())
        assertEquals("other raw", unrelatedRaw.readText())
        assertEquals(render.readText(), phone.resolve(first).readText())
        assertEquals(render.readText(), phone.resolve(second).readText())
        val gallery = images.list(destination)
        assertEquals(sourceRaw.name, gallery.single { it.primary.name == pairedJpeg.name }.rawAlternative?.name)
        assertEquals(setOf(unrelatedRaw.name, first, second), gallery.filter { it.rawAlternative == null }
            .map { it.primary.name }.toSet())
    }

    @Test
    fun cameraSaveReplacesTheJpegAndReopensTheRawWithSavedSettings() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("card")
        val phone = files.newFolder("phone")
        val original = testRaf(withCameraXmp = true)
        card.resolve("shot.RAF").writeBytes(original)
        card.resolve("shot.JPG").writeText("original JPEG")
        registerTestDocuments(context)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val importer = MediaImporter(context)
        importer.sync(source, destination) {}
        val images = GalleryImages(context)
        val item = images.list(destination).single()
        val ratings = GalleryRatings.get(context)
        ratings.toggleRating(destination, item, 4).await()
        val writer = FujiPairSave(context)
        val acros = FujiSavedEdit("ACROS", FujiFilmSimulation.ACROS.settings().profileCells)

        val updated = "camera render".byteInputStream().use {
            writer.save(destination, item, requireNotNull(item.rawAlternative), it, acros)
        }
        val raw = phone.resolve("shot.RAF")
        assertEquals("shot.JPG", updated.variant(false).name)
        assertEquals("shot.RAF", updated.variant(true).name)
        assertEquals("camera render", phone.resolve("shot.JPG").readText())
        assertEquals(4, ratings.applyTo(destination, images.list(destination)).single().rating)
        assertEquals(acros, RandomAccessFile(raw, "r").use { FujiRafEdits.read(it.channel) })
        assertEquals(original.size.toLong(), raw.length())
        assertTrue(raw.readBytes().toString(Charsets.ISO_8859_1).contains("camera:Mode=\"Original\""))
        assertTrue(raw.readBytes().takeLast(32).toByteArray().contentEquals(original.takeLast(32).toByteArray()))
        assertTrue(card.resolve("shot.RAF").readBytes().contentEquals(original))

        val editedSize = raw.length()
        val chrome = FujiSavedEdit("CLASSIC_CHROME", FujiFilmSimulation.CLASSIC_CHROME.settings().profileCells)
        "revised render".byteInputStream().use {
            writer.save(destination, updated, requireNotNull(updated.rawAlternative), it, chrome)
        }
        assertEquals(editedSize, raw.length())
        assertEquals(chrome, RandomAccessFile(raw, "r").use { FujiRafEdits.read(it.channel) })
        importer.clearDeletedHistory()
        assertEquals(2, importer.sync(source, destination, skipDeletedFiles = false) {}.skipped)
        assertEquals(setOf("shot.RAF", "shot.JPG"), phone.list()!!.toSet())
    }

    @Test
    fun cameraSaveRestoresBothOriginalsAfterAnInterruptedRollback() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("phone")
        val original = testRaf()
        phone.resolve("shot.RAF").writeBytes(original)
        phone.resolve("shot.JPG").writeText("original JPEG")
        var blockRestoration = true
        registerTestDocuments(context, rejectRename = { file, name ->
            (file.name.endsWith("-jpeg.stage") && name == "shot.JPG") ||
                (blockRestoration && file.name.endsWith(".backup") && name == "shot.JPG")
        })
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val images = GalleryImages(context)
        val item = images.list(destination).single()
        val edit = FujiSavedEdit("ACROS", mapOf(8 to 12))

        val failure = runCatching {
            "camera render".byteInputStream().use {
                FujiPairSave(context).save(destination, item, requireNotNull(item.rawAlternative), it, edit)
            }
        }.exceptionOrNull()
        assertTrue("Expected a provider failure, got $failure", failure != null)
        assertTrue("Recovery must retain the original JPEG", phone.list()!!.any { it.endsWith("-jpeg.backup") })

        blockRestoration = false
        val restored = images.list(destination).single()
        assertEquals("shot.RAF", restored.rawAlternative?.name)
        assertTrue(phone.resolve("shot.RAF").readBytes().contentEquals(original))
        assertEquals("original JPEG", phone.resolve("shot.JPG").readText())
        assertEquals(setOf("shot.RAF", "shot.JPG"), phone.list()!!.toSet())
    }

    @Test
    fun cameraSaveCreatesAPairedJpegForAStandaloneRaf() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("phone")
        phone.resolve("shot.RAF").writeBytes(testRaf())
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "phone")
        val images = GalleryImages(context)
        val raw = images.list(destination).single()

        "camera render".byteInputStream().use {
            FujiPairSave(context).save(destination, raw, raw.primary, it, FujiSavedEdit("as-shot", emptyMap()))
        }

        val pair = images.list(destination).single()
        assertEquals("shot.jpg", pair.primary.name)
        assertEquals("shot.RAF", pair.rawAlternative?.name)
    }

    private fun testRaf(withCameraXmp: Boolean = false): ByteArray {
        val cameraXmp = if (withCameraXmp) {
            val payload = ("http://ns.adobe.com/xap/1.0/\u0000" +
                """<x:xmpmeta><rdf:RDF><rdf:Description xmlns:camera="urn:camera" camera:Mode="Original"/></rdf:RDF></x:xmpmeta>""" +
                " ".repeat(600) + "<?xpacket end='w'?>\u0000").toByteArray()
            ByteBuffer.allocate(4 + payload.size).putShort(0xffe1.toShort())
                .putShort((payload.size + 2).toShort()).put(payload).array()
        } else byteArrayOf()
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe1.toByte(), 0, 4, 1, 2) +
            cameraXmp + byteArrayOf(0xff.toByte(), 0xda.toByte(), 0, 2, 0, 0xff.toByte(), 0xd9.toByte())
        val headerSize = 148
        val metadata = headerSize + jpeg.size + 16
        val sensor = metadata + 8
        return ByteBuffer.allocate(sensor + 32).apply {
            put("FUJIFILMCCD-RAW ".toByteArray())
            position(28)
            put("X-T30 II".toByteArray())
            position(84)
            putInt(headerSize).putInt(jpeg.size).putInt(metadata).putInt(8).putInt(sensor).putInt(32)
            position(headerSize)
            put(jpeg)
            position(sensor)
            put(ByteArray(32) { it.toByte() })
        }.array()
    }

    @Test
    fun migratingHistoryPreservesCompletedImportsDuringRestoreAttempts() {
        val context = RuntimeEnvironment.getApplication()
        context.openOrCreateDatabase("import_history.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                """
                CREATE TABLE imports (
                    destination TEXT NOT NULL,
                    digest TEXT NOT NULL,
                    original_name TEXT NOT NULL,
                    staging_name TEXT,
                    ready INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (destination, digest)
                )
                """.trimIndent()
            )
            db.execSQL("INSERT INTO imports VALUES ('phone', 'old', 'old.RAF', NULL, 0)")
            db.execSQL("INSERT INTO imports VALUES ('phone', 'new', 'new.RAF', 'new.part', 0)")
            db.version = 1
        }

        ImportHistory(context).use { history ->
            assertTrue(history.contains("phone", "old"))
            assertFalse(history.contains("phone", "new"))
            assertEquals(listOf(PendingImport("new", "new.RAF", "new.part")), history.pending("phone"))

            history.begin("phone", PendingImport("old", "old.RAF", "restore.part"))
            assertTrue(history.contains("phone", "old"))
            history.discard("phone", "old")
            assertTrue(history.contains("phone", "old"))
            assertEquals(listOf("new"), history.pending("phone").map { it.digest })
            assertTrue(history.clearedDigests("phone").isEmpty())

            history.markReady("phone", "new")
            history.clearDeletedHistory()
            assertEquals(listOf("new"), history.pending("phone").map { it.digest })
            history.finish("phone", "new", published = false)
            assertEquals(setOf("old", "new"), history.clearedDigests("phone"))
        }
    }

    @Test
    fun migratingVersionFivePreservesCachedSourceFingerprints() {
        val context = RuntimeEnvironment.getApplication()
        val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "card")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "card/clip.MP4")
        val file = MediaDocument(uri, "clip.MP4", "video/mp4", size = 9, modified = 10)
        ImportHistory(context).use { history ->
            history.rememberFingerprint("phone", file, "known digest")
            history.writableDatabase.apply {
                execSQL("ALTER TABLE file_fingerprints RENAME TO source_fingerprints")
                execSQL("DROP TABLE unverified_stages")
                version = 5
            }
        }
        ImportHistory(context).use { history ->
            assertEquals("known digest", history.fingerprint("phone", file))
            history.recordUnverifiedStage("phone", "unfinished.part")
            assertEquals(listOf("unfinished.part"), history.unverifiedStages("phone"))
        }
    }

    @Test
    fun pairRatingsSurviveReopeningAndClearThroughEitherVariant() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("rated-phone")
        val jpg = phone.resolve("photo.jpg").apply { writeText("jpeg bytes") }
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val single = images.list(destination).single()
        ratings.toggleRating(destination, single, 4).await()

        phone.resolve("photo.raf").writeText("raw bytes")
        val pair = images.list(destination).single()
        assertEquals("photo.raf", pair.variant(true).name)
        ratings.reconcile(destination, listOf(pair))
        assertEquals(4, GalleryRatings(context).applyTo(destination, listOf(pair)).single().rating)
        val otherFolder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "different-phone")
        assertEquals(null, ratings.applyTo(otherFolder, listOf(pair)).single().rating)

        assertTrue(jpg.delete())
        val raw = images.list(destination).single()
        assertEquals(4, ratings.applyTo(destination, listOf(raw)).single().rating)
        ratings.toggleRating(destination, raw, 4).await()
        assertEquals(null, ratings.applyTo(destination, listOf(raw)).single().rating)
        GalleryRatingStore(context).use { assertTrue(it.read(destination).isEmpty()) }
    }

    @Test
    fun ratingsFollowRenamesAndIgnoreDifferentFilesOfTheSameSize() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("renamed-phone")
        val original = phone.resolve("original.mp4").apply { writeText("first stream") }
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val items = images.list(destination)
        ratings.toggleRating(destination, items.single(), 5).await()
        ratings.reconcile(destination, items)

        assertTrue(original.renameTo(phone.resolve("renamed.mp4")))
        original.writeText("other stream")
        assertTrue(original.setLastModified(System.currentTimeMillis() + 10_000))
        val renamed = images.list(destination)
        ratings.reconcile(destination, renamed)

        val byName = ratings.applyTo(destination, renamed).associate { it.primary.name to it.rating }
        assertEquals(mapOf("original.mp4" to null, "renamed.mp4" to 5), byName)
    }

    @Test
    fun ratingAndMediaFiltersCombineWhileAnOpenSelectionStaysStable() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("filtered-phone")
        phone.resolve("photo.jpg").writeText("jpeg bytes")
        phone.resolve("clip.mp4").writeText("video bytes")
        phone.resolve("second.mp4").writeText("second video")
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val items = GalleryImages(context).list(destination)
        val clip = items.single { it.primary.name == "clip.mp4" }
        val second = items.single { it.primary.name == "second.mp4" }
        val ratings = GalleryRatings(context)
        val unratedVideos = GallerySelection(GalleryFilter.VIDEOS, RatingFilter.UNRATED)
        val opened = unratedVideos.applyTo(ratings.applyTo(destination, items))
        assertEquals(setOf(clip, second), opened.toSet())

        val earlier = ratings.toggleRating(destination, clip, 1)
        ratings.toggleRating(destination, clip, 4).await()
        earlier.await()
        val updated = ratings.applyTo(destination, items)
        assertEquals(listOf(second), unratedVideos.applyTo(updated))
        assertEquals(setOf(clip, second), opened.toSet())
        assertEquals(listOf("clip.mp4"), GallerySelection(GalleryFilter.VIDEOS, RatingFilter.FOUR)
            .applyTo(updated).map { it.primary.name })
        assertTrue(GallerySelection(GalleryFilter.PHOTOS, RatingFilter.FOUR).applyTo(updated).isEmpty())
        assertEquals(opened.map { it.primary.uri }, unratedVideos.applyTo(updated, keepOpen = clip.primary.uri)
            .map { it.primary.uri })
    }

    @Test
    fun rejectingAPairHidesItFromTheGalleryAndKeepsItsRatingUntilTheStarIsTappedAgain() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("culled-phone")
        phone.resolve("photo.jpg").writeText("jpeg bytes")
        phone.resolve("photo.raf").writeText("raw bytes")
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val items = GalleryImages(context).list(destination)
        val pair = items.single()
        val ratings = GalleryRatings(context)

        ratings.toggleRating(destination, pair, 5).await()
        ratings.setCullingFolder(destination, pair, GalleryFolder.REJECTED).await()
        val rejected = GalleryRatings(context).applyTo(destination, items)
        assertEquals(CullingState(stars = 5, rejected = true), rejected.single().cullingState)
        assertTrue(GallerySelection().applyTo(rejected).isEmpty())
        assertEquals(rejected, GallerySelection(folder = GalleryFolder.REJECTED).applyTo(rejected))
        // Unreviewed means unrated and not filed into the culling folders.
        assertTrue(GallerySelection(rating = RatingFilter.UNRATED).applyTo(rejected).isEmpty())
        assertTrue(GallerySelection(rating = RatingFilter.UNRATED).unreviewedOnly)
        assertFalse(GallerySelection(rating = RatingFilter.UNRATED, folder = GalleryFolder.REJECTED).unreviewedOnly)
        assertFalse(GallerySelection().unreviewedOnly)

        ratings.toggleRating(destination, GalleryItem(requireNotNull(pair.rawAlternative)), 5).await()
        assertEquals(CullingState(rejected = true), ratings.applyTo(destination, items).single().cullingState)

        ratings.setCullingFolder(destination, pair, GalleryFolder.ACTIVE).await()
        val restored = ratings.applyTo(destination, items)
        assertEquals(items, GallerySelection().applyTo(restored))
        assertTrue(GallerySelection(folder = GalleryFolder.REJECTED).applyTo(restored).isEmpty())
        // Unrated and unfiled again, so it shows up as unreviewed.
        assertEquals(restored, GallerySelection(rating = RatingFilter.UNRATED).applyTo(restored))
        assertEquals(setOf("photo.jpg", "photo.raf"), phone.list()!!.toSet())
    }

    @Test
    fun migratingRatingsPreservesStarsAndDocumentAliases() {
        val context = RuntimeEnvironment.getApplication()
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "v1-ratings")
        context.openOrCreateDatabase("media_ratings.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE ratings (id INTEGER PRIMARY KEY, folder TEXT NOT NULL, stars INTEGER NOT NULL)")
            db.execSQL(
                """
                CREATE TABLE rated_documents (
                    rating_id INTEGER NOT NULL REFERENCES ratings(id) ON DELETE CASCADE,
                    uri TEXT NOT NULL, size INTEGER, modified INTEGER NOT NULL, digest TEXT,
                    PRIMARY KEY (rating_id, uri)
                )
                """.trimIndent()
            )
            db.execSQL("INSERT INTO ratings VALUES (12, ?, 4)", arrayOf(destination.toString()))
            db.execSQL("INSERT INTO rated_documents VALUES (12, 'old.jpg', 15, 20, 'fingerprint')")
            db.version = 1
        }

        GalleryRatingStore(context).use { store ->
            val record = store.read(destination).single()
            assertEquals(12L, record.ratingId)
            assertEquals(CullingState(stars = 4), record.state)
            assertEquals("old.jpg", record.uri)
            assertEquals("fingerprint", record.digest)
        }
    }

    @Test
    fun migratingVersionTwoRatingsKeepsRejectedItemsOutOfSelected() {
        val context = RuntimeEnvironment.getApplication()
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "v2-ratings")
        context.openOrCreateDatabase("media_ratings.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                "CREATE TABLE ratings (id INTEGER PRIMARY KEY, folder TEXT NOT NULL, stars INTEGER, rejected INTEGER NOT NULL)"
            )
            db.execSQL(
                """
                CREATE TABLE rated_documents (
                    rating_id INTEGER NOT NULL REFERENCES ratings(id) ON DELETE CASCADE,
                    uri TEXT NOT NULL, size INTEGER, modified INTEGER NOT NULL, digest TEXT,
                    PRIMARY KEY (rating_id, uri)
                )
                """.trimIndent()
            )
            db.execSQL("INSERT INTO ratings VALUES (7, ?, 3, 1)", arrayOf(destination.toString()))
            db.execSQL("INSERT INTO rated_documents VALUES (7, 'rejected.jpg', 14, 50, 'fingerprint')")
            db.version = 2
        }

        GalleryRatingStore(context).use { store ->
            val record = store.read(destination).single()
            assertEquals(CullingState(stars = 3, rejected = true), record.state)
            assertEquals(GalleryFolder.REJECTED, record.state.folder)
            assertEquals("fingerprint", record.digest)
        }
    }

    @Test
    fun rejectingAPairMovesItImmediatelyAndUndoRestoresItWithItsRating() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("move-card")
        val phone = files.newFolder("move-phone")
        card.resolve("photo.jpg").writeText("jpeg bytes")
        card.resolve("photo.raf").writeText("raw bytes")
        registerTestDocuments(context)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, card.name)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val importer = MediaImporter(context)
        assertEquals(2, importer.sync(source, destination) {}.copied)

        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val moves = GalleryMoves(context, ratings)
        val original = images.list(destination).single()
        ratings.toggleRating(destination, original, 4).await()
        val moved = moves.moveTo(destination, original.copy(rating = 4), GalleryFolder.REJECTED)

        val archived = ratings.applyTo(destination, images.list(destination)).single()
        assertEquals(archived, moved)
        assertTrue(archived.primary.uri != original.primary.uri)
        assertTrue(archived.archived)
        assertTrue(archived.rejected)
        assertEquals(4, archived.rating)
        assertEquals(setOf("photo.jpg", "photo.raf"), phone.resolve("_rejected").list()!!.toSet())
        assertFalse(phone.resolve("photo.jpg").exists())
        assertEquals(0, importer.sync(source, destination, skipDeletedFiles = false) {}.copied)
        importer.clearDeletedHistory()
        assertEquals(0, importer.sync(source, destination) {}.copied)

        val undone = moves.moveTo(destination, moved, GalleryFolder.ACTIVE)
        val restored = ratings.applyTo(destination, images.list(destination)).single()
        assertEquals(restored, undone)
        assertEquals(original.primary.uri, restored.primary.uri)
        assertTrue(restored.filedIn(GalleryFolder.ACTIVE))
        assertFalse(restored.rejected)
        assertEquals(4, restored.rating)
        assertEquals("jpeg bytes", phone.resolve("photo.jpg").readText())
        assertEquals("raw bytes", phone.resolve("photo.raf").readText())
        assertTrue(phone.resolve("_rejected").list()!!.isEmpty())
    }

    @Test
    fun selectingAPairMovesBothFilesAndKeepsTheRatingThroughRestore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("select-card")
        val phone = files.newFolder("select-phone")
        val rejected = phone.resolve("_rejected").apply { mkdir() }
        rejected.resolve("reject.jpg").writeText("rejected photo")
        for ((name, contents) in listOf("photo.jpg" to "jpeg bytes", "photo.raf" to "raw bytes")) {
            card.resolve(name).writeText(contents)
            phone.resolve(name).writeText(contents)
        }
        registerTestDocuments(context)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, card.name)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val moves = GalleryMoves(context, ratings)
        val original = images.list(destination).single { it.cullingFolder == GalleryFolder.ACTIVE }
        ratings.toggleRating(destination, original, 4).await()

        val moved = moves.moveTo(destination, original, GalleryFolder.SELECTED)
        val items = ratings.applyTo(destination, images.list(destination))
        val selectedFilter = GallerySelection(GalleryFilter.PHOTOS, RatingFilter.FOUR, GalleryFolder.SELECTED)
        assertTrue(moved.filedIn(GalleryFolder.SELECTED))
        assertEquals(moved.primary.uri, selectedFilter.applyTo(items).single().primary.uri)
        assertEquals(4, selectedFilter.applyTo(items).single().rating)
        assertTrue(GallerySelection().applyTo(items).isEmpty())
        assertEquals("reject.jpg", GallerySelection(folder = GalleryFolder.REJECTED).applyTo(items).single().primary.name)
        assertEquals(setOf("photo.jpg", "photo.raf"), phone.resolve("_selected").list()!!.toSet())

        val importer = MediaImporter(context)
        assertEquals(2, importer.sync(source, destination) {}.skipped)
        assertEquals(2, importer.sync(source, destination, skipDeletedFiles = false) {}.skipped)
        assertFalse(phone.resolve("photo.jpg").exists())

        val restored = moves.moveTo(destination, moved, GalleryFolder.ACTIVE)
        assertTrue(restored.filedIn(GalleryFolder.ACTIVE))
        val afterRestore = ratings.applyTo(destination, images.list(destination))
        assertEquals(4, GallerySelection().applyTo(afterRestore).single().rating)
        assertTrue(selectedFilter.applyTo(afterRestore).isEmpty())
        assertEquals("jpeg bytes", phone.resolve("photo.jpg").readText())
        assertEquals("raw bytes", phone.resolve("photo.raf").readText())
    }

    @Test
    fun cullingReusesImportFingerprintsAndRechecksChangedFiles() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("cull-cache-card")
        val phone = files.newFolder("cull-cache-phone")
        card.resolve("photo.jpg").writeText("jpeg bytes")
        card.resolve("photo.raf").writeText("raw bytes")
        val phoneReads = mutableListOf<String>()
        registerTestDocuments(context, onRead = { if (it.startsWith("${phone.name}/")) phoneReads.add(it) })
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, card.name)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        assertEquals(2, MediaImporter(context).sync(source, destination) {}.copied)

        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val moves = GalleryMoves(context, ratings)
        phoneReads.clear()
        val selected = moves.moveTo(destination, images.list(destination).single(), GalleryFolder.SELECTED)
        assertEquals(2, ratings.knownFingerprints(destination, selected.files).size)
        moves.moveTo(destination, selected, GalleryFolder.ACTIVE)
        assertTrue(phoneReads.isEmpty())

        val raw = phone.resolve("photo.raf")
        val modified = raw.lastModified()
        raw.writeText("new bytes")
        assertTrue(raw.setLastModified(modified + 10_000))
        val rejected = moves.moveTo(destination, images.list(destination).single(), GalleryFolder.REJECTED)
        assertTrue(rejected.filedIn(GalleryFolder.REJECTED))
        assertEquals(listOf("${phone.name}/photo.raf"), phoneReads)
        assertEquals("new bytes", phone.resolve("_rejected/photo.raf").readText())
    }

    @Test
    fun interruptedSelectionKeepsThePairTogetherForRetry() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("split-selection")
        phone.resolve("photo.jpg").writeText("jpeg bytes")
        phone.resolve("photo.raf").writeText("raw bytes")
        var blockMoves = true
        registerTestDocuments(context) { file, target ->
            blockMoves && (file.name == "photo.raf" || target == phone)
        }
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val moves = GalleryMoves(context, ratings)
        val original = images.list(destination).single()

        val failure = runCatching { moves.moveTo(destination, original, GalleryFolder.SELECTED) }.exceptionOrNull()
        assertTrue("Expected an interrupted move, got $failure", failure is GalleryMoveException && failure.needsReload)
        assertTrue(phone.resolve("_selected/photo.jpg").isFile)
        assertTrue(phone.resolve("photo.raf").isFile)
        val split = ratings.applyTo(destination, images.list(destination)).single()
        assertTrue(split.selected)
        assertEquals(2, split.files.size)

        blockMoves = false
        assertEquals(GalleryMoveSummary(1, 0, null), moves.movePending(destination, listOf(split), GalleryFolder.SELECTED))
        assertTrue(ratings.applyTo(destination, images.list(destination)).single().filedIn(GalleryFolder.SELECTED))
    }

    @Test
    fun archiveFiltersClearUnratedAndCountOnlyFullyMovedItems() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("gallery-filters")
        phone.resolve("split.jpg").writeText("split jpeg bytes")
        phone.resolve("split.raf").writeText("split raw bytes")
        val rejected = phone.resolve("_rejected").apply { mkdir() }
        rejected.resolve("archived.jpg").writeText("archived jpeg bytes")
        rejected.resolve("archived.raf").writeText("archived raw bytes")
        registerTestDocuments(context) { file, target ->
            file.name == "split.raf" || target == phone
        }
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val split = images.list(destination).single { it.primary.name == "split.jpg" }
        val failure = runCatching {
            GalleryMoves(context).moveTo(destination, split, GalleryFolder.SELECTED)
        }.exceptionOrNull()
        assertTrue(failure is GalleryMoveException && failure.needsReload)
        assertTrue(phone.resolve("_selected/split.jpg").isFile && phone.resolve("split.raf").isFile)
        context.getSharedPreferences("folders", Context.MODE_PRIVATE).edit()
            .putString("phone", destination.toString())
            .putString("phone_name", phone.name)
            .apply()

        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.Theme_PhotoRawSync)
        controller.setup()
        try {
            activity.requireViewById<NavigationBarView>(R.id.main_navigation).selectedItemId = R.id.navigation_gallery
            val selectedButton = activity.requireViewById<MaterialButton>(R.id.gallery_selected_filter)
            val rejectedButton = activity.requireViewById<MaterialButton>(R.id.gallery_rejected_filter)
            val unratedButton = activity.requireViewById<MaterialButton>(R.id.gallery_unrated_filter)
            for (folderButton in listOf(rejectedButton, selectedButton)) {
                unratedButton.performClick()
                assertTrue(unratedButton.isChecked)
                assertFalse(rejectedButton.isChecked)
                assertFalse(selectedButton.isChecked)

                folderButton.performClick()
                assertTrue(folderButton.isChecked)
                assertFalse(unratedButton.isChecked)
            }
            // Return to the active view before the listing loads so the pending move stays pending.
            selectedButton.performClick()
            withTimeout(5.seconds) {
                while (rejectedButton.text.toString() == activity.getString(R.string.cull_rejected)) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10.milliseconds)
                }
            }
            assertEquals(activity.getString(R.string.cull_selected_count, 0), selectedButton.text.toString())
            assertEquals(activity.getString(R.string.cull_rejected_count, 1), rejectedButton.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aFailedAutomaticRejectionReturnsThePairToTheActiveGallery() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("reject-rollback")
        phone.resolve("photo.jpg").writeText("jpeg bytes")
        phone.resolve("photo.raf").writeText("raw bytes")
        registerTestDocuments(context) { file, target ->
            file.name == "photo.raf" && target.name == "_rejected"
        }
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val original = images.list(destination).single()
        ratings.toggleRating(destination, original, 3).await()
        val failure = runCatching { GalleryMoves(context, ratings).moveTo(destination, original, GalleryFolder.REJECTED) }.exceptionOrNull()
        assertTrue(failure is FileNotFoundException || failure is GalleryMoveException)

        val item = ratings.applyTo(destination, images.list(destination)).single()
        assertFalse(item.rejected)
        assertTrue(item.filedIn(GalleryFolder.ACTIVE))
        assertEquals(3, item.rating)
        assertTrue(phone.resolve("photo.jpg").isFile)
        assertTrue(phone.resolve("photo.raf").isFile)
        assertTrue(phone.resolve("_rejected").list()!!.isEmpty())
    }

    @Test
    fun interruptedPairCanBeRetriedWithoutMovingItsArchivedVariantAgain() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("split-phone")
        phone.resolve("pair.jpg").writeText("jpeg bytes")
        phone.resolve("pair.raf").writeText("raw bytes")
        var blockMoves = true
        registerTestDocuments(context) { file, target ->
            blockMoves && (file.name == "pair.raf" || target == phone)
        }
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val mover = GalleryMoves(context, ratings)
        val pair = images.list(destination).single()
        ratings.toggleRating(destination, pair, 3).await()
        ratings.setCullingFolder(destination, pair, GalleryFolder.REJECTED).await()

        val result = mover.movePending(destination, ratings.applyTo(destination, images.list(destination)), GalleryFolder.REJECTED)
        assertEquals(0, result.moved)
        assertEquals(1, result.failed)
        assertTrue(phone.resolve("_rejected/pair.jpg").exists())
        assertTrue(phone.resolve("pair.raf").exists())
        val split = ratings.applyTo(destination, images.list(destination)).single()
        assertEquals(setOf(GalleryFolder.ACTIVE, GalleryFolder.REJECTED), split.files.map { it.galleryFolder }.toSet())
        assertFalse(split.archived)
        assertEquals(3, split.rating)

        blockMoves = false
        assertEquals(GalleryMoveSummary(1, 0, null), mover.movePending(destination, listOf(split), GalleryFolder.REJECTED))
        val moved = ratings.applyTo(destination, images.list(destination)).single()
        assertTrue(moved.archived)
        assertEquals(3, moved.rating)
        assertEquals(setOf("pair.jpg", "pair.raf"), phone.resolve("_rejected").list()!!.toSet())
    }

    @Test
    fun movePreservesBothCopiesWhenTheRejectedFolderContainsANameCollision() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("collision-phone")
        val archived = phone.resolve("_rejected").apply { mkdir() }
        phone.resolve("photo.jpg").writeText("root jpeg")
        archived.resolve("photo.jpg").writeText("archived jpeg")
        registerTestDocuments(context)

        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val original = images.list(destination).single { !it.archived }
        ratings.setCullingFolder(destination, original, GalleryFolder.REJECTED).await()
        val items = ratings.applyTo(destination, images.list(destination))
        val result = GalleryMoves(context, ratings).movePending(destination, items, GalleryFolder.REJECTED)

        assertEquals(GalleryMoveSummary(0, 1, R.string.cull_move_conflict), result)
        assertEquals("root jpeg", phone.resolve("photo.jpg").readText())
        assertEquals("archived jpeg", archived.resolve("photo.jpg").readText())
    }

    @Test
    fun syncRecognizesFilesAlreadyInRejectedWithoutAnImportRecord() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val card = files.newFolder("archive-card")
        val phone = files.newFolder("archive-phone")
        card.resolve("photo.jpg").writeText("camera jpeg")
        val rejected = phone.resolve("_rejected").apply { mkdir() }
        rejected.resolve("photo.jpg").writeText("camera jpeg")
        registerTestDocuments(context)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, card.name)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)

        val progress = MediaImporter(context).sync(source, destination) {}
        assertEquals(0, progress.copied)
        assertEquals(1, progress.skipped)
        assertFalse(phone.resolve("photo.jpg").exists())
    }

    @Test
    fun deletingAnArchivedPairAndVideoKeepsUnselectedFilesAndHonorsSkipDeleted() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("delete-phone")
        val card = files.newFolder("delete-card")
        val archive = phone.resolve("_rejected").apply { mkdir() }
        for (name in listOf("shot.jpg", "shot.raf", "clip.mp4")) {
            card.resolve(name).writeText("original bytes for $name")
            archive.resolve(name).writeText("original bytes for $name")
        }
        archive.resolve("keep.jpg").writeText("keep archive")
        val root = phone.resolve("keep-root.jpg").apply { writeText("keep root") }
        registerTestDocuments(context)
        val source = DocumentsContract.buildTreeDocumentUri(AUTHORITY, card.name)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val listing = images.list(destination)
        val pair = listing.single { it.rawAlternative != null }
        ratings.toggleRating(destination, pair, 5).await()
        val selected = listing.filter { it.primary.name in setOf("shot.jpg", "clip.mp4") }
        assertEquals(2, selected.size)

        val result = RejectedDeletes(context, ratings).delete(destination, selected)
        assertEquals(RejectedDeleteSummary(3, 0), result)
        assertTrue(root.isFile)
        assertEquals(listOf("keep.jpg"), archive.list()!!.toList())
        GalleryRatingStore(context).use { assertTrue(it.read(destination).isEmpty()) }

        val importer = MediaImporter(context)
        assertEquals(3, importer.sync(source, destination) {}.skipped)
        assertEquals(3, importer.sync(source, destination, skipDeletedFiles = false) {}.copied)
        val restored = ratings.applyTo(destination, images.list(destination))
            .single { it.primary.name == "shot.jpg" }
        assertFalse(restored.rejected)
        assertEquals(null, restored.rating)
    }

    @Test
    fun aPartialDeletionKeepsTheRemainingRawRatedAndAvailableForRetry() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("partial-delete")
        val archive = phone.resolve("_rejected").apply { mkdir() }
        val jpeg = archive.resolve("shot.jpg").apply { writeText("jpeg bytes") }
        val raw = archive.resolve("shot.raf").apply { writeText("raw bytes") }
        var rejectRawDelete = true
        registerTestDocuments(context, rejectDelete = { rejectRawDelete && it == raw })
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val ratings = GalleryRatings(context)
        val pair = images.list(destination).single()
        ratings.toggleRating(destination, pair, 4).await()
        val deleter = RejectedDeletes(context, ratings)

        assertEquals(RejectedDeleteSummary(1, 1), deleter.delete(destination, listOf(pair)))
        assertFalse(jpeg.exists())
        assertTrue(raw.isFile)
        val remaining = ratings.applyTo(destination, images.list(destination)).single()
        assertTrue(remaining.archived)
        assertTrue(remaining.rejected)
        assertEquals(4, remaining.rating)

        rejectRawDelete = false
        assertEquals(RejectedDeleteSummary(1, 0), deleter.delete(destination, listOf(remaining)))
        assertFalse(raw.exists())
        GalleryRatingStore(context).use { assertTrue(it.read(destination).isEmpty()) }
    }

    @Test
    fun deletionRechecksTheConfirmedPairAndLeavesFilesOutsideRejectedInPlace() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val phone = files.newFolder("changed-delete")
        val archive = phone.resolve("_rejected").apply { mkdir() }
        val jpeg = archive.resolve("shot.jpg").apply { writeText("jpeg bytes") }
        val raw = archive.resolve("shot.raf").apply { writeText("raw bytes") }
        val rootFile = phone.resolve("root.jpg").apply { writeText("root jpeg") }
        registerTestDocuments(context)
        val destination = DocumentsContract.buildTreeDocumentUri(AUTHORITY, phone.name)
        val images = GalleryImages(context)
        val listing = images.list(destination)
        val pair = listing.single { it.archived }
        val root = listing.single { !it.archived }
        val staleRootSelection = root.copy(primary = root.primary.copy(galleryFolder = GalleryFolder.REJECTED))
        raw.writeText("replacement raw content")
        val deleter = RejectedDeletes(context, GalleryRatings(context))

        assertEquals(RejectedDeleteSummary(0, 3), deleter.delete(destination, listOf(pair, staleRootSelection)))
        assertEquals("jpeg bytes", jpeg.readText())
        assertEquals("replacement raw content", raw.readText())
        assertEquals("root jpeg", rootFile.readText())
    }

    private fun registerTestDocuments(
        context: Context,
        omitSizes: Boolean = false,
        rejectDelete: (File) -> Boolean = { false },
        rejectRename: (File, String) -> Boolean = { _, _ -> false },
        onRead: (String) -> Unit = {},
        onCreate: (String) -> Unit = {},
        changingRenameIds: Boolean = false,
        rejectMove: (File, File) -> Boolean = { _, _ -> false }
    ) {
        val provider = TestDocuments(
            files.root, rejectDelete, rejectMove, rejectRename, omitSizes, onRead, onCreate, changingRenameIds
        )
        provider.attachInfo(context, ProviderInfo().apply {
            authority = AUTHORITY
            packageName = context.packageName
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
        })
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
    }

    private class TestDocuments(
        private val root: File,
        private val rejectDelete: (File) -> Boolean,
        private val rejectMove: (File, File) -> Boolean,
        private val rejectRename: (File, String) -> Boolean,
        private val omitSizes: Boolean,
        private val onRead: (String) -> Unit,
        private val onCreate: (String) -> Unit,
        private val changingRenameIds: Boolean
    ) : DocumentsProvider() {
        private val revision = AtomicInteger()
        private val renameRevisions = ConcurrentHashMap<String, Int>()
        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: emptyArray())

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
            documentCursor(listOf(resolve(documentId)), projection)

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor = documentCursor(root.resolve(parentDocumentId).listFiles()?.toList().orEmpty(), projection)

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
            documentId.startsWith("$parentDocumentId/")

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            if (mode == "r") onRead(documentId)
            return ParcelFileDescriptor.open(resolve(documentId), ParcelFileDescriptor.parseMode(mode))
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            val file = root.resolve(parentDocumentId).resolve(displayName)
            check(if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile())
            val documentId = id(file)
            onCreate(documentId)
            return documentId
        }

        override fun moveDocument(
            sourceDocumentId: String,
            sourceParentDocumentId: String,
            targetParentDocumentId: String
        ): String {
            val file = resolve(sourceDocumentId)
            val target = root.resolve(targetParentDocumentId)
            val moved = target.resolve(file.name)
            if (rejectMove(file, target) || moved.exists() || !file.renameTo(moved)) {
                throw FileNotFoundException("Move unavailable")
            }
            return id(moved)
        }

        override fun deleteDocument(documentId: String) {
            val file = resolve(documentId)
            if (rejectDelete(file) || !file.delete()) throw FileNotFoundException("Delete unavailable")
        }

        override fun renameDocument(documentId: String, displayName: String): String {
            val file = resolve(documentId)
            val renamed = file.resolveSibling(displayName)
            if (rejectRename(file, displayName) || renamed.exists() || !file.renameTo(renamed)) {
                throw FileNotFoundException("Rename unavailable")
            }
            if (changingRenameIds) renameRevisions[path(renamed)] = revision.incrementAndGet()
            return id(renamed)
        }

        private fun documentCursor(files: List<File>, projection: Array<out String>?): Cursor {
            val columns = projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE)
            return MatrixCursor(columns).apply {
                for (file in files) {
                    val row = newRow()
                    for (column in columns) {
                        row.add(when (column) {
                            Document.COLUMN_DOCUMENT_ID -> id(file)
                            Document.COLUMN_DISPLAY_NAME -> file.name
                            Document.COLUMN_MIME_TYPE -> if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                            Document.COLUMN_SIZE -> if (omitSizes) null else file.length()
                            Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                            Document.COLUMN_FLAGS -> if (file.isDirectory) {
                                Document.FLAG_DIR_SUPPORTS_CREATE
                            } else Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
                            else -> null
                        })
                    }
                }
            }
        }

        private fun path(file: File): String = file.relativeTo(root).invariantSeparatorsPath

        private fun id(file: File): String {
            val path = path(file)
            return renameRevisions[path]?.let { "$path|$it" } ?: path
        }

        private fun resolve(documentId: String): File {
            val file = root.resolve(if (changingRenameIds) documentId.substringBefore('|') else documentId)
            if (id(file) != documentId) throw FileNotFoundException("Document ID changed")
            return file
        }
    }

    companion object {
        private const val AUTHORITY = "com.eddboy.photorawsync.test.documents"
        private const val SUMMARY_EDGE = 24
    }
}
