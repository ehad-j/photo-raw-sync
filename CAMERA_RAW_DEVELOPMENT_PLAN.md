# Camera RAW development plan

## Current workflow

**Develop RAW with camera** opens a sidebar from the viewer’s three-dot menu. **Film Simulation** and the other adjustments populate from the RAW’s as-shot profile. The separate **Custom camera profile** dropdown lists C1–C7 and preselects a unique named match. The profile field stays blank when there is no match. Applying a profile updates the recipe settings. Changing Film Simulation preserves the other adjustments, and **Reset to As Shot** restores the original settings.

**Preview** opens a fullscreen view with pinch zoom, **Close**, and **HQ** when the preview is downsampled. The footer contains **Save as copy**, which exports a standalone JPEG, and **Save**, which updates the RAF’s development metadata and replaces the paired JPEG. Reopening the editor restores the saved settings.

The X-T30 II and Z Fold 6 produced 6240 × 4160 JPEGs with Classic Chrome and ACROS. Changing the size to **M 3:2** produced a 4416 × 2944 JPEG. A paired save restored **Velvia / Vivid** when reopened, and LibRaw decoded identical sensor samples before and after the save. A later test selected **C1** with Classic Chrome, changed Film Simulation to **Provia / Standard** while keeping C1 and the image size, then restored **C3** and **Pro Neg. Std** with **Reset to As Shot**. [Viewer](app/src/main/java/com/eddboy/photorawsync/ImageViewerActivity.kt) · [Development sidebar](app/src/main/java/com/eddboy/photorawsync/FujiDevelopmentSheet.kt) · [Camera conversion](app/src/main/java/com/eddboy/photorawsync/FujiRawConversion.kt) · [JPEG export](app/src/main/java/com/eddboy/photorawsync/FujiJpegExporter.kt)

## 1. Full-screen Preview

- Open the camera-rendered preview in a full-screen viewer with a visible **Close** button. Fit the whole image on screen by default. Back and Close return to the same sidebar selection, adjustments, and scroll position.
- Keep the rendered JPEG temporary until the user saves. Reuse it for either save action when the RAW and settings still match. A settings change invalidates the cached render. Keep the edit available if the camera is unplugged or rendering fails so the user can retry.

## 2. Save as copy

- Keep **Preview** as the sidebar’s only development action. In the fullscreen footer, keep **Save as copy** and **Save** accessible on both Fold screens.
- Export the rendered JPEG under a distinct, collision-safe name beside the RAW. The copy appears as a standalone gallery item. Preserve the original RAF, its paired JPEG, and their gallery association.
- Reuse the existing JPEG export and collision-handling behavior for this action.

## 3. Save edits into the existing RAW and JPEG pair

- **Save** updates the selected phone copy of the RAF and replaces its linked JPEG at the existing filename. The Gallery continues to show one item, and the top-left **JPEG | RAW** toggle continues to open the two variants. If a RAW has no JPEG, create the matching JPEG under the same stem when the pairing is unambiguous.
- Store the applied settings in a versioned XMP record inside the X-T30 II RAF’s embedded JPEG. Keep its original capture preview, EXIF, MakerNote, and sensor data. The JPEG variant shows the developed image and the RAW variant shows the original capture preview. **Save as copy** remains available for JPEG-only export.
- Stage and validate both replacements before publishing them. Retain recoverable originals until both files are published so interruption, partial failure, or retry can recover the pair. Refresh viewer and thumbnail caches and preserve ratings, rejection state, and the existing association with the original card import. Keep the original card file and saved camera presets read-only.
- Reopen the same RAF after saving and verify that the editor loads the saved development settings. Preserve the original capture values needed to understand or revisit the edit.
- Use padding in the camera’s existing XMP packet when available. If the packet needs more room, grow the embedded JPEG and shift the metadata and sensor section offsets by the same amount. Verify the resulting RAF against an independent decoder such as LibRaw. [RAF structure](https://libopenraw.pages.freedesktop.org/formats/raf/) · [ExifTool RAF metadata support](https://exiftool.org/#supported) · [LibRaw camera support](https://www.libraw.org/supported-cameras)

## Camera recipe access

The X-T30 II provides seven custom settings banks, C1–C7. On firmware 2.04 in **USB RAW CONV./BACKUP RESTORE** mode, the Fold read all seven banks twice. C1–C6 returned names, C7 returned a blank name, and both passes returned the same settings. All nine sampled live shooting properties also matched. A blank name alone is insufficient to identify an empty bank. [X-T30 II custom settings and Film Simulations](https://app.fujifilm-dsc.com/en-int/manual/x-t30-2/menu_shooting/image_quality_setting/index.html) · [X-T30 II firmware 2.04 recipe protocol observations](https://github.com/cc519979682-cyber/fuji-xt30ii-webusb)

The recipe properties are absent from the device-info property list on this firmware. The app reads the recipe name and settings directly and restores the temporary USB slot selector after reading. Recipe and shooting settings on the camera are read-only. Rendering uses the camera’s temporary conversion profile and a generated JPEG. [PTP recipe read flow](https://github.com/ILFforever/fujifilm-ptp-recipes/blob/main/docs/protocol.md#8-read-flow)

## Verification

- Open an as-shot RAW with a unique named profile and another without one. Check that Film Simulation and the other settings populate in both cases, and that the profile field is blank for the unmatched RAW. Apply a C-slot, change Film Simulation independently, then reset to confirm the original settings return.
- On the Fold cover and inner screens, open Preview, check that it fills the screen and fits the photo, and close it with both Close and Back. Verify that the editor retains the current settings.
- Use **Save as copy** and check that it adds a separate JPEG while both original files retain their checksums. Repeat to verify collision-safe names.
- Use **Save** on a pair and on a standalone RAF. Check the JPEG filename and dimensions, the Gallery item count, and both directions of the **JPEG | RAW** toggle. Verify the updated RAF reopens with the new development information and that its sensor data and capture metadata are intact.
- Simulate cancellation or failure while publishing the replacements and verify recovery on retry. Confirm sync still recognizes the original card file after an in-place edit. Check that the camera’s saved recipes and live shooting settings stay intact.
