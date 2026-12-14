# Camera RAW development plan

## Current workflow

**Develop RAW with camera** opens a sidebar from the viewer’s three-dot menu. The editor loads the RAW’s **As Shot** values and names the matching camera recipe when exactly one saved recipe matches. It exposes output size and quality, push/pull, dynamic range, Film Simulation, white balance, tone, and detail settings. **Preview** opens a full-screen view with pinch zoom, **Close**, and **HQ** when the preview is downsampled. The translucent footer contains **Save as copy**, which exports a standalone JPEG, and **Save**, which stays disabled pending paired replacement.

The X-T30 II and Z Fold 6 produced 6240 × 4160 JPEGs with Classic Chrome and ACROS. A later device test preselected the matching **C3** recipe and verified that changing the size to **M 3:2** exported a 4416 × 2944 JPEG. [Viewer](app/src/main/java/com/eddboy/photorawsync/ImageViewerActivity.kt) · [Development sidebar](app/src/main/java/com/eddboy/photorawsync/FujiDevelopmentSheet.kt) · [Camera conversion](app/src/main/java/com/eddboy/photorawsync/FujiRawConversion.kt) · [JPEG export](app/src/main/java/com/eddboy/photorawsync/FujiJpegExporter.kt)

## 1. Full-screen Preview

- Open the camera-rendered preview in a full-screen viewer with a visible **Close** button. Fit the whole image on screen by default. Back and Close return to the same sidebar selection, adjustments, and scroll position.
- Keep the rendered JPEG temporary until the user saves. Reuse it for either save action when the RAW and settings still match. A settings change invalidates the cached render. Keep the edit available if the camera is unplugged or rendering fails so the user can retry.

## 2. Save as copy

- Keep **Preview** as the sidebar’s only development action. In the fullscreen footer, keep **Save as copy** and **Save** accessible on both Fold screens.
- Export the rendered JPEG under a distinct, collision-safe name beside the RAW. The copy appears as a standalone gallery item. Preserve the original RAF, its paired JPEG, and their gallery association.
- Reuse the existing JPEG export and collision-handling behavior for this action.

## 3. Save edits into the existing RAW and JPEG pair

- **Save** updates the selected phone copy of the RAF and replaces its linked JPEG at the existing filename. The Gallery continues to show one item, and the top-left **JPEG | RAW** toggle continues to open the two variants. If a RAW has no JPEG, create the matching JPEG under the same stem when the pairing is unambiguous.
- First verify a compatible way to write the applied development information into the X-T30 II’s RAF. Preserve the original sensor data and capture metadata. Validate that the updated RAF remains readable by PhotoRawSync and a separate RAW reader. Refresh the embedded preview when the verified RAF write path supports it so the app can show the updated look in the RAW view. **Save** should report a failure if the RAF update cannot be validated. **Save as copy** remains available for JPEG-only export.
- Stage and validate both replacements before publishing them. Retain recoverable originals until both files are published so interruption, partial failure, or retry can recover the pair. Refresh viewer and thumbnail caches and preserve ratings, rejection state, and the existing association with the original card import. Keep the original card file and saved camera presets read-only.
- Reopen the same RAF after saving and verify that the editor loads the saved development settings. Preserve the original capture values needed to understand or revisit the edit.
- For a write prototype, test a versioned edit record in the embedded JPEG’s XMP on a duplicate RAF. Retain the original EXIF and MakerNote metadata, and verify the RAF’s embedded JPEG, metadata, and sensor data offsets before and after any rewrite. Four X-T30 II samples had 130–452 bytes between the embedded JPEG and the next metadata section. The prototype must handle a preview that grows beyond that space. Use an independent decoder such as LibRaw to confirm the resulting X-T30 II RAF still opens. [RAF structure](https://libopenraw.pages.freedesktop.org/formats/raf/) · [ExifTool RAF metadata support](https://exiftool.org/#supported) · [LibRaw camera support](https://www.libraw.org/supported-cameras)

## Camera recipe access

The X-T30 II provides seven custom settings banks, C1–C7. On firmware 2.04 in **USB RAW CONV./BACKUP RESTORE** mode, the Fold read all seven banks twice. C1–C6 returned names, C7 returned a blank name, and both passes returned the same settings. All nine sampled live shooting properties also matched. A blank name alone is insufficient to identify an empty bank. [X-T30 II custom settings and Film Simulations](https://app.fujifilm-dsc.com/en-int/manual/x-t30-2/menu_shooting/image_quality_setting/index.html) · [X-T30 II firmware 2.04 recipe protocol observations](https://github.com/cc519979682-cyber/fuji-xt30ii-webusb)

The recipe properties are absent from the device-info property list on this firmware. The app reads the recipe name and settings directly and restores the temporary USB slot selector after reading. Recipe and shooting settings on the camera are read-only. Rendering uses the camera’s temporary conversion profile and a generated JPEG. [PTP recipe read flow](https://github.com/ILFforever/fujifilm-ptp-recipes/blob/main/docs/protocol.md#8-read-flow)

## Verification

- On the Fold cover and inner screens, open Preview, check that it fills the screen and fits the photo, and close it with both Close and Back. Verify that the editor retains the current settings.
- Use **Save as copy** and check that it adds a separate JPEG while both original files retain their checksums. Repeat to verify collision-safe names.
- Use **Save** on a pair and on a standalone RAF. Check the JPEG filename and dimensions, the Gallery item count, and both directions of the **JPEG | RAW** toggle. Verify the updated RAF reopens with the new development information and that its sensor data and capture metadata are intact.
- Simulate cancellation or failure while publishing the replacements and verify recovery on retry. Confirm sync still recognizes the original card file after an in-place edit. Check that the camera’s saved recipes and live shooting settings stay intact.
