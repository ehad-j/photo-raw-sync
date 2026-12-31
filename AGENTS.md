# PhotoRawSync agent guide

## Project context

PhotoRawSync is a single-module Android app that copies original photos and videos from a camera card or an approved source folder into a phone folder. Sync runs when the user taps **Sync**. The built-in **Gallery** tab shows photos and videos from the selected destination. The viewer supports ratings, selection, and rejection. Selected and Rejected items can be restored, and Rejected items can be permanently deleted. See [README.md](README.md) for the user-facing workflow.

The app uses Kotlin, Android Views and XML, AppCompat, Material 3, and coroutines. The module is `:app` and the package is `com.eddboy.photorawsync`. [app/build.gradle.kts](app/build.gradle.kts) defines Android 10 as the minimum (`minSdk 29`) and currently compiles against and targets SDK 37. Dependencies are in [gradle/libs.versions.toml](gradle/libs.versions.toml).

See the [JPEG editing implementation plan](JPEG_EDITING_PLAN.md) before working on the Gallery JPEG editor. Update its slice status and verification notes in the same change as the implementation.

## Code map

Production Kotlin files are under `app/src/main/java/com/eddboy/photorawsync/`.

- `MainActivity.kt` hosts the Sync and Gallery tabs, launches Android folder pickers, and refreshes the device list when storage changes.
- `SyncViewModel.kt` owns screen state and runs sync and history operations on the IO dispatcher. It stores folder selections, source mode, and the **Skip deleted files** preference in `folders`.
- `CameraCards.kt` lists mounted removable storage, creates the device folder picker intent, and stores approved folders per card in `camera_cards`.
- `MediaImporter.kt` scans source trees, copies media, checks for duplicates, and recovers interrupted imports. `FolderDocuments.kt` holds shared Storage Access Framework queries and media filtering.
- `GalleryFragment.kt` binds the width-adaptive grid, filters, thumbnail badges, and bottom deletion bar. `GalleryItem.kt` groups JPEG/RAW variants into a tile and a viewer page.
- `GalleryImages.kt` lists destination media and decodes thumbnails and viewer images off the main thread. `RafPreview.kt` validates and reads the embedded JPEG byte range from a seekable RAF.
- `GalleryRatings.kt` loads and saves ratings and culling decisions through `GalleryRatingStore.kt`. `RatingFilter.kt` defines `GallerySelection`, which combines media type, rating, and the destination view.
- `ImageViewerActivity.kt` hosts the viewer and assembles the three-dot menu. `ViewerAction.kt` defines file handoffs and `ViewerMenuView.kt` renders the options. `ViewerAdapter.kt` binds photo and video pages. `ViewerFilmstrip.kt` follows the current page and reuses the compact thumbnail cache. `ZoomablePhotoView.kt` handles zoom, pan, and swiping at the image edge.
- `JpegEditorDialog.kt` opens an editor for the active JPEG and retains the rotation draft across recreation. **Save** replaces the JPEG and refreshes the same viewer page, including standard and HQ images and the filmstrip. **Save as copy** exports to the main Gallery. The pencil sits below the toolbar on windows narrower than 400 dp so the JPEG/RAW toggle keeps its place beside Back. `GalleryImages.kt` validates and bounds the preview decode.
- `JpegEditExport.kt` hashes the same source snapshot the editor previews and revalidates the source before replacement. It renders a full-resolution sRGB JPEG with supported capture EXIF and normalized orientation. `StandaloneJpeg.kt` publishes new copies. `GalleryFileReplacement.kt` stages, verifies, and journals replacement of one JPEG or a developed RAW/JPEG pair under `destinationOperations`. It records import fingerprints, updates rating aliases, and invalidates thumbnails before removing the backups.
- `MediaInfoReader.kt` reads image EXIF and video container metadata off the main thread. `MediaInfoSheet.kt` displays it for the selected viewer file and observes the actual decoded bitmap or video size from `ViewerAdapter`.
- `ViewerVideoPage.kt` plays destination video URIs with Media3. Only the selected, attached video page starts a player. Leaving that page or stopping the activity releases playback resources.
- `ImportHistory.kt` manages the SQLite copy journal in `import_history.db`. `GalleryMoves.kt` handles Selected and Rejected moves and restoration, and `RejectedDeletes.kt` handles permanent deletion.
- `SyncSettingsDialog.kt` contains the deleted-files switch and history-clear confirmation. The home and Settings layouts are in `app/src/main/res/layout/`.
- `FujiDevelopmentSheet.kt` binds the custom profile menu, and `FujiAdjustmentPanel.kt` binds Film Simulation and the other adjustments. `FujiCameraRecipes.kt` reads camera slots, `FujiRawConversion.kt` handles camera rendering, and `FujiFullscreenPreview.kt` hosts the rendered JPEG and save actions.

## Storage and sync behavior

- Keep using the Storage Access Framework and persisted tree URI grants. The source needs read access and the destination needs read and write access. A manual source, a phone folder, and a remembered device folder can share the same grant, so check all references before releasing it.
- Device mode lists volumes Android reports as mounted removable storage, including read-only cards. It opens at `DCIM` and accepts that folder or a descendant on the selected card. Manual mode accepts any approved source tree. Treat camera subfolder names as arbitrary and scan recursively.
- The importer accepts image and video MIME types and falls back to the extensions listed in `FolderDocuments.kt`. Importing a format is a byte-copy operation and is separate from viewing it.
- Imported files go directly into the chosen destination folder. SHA-256 content digests identify repeat imports per destination tree URI, including copies already present in the phone folder. Sync caches verified source and destination fingerprints by document URI, size, and modification time. Before writing a likely duplicate, sync hashes the source and checks existing fingerprints. Different files can have the same name, so preserve the numeric suffix behavior for collisions.
- **Skip deleted files** is on by default. A completed import stays in history even after the phone copy is removed. With the switch off, sync compares current destination contents so it can restore missing files while skipping copies already present.
- **Clear deleted history** resets deletion suppression across destinations while retaining the copy journal. Later syncs recheck affected files and resume tracking when a copy is found or restored. Sync, history clearing, archive moves, and permanent deletion share `destinationOperations`. Sync recognizes content in `_selected` and `_rejected` with either skip-deleted setting.
- Preserve the staged-write sequence. The importer journals the temporary filename before copying. It hashes the source as it writes and verifies the temporary file in the destination before advancing the journal to ready. It then publishes the file and finishes the journal entry. Retry logic discards unverified stages and reconciles ready entries. The current schema is version 6 and has migrations from versions 1–5. It records original import fingerprints for edited RAW and JPEG files so sync can recognize a saved pair.

## Gallery and viewer behavior

- `GalleryFilter.kt` defines the **All**, **Photos**, and **Videos** buttons. The separate **Rating** menu (All plus 1–5 stars) and the **Unrated** toggle combine with the mutually exclusive **Selected** and **Rejected** folder filters in `GallerySelection`. **Unrated** shows media with no saved rating that has not been filed into the culling folders. The filter state survives tab switches and configuration changes.
- The main Gallery lists active media from the destination root. Selected and Rejected include marked media and files in `_selected` and `_rejected` respectively. The viewer opens the current filtered list and keeps its page order while ratings or culling decisions change. Pairing uses the case-insensitive filename stem and exactly one JPEG and one RAW. Ambiguous matches get separate tiles. Paired tiles prefer the JPEG thumbnail and sort by the newer modification time.
- Square grid thumbnails are up to 256 px on compact layouts and 384 px at 600 dp and wider. JPEG thumbnails come from the original JPEG because Android's provider can supply an embedded thumbnail with black padding. RAF thumbnails and previews use the larger embedded JPEG when available. Android's preview APIs cover other supported formats and fallback cases. Video thumbnails use the storage provider or a scaled frame extracted with MediaMetadataRetriever.
- `GalleryThumbnailCache.kt` shares a 16 MiB memory cache and a 64 MiB least-recently-used disk cache across both grid sizes. It uses document URI, byte count, and modification time and invalidates thumbnails for saved RAW/JPEG pairs after edits. After successful Sync, the first 12 main Gallery items get both thumbnail sizes in the background. Standard viewer previews are capped at 2,560 px, and standard and HQ viewer decodes share one permit. HQ uses the original JPEG or embedded RAF preview at its native resolution within the viewer's memory budget. If HQ is unavailable, the viewer returns to the standard preview.
- The wide viewer layout uses `layout-sw600dp-w600dp` and requires both the smallest width and current width to be at least 600 dp. Its toolbar shows the active filename and page position, and a collapsible filmstrip with paging arrows appears when the list has multiple items. The compact toolbar puts **JPEG | RAW** beside Back on one row and the paging arrows beside the stars. Review controls start visible in the wide layout and in compact Selected or Rejected views.
- **View info** is in the viewer toolbar. The three-dot menu offers **Show rating** or **Hide rating** and the file handoffs for the active JPEG, RAW, or video. **Open with** launches Android’s app picker. **Share** opens the sharesheet. Both handoffs grant temporary read access to the active file. The menu scrolls when needed and closes on Back, an outside tap, or a file or fullscreen change.
- The JPEG or RAW preference carries across paired pages. A single tap toggles the viewer controls and system bars, and the fullscreen state persists across swipes. HQ applies to the current page, preserves zoom when swapping resolutions, and resets when a different page is selected.
- **View info** uses stored orientation to display original dimensions where available. The displayed size is the actual decoded photo bitmap or rendered video frame for the active URI and updates if a preview finishes loading. Keep these values separate from file size and display zoom. Use the file’s modified time as the fallback when metadata has no readable capture timestamp.

## Layout and verification

The home screen adapts to available window width. Folder cards stack on narrow screens and sit side by side at 600 dp and above. The wide-screen overrides are in `app/src/main/res/values-w600dp/sync_layout.xml`. Each card sizes to its own contents. The Z Fold 6 cover and inner emulator profiles have been used to verify both layouts, including resizing while Settings is open.

Run the Gradle wrapper from the project root. Use `.\gradlew.bat` on Windows. The daemon JVM is pinned to Java 25 in `gradle/gradle-daemon-jvm.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

- `CameraCardsTest` covers mounted-card filtering, initial picker location, and reuse of a persisted approval.
- `MediaImporterTest` exercises SAF imports, journal and ratings migrations, duplicate detection, gallery filtering and pairing, thumbnail warmup, Select, Reject, Restore, partial failures, permanent deletion, and resync behavior. It runs on the host with Robolectric at API 29.
- `GalleryThumbnailCacheTest` covers compact and wide size selection, disk reuse after reopening, least-recently-used eviction, and invalidation of both variants.
- `ViewerSessionTest` covers accepted moves finishing after the viewer closes and Restore paging past photos that are already restored or still moving.
- `ViewerLayoutTest` checks the wide filmstrip and compact review controls, including the single-row JPEG/RAW toolbar at 320 dp and compact phone landscape and narrow tablet windows.
- `ViewerActionsTest` covers the Share and Open with intents and temporary read grants. `MediaInfoReaderTest` covers EXIF fields, recorded timestamp parsing, and dimension orientation.
- `RafPreviewTest` covers reading the embedded JPEG range from a large RAF and rejecting invalid ranges.
- Check the Gallery and viewer at Fold cover and inner widths with real camera files. Verify the single-row JPEG/RAW toolbar on the cover and check that the filmstrip highlights the current page during paging and culling on the inner display. Exercise paired and standalone files, mixed photo and video paging, fullscreen, HQ reset, and metadata for the active variant.
- With Gallery closed, sync a mix of JPEGs, a JPEG/RAW pair, and a standalone RAF. Verify that Sync prepares both thumbnail sizes for the first 12 items. Reopen the app and check that Gallery loads compact thumbnails from disk on the cover display. Unfold with Gallery open and verify that the inner display loads the wide thumbnails. Check that saving a RAW edit refreshes the affected tile.
- On the cover display, verify that Select and Reject advance while a JPEG/RAW pair moves and that Undo restores both files. In Selected and Rejected, check that Restore advances while other items remain and returns to Gallery after the last restore succeeds. Check Rejected deletion, cancellation, and the bottom controls.
- Check video visibility and playback separately. The Fold emulator rejected a 3840 × 2880 10-bit HEVC clip at decode time, so use a compatible H.264 sample to verify playback controls there.
- A virtual SD card can exercise detection, the Android picker, and saved grants on an emulator. Use a physical phone and reader to verify hardware compatibility.

## Ratings and culling

- `media_ratings.db` stores ratings and culling decisions per destination. A JPEG/RAW pair shares one rating and culling decision. The rating store reuses verified Sync fingerprints for unchanged files and reads file contents when its caches miss. Fingerprints let the app recover unambiguous renames. Tapping the selected star again clears the rating.
- **Select** moves photos into `_selected` and **Reject** moves files into `_rejected`. Both actions advance the viewer while the move runs, then update the document aliases and offer **Undo**. Accepted moves continue when the user leaves the viewer. **Undo** and **Restore to Gallery** use the same restore path. The Restore button advances within the current view while the move runs. Undo keeps the viewer on the current page. Opening Selected or Rejected attempts to finish earlier marked moves. Keep paired files together and preserve both files when a target name conflicts.
- **Delete all** and long-press selection apply to archived items shown by the current filters. The bottom bar switches to selection controls during long-press selection. The confirmation counts gallery items and physical files separately. `RejectedDeletes.kt` revalidates the files inside `_rejected`, records fingerprints in import history before deletion, and removes rating aliases after successful deletes. A remaining variant stays available for retry if a paired deletion fails partway through.

## RAW rendering

- **Develop RAW with camera** uses the X-T30 II over USB in **USB RAW CONV./BACKUP RESTORE** mode. Read C1–C7 without writing recipe values or changing live shooting settings. Restore the temporary USB slot selector after the reads.
- Populate **Film Simulation** and the other adjustments from the RAW. Show a matching **Custom camera profile** when exactly one named slot matches the as-shot values. Leave the profile field blank for missing or ambiguous matches. Applying a profile sets its recipe values while preserving output and exposure overrides. Changing Film Simulation changes that setting alone. **Reset to As Shot** clears the overrides.
- **Save** stores the applied settings in versioned XMP inside the RAF’s embedded JPEG and replaces its paired JPEG at the same filename. The original capture preview and sensor data stay in the RAF. Reopening the editor restores saved overrides from the XMP. **Save as copy** exports a standalone JPEG. `FujiPairSave.kt` prepares both files and uses the shared replacement journal. Recover interrupted saves before listing Gallery or running destination operations. Keep the existing `fuji-pair-*.json` format so pending camera saves survive upgrades.
- Use a physical phone and camera to verify both dropdowns. Check a matching RAW and an unmatched RAW, then change Film Simulation with a profile selected and confirm the profile and other values stay selected. Verify that **Reset to As Shot** and reopening a saved edit restore the expected values.

RAF previews, including HQ, use the camera-rendered embedded JPEG with its Film Simulation. Full-resolution sensor decoding would need a dedicated decoder such as LibRaw. Verify camera and compression coverage, render time, and peak memory on a physical device before adding it.
