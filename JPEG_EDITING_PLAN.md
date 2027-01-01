# JPEG editing implementation plan

## Product decisions

- Add an **Edit photo** pencil near **View info** in the Gallery viewer. Below 400 dp, place it just below the toolbar to keep the Back and **JPEG | RAW** controls on one row. Show it when the active file is a JPEG. In a JPEG/RAW pair, switch to **JPEG** to edit it. **Develop RAW with camera** remains in the three-dot menu and handles RAW development. The pencil follows the viewer controls in fullscreen.
- Offer **Crop & rotate** (free crop, aspect ratios, straighten, 90° rotation, and flip), **Light** (exposure, contrast, highlights, and shadows), and **Color** (warmth, tint, and saturation). Include **Undo**, **Reset**, and press-and-hold comparison with the original.
- **Save** writes the rendered result to the current phone JPEG at its existing name and location. Retain its rating, culling state, RAW pairing, and association with the original import. A paired RAF keeps its bytes and its camera development settings.
- **Save as copy** exports a standalone JPEG with a collision-safe name. The destination is the active Gallery root, including when editing from Selected or Rejected. The copy starts unrated and unfiled. **Save as copy** is available with an empty edit history, including after Undo or Reset.
- Saved edits are baked into the output JPEG. Reopening the editor starts from that file with neutral controls. Unsaved edits stay in the session across configuration changes. Presets, retouching, and selective adjustments are outside this plan.
- Geometry edits render in commit order over the EXIF-oriented decode: 90° rotation taps, horizontal flip taps, applied crops, and applied straighten angles are each one committed adjustment. Crop bounds are stored normalized to the canvas present at commit time. Straighten uses a ±45° slider and fits the full rotated photo in the preview. Applied straightening grows the canvas and fills new corners white. Unapplied angles survive recreation. The **Original** ratio chip leaves the crop free; **1:1**, **4:3**, and **16:9** lock the crop ratio. Crop and straighten confirm with **Apply** or **Cancel**. Crop handles keep the selection inside the image and keep the opposite edge or corner anchored during a resize. Reopening a cancelled crop starts with the default bounds for the selected ratio.
- **Undo** reverses the last committed adjustment across all tools and **Reset** restores the session's starting source. Both sit in an always-visible tool row beside Crop, Flip, Straighten, Light, and Rotate. A crop gesture or slider adjustment commits as one undo action when applied.
- The **Light** panel exposes exposure, contrast, highlights, and shadows sliders with neutral defaults and a **Done** button. Each finished slider drag commits immediately as one undo entry; repeated drags on the same slider accumulate deltas, and Undo peels one drag back at a time.

## Status and handoff

The viewer pencil, rotate preview, **Save as copy**, JPEG replacement with **Save**, and the Crop, flip, straighten, edit history, Light, and Color controls slices are implemented. The basic toolset is complete; Gallery and device verification remain.

Update this table in the same change as each slice. Mark the slice **In progress**, **Blocked**, or **Done** as appropriate, and record what passed, what still needs device verification, and the next task. Mark a slice **Done** after its acceptance checks pass. Keep new product decisions here and record any shared storage or viewer rules in [AGENTS.md](AGENTS.md) once implemented.

| Slice | Status | Verification and handoff |
| --- | --- | --- |
| Viewer entry and rotate preview | Done | Debug build, 69 unit tests, and lint passed. Tests cover the 320 dp layout, paired variant switching, rotation state restoration, and discarding the draft without changing the JPEG. Fold hardware checks are tracked in the final slice. |
| Save as copy | Done | Debug build, 70 unit tests, and lint passed. Tests cover editor export, full-resolution pixels with EXIF orientation, capture metadata, collision-safe names, and retry after damaged staging. Real camera JPEG memory checks remain in the device verification slice. |
| Save over the existing JPEG | Done | Debug build, 72 unit tests, and lint passed. Tests cover changed provider IDs, stale source bytes, recovery before and after publication, archived pair and rating preservation, both thumbnail sizes, and repeat Sync after multiple edits. Fold and physical-provider checks remain in the final slice. |
| Crop, flip, straighten, and edit history | Done | Debug build, 81 unit tests, and lint passed. Regression tests cover retaining the full rotated photo, fitting the live preview, multi-event free crop, fixed-ratio edge limits, cancelling a crop, restoring a pending angle, and exporting after Reset. Fold and physical-device checks remain in the final slice. |
| Light controls | Done | Debug build, 86 unit tests, and lint passed. Tests cover the per-channel transfer table with exact shadow/highlight region isolation, exposure midpoint lift and endpoint clamps, draft encoding round trips, full-resolution export through Save as copy and Save, one undo entry per slider gesture with undo restoring the prior tone, and slider totals restored after recreation. Real camera JPEG responsiveness and memory checks remain in the final slice. |
| Color controls and original comparison | Done | Debug build, 93 unit tests, and lint passed. Tests cover the 768-entry white-balance table with per-channel isolation, warmth and tint direction at midtones, saturation collapsing channels toward luma, draft encoding round trips, warmth and desaturation exporting through Save as copy and Save, light and color stacking in commit order, one undo entry per slider gesture with undo restoring the prior tone, Compare swapping to the session source and back with the draft and Save intact, and slider totals restored after recreation. Real camera JPEG responsiveness, memory, and Fold checks remain in the final slice. |
| Gallery and device verification | In progress | Emulator verification passed on the Z Fold 6 AVD (API 36) with generated fixtures: manual-folder Sync deduplicated identical-content JPEGs; pencil sits below the toolbar on the 353 dp cover; rotate, Undo, straighten with white fills, and 1:1 crop drag behave as specified; Save as copy exported a full-resolution 1:1 crop with matching framing, an unrated standalone tile, and a collision-safe `(2)` name; EXIF orientation 6 previewed portrait and exported normalized 1600 × 1200; Save over the pair kept its 3-star rating, RAW pairing, and untouched RAF bytes; re-Sync reported "Imported 0" and recognized the edited pair; the JPEG/RAW toggle showed the RAF embedded preview; the video page played and swiped to photos; an unsaved draft survived unfolding, and Discard left the JPEG byte-identical. Light and Color drag previews now render live from a downsampled draft with coalesced renders, and a drag that returns to its committed value restores the committed preview; Robolectric tests cover the live draft resolution on a 1,600 px fixture and the committed-value return (95 unit tests total). An emulator drag check on the Z Fold 6 AVD confirmed the exposure preview brightens while the drag is still moving, commits on release, and Undo restores the baseline without touching the JPEG. Remaining: physical-device memory and real camera JPEG checks, and confirming Light and Color slider responsiveness on real camera JPEGs. |

## Implementation slices

### Viewer entry and rotate preview

- Wire the pencil to the active viewer variant. Accept `.jpg`, `.jpeg`, and JPEG MIME types for eligible photos. Confirm decodable JPEG input in the editor. Capture its tree document URI when opening so the draft stays tied to that JPEG and its approved destination.
- Open a small Views/Material editor with a fitted preview, a 90° rotate action, and Cancel. Store edit values and the source identity separately from decoded bitmaps. Preserve the draft across rotation, fold/unfold, and resize. Confirm discarding a changed draft when exiting.
- **Acceptance:** A standalone JPEG and the JPEG side of a pair open the editor. RAF, video, and other photo formats keep their current controls. A rotation survives recreation and Cancel leaves the file untouched. At 320 dp, the pencil is reachable and Back and **JPEG | RAW** fit on one row.

### Save as copy

- Render from the original JPEG at full resolution on a worker dispatcher. The bounded preview and export use the same orientation and rotation. The initial pixel budget accounts for two 4-byte-per-pixel buffers and uses 80% of the device memory class up to 256 MiB. Report oversized images in the editor and keep the draft available for retry. Verify the budget on a physical device with real camera JPEGs.
- Publish a staged, validated JPEG through the existing Storage Access Framework destination grant. Reuse standalone name allocation so the copy cannot collide with an existing file or become paired with a RAW. Return to the same viewer page after success and signal the Gallery to reload. Keep the draft on failure.
- Save the rendered pixels in sRGB and normalize EXIF orientation and dimensions. Keep supported camera, lens, capture time, exposure, and GPS tags, along with artist and copyright. Generate the EXIF for the output so the old embedded thumbnail and camera-private metadata stay with the source.
- **Acceptance:** A rotated copy has the expected full-resolution dimensions and appears as an unrated, standalone Gallery item. Repeated copies get distinct names even with case-insensitive filename or RAW-stem conflicts. Verify unchanged source bytes and no visible partial export after an interrupted write.

### Save over the existing JPEG

- Use the same verified export. Save becomes available after an edit. Match the source snapshot shown in the editor by its document ID, filename, physical parent, and content digest under `destinationOperations`. Recheck the original before publication. Replace it in its physical parent, including `_selected` or `_rejected`.
- Share the staged replacement journal with camera development through `GalleryFileReplacement`. Keep the original until the published file passes verification and bookkeeping finishes. Recovery rolls back interrupted publication or finishes bookkeeping after a committed save. Gallery and the destination operations run recovery before using the folder.
- Update rating/culling aliases and import replacement fingerprints. Invalidate compact and wide thumbnails and rebind the current viewer page and filmstrip to the saved document. Keep page order stable and publish the Gallery refresh after the replacement is ready.
- **Acceptance:** Save a standalone JPEG and the JPEG in a pair, including archived copies. Check filename, folder, rating, culling state, and refreshed standard/HQ previews. Verify the paired RAF checksum and that Sync still skips the original with **Skip deleted files** either on or off, including after repeated edits. Inject a write or rename failure and simulate interruption around publication. Verify rollback or recovery on retry.

### Crop, flip, straighten, and edit history

- Add free crop, Original, 1:1, 4:3, and 16:9 aspect ratios, horizontal flip, and straighten. Define transform order using an EXIF-oriented source. Store crop bounds independently of preview resolution and constrain the crop to valid image pixels after rotation or straightening.
- Decode JPEG editor images into software bitmaps for geometry rendering. Use the same centered rotation and expanded canvas dimensions to fit the live straighten preview and render the output.
- Add Undo across tools and Reset to the source. Treat a crop gesture or slider drag as one undo action.
- **Acceptance:** On asymmetric portrait and landscape fixtures with EXIF orientation, preview and exported framing agree for both save actions. Undo reverses the last committed adjustment and Reset restores the session's starting state.

### Light controls

- Add exposure, contrast, highlights, and shadows with neutral defaults. Render committed updates from the session source, render live drag previews from a downsampled draft, and coalesce rapid slider changes so stale renders cannot replace newer preview results.
- **Acceptance:** The controls affect the intended tonal ranges, combine with geometry, and export consistently. Undo treats each slider gesture as one edit. Verify responsiveness with real camera JPEGs.

### Color controls and original comparison

- Add warmth, tint, and saturation using the same preview/export pipeline. Add an accessible **Compare** control that temporarily shows the session source while held and restores the edited preview on release or cancellation.
- **Acceptance:** Color and light adjustments combine and persist through editor recreation. Comparing leaves the draft and undo history intact. Both save actions produce the edited image even after comparing.

### Gallery and device verification

- Run `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`. Extend `ViewerLayoutTest` for entry visibility and compact bounds and use the existing SAF test provider for publication, recovery, and Sync regressions. Add focused transform tests for orientation and crop/export parity.
- Check the Fold cover and inner screens with a standalone JPEG, a JPEG/RAF pair, an archived JPEG, and mixed-media paging. Exercise fullscreen, both saves, cancellation, fold/unfold with unsaved edits, and a save failure followed by retry. Verify new previews in the viewer, filmstrip, and both Gallery thumbnail sizes. Use a physical device for full-resolution camera JPEGs and memory checks.
- Update the Gallery workflow in [README.md](README.md) when both save actions and the basic toolset are available. Record the verification results and any remaining follow-ups in the status table.

## Existing code to start from

- [JpegEditorDialog.kt](app/src/main/java/com/eddboy/photorawsync/JpegEditorDialog.kt) owns the rotation draft and fitted preview. `GalleryImages.jpegEditorPreview` validates the format and shares the viewer’s decode permit.
- [JpegEditExport.kt](app/src/main/java/com/eddboy/photorawsync/JpegEditExport.kt) renders and validates a full-resolution JPEG. [StandaloneJpeg.kt](app/src/main/java/com/eddboy/photorawsync/StandaloneJpeg.kt) stages and verifies copies for the editor and the camera export.
- Viewer actions, current variant, and page updates live in [ImageViewerActivity.kt](app/src/main/java/com/eddboy/photorawsync/ImageViewerActivity.kt). The toolbar is in [activity_image_viewer.xml](app/src/main/res/layout/activity_image_viewer.xml). `ViewerSession.change` and the paired-save refresh show how the viewer accepts a replacement URI.
- [GalleryItem.kt](app/src/main/java/com/eddboy/photorawsync/GalleryItem.kt) allocates standalone JPEG names. [FujiJpegExporter.kt](app/src/main/java/com/eddboy/photorawsync/FujiJpegExporter.kt) stages a copy through SAF. [GalleryFileReplacement.kt](app/src/main/java/com/eddboy/photorawsync/GalleryFileReplacement.kt) owns replacement recovery, rating aliases, and thumbnail invalidation. [FujiPairSave.kt](app/src/main/java/com/eddboy/photorawsync/FujiPairSave.kt) prepares the camera's RAW and JPEG for that transaction.
- [ImportHistory.kt](app/src/main/java/com/eddboy/photorawsync/ImportHistory.kt) records original-to-edited fingerprints. [GalleryImages.kt](app/src/main/java/com/eddboy/photorawsync/GalleryImages.kt), [GalleryMoves.kt](app/src/main/java/com/eddboy/photorawsync/GalleryMoves.kt), [MediaImporter.kt](app/src/main/java/com/eddboy/photorawsync/MediaImporter.kt), and [RejectedDeletes.kt](app/src/main/java/com/eddboy/photorawsync/RejectedDeletes.kt) show where replacement recovery needs to apply. [GalleryFragment.kt](app/src/main/java/com/eddboy/photorawsync/GalleryFragment.kt) observes `destinationFileChanges`.
