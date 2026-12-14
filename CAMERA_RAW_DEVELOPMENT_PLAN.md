# Camera RAW development plan

## Goal

Open **Develop RAW with camera** from the viewer’s three-dot menu to choose a recipe, preview the camera’s rendering, and export a full-resolution JPEG. Prioritize the user’s named camera recipes and also offer the camera’s built-in Film Simulations.

The X-T30 II and Z Fold 6 already produced 6240 × 4160 JPEGs with Classic Chrome and ACROS. The current implementation offers those two choices and exports immediately after selection. [Viewer entry point](app/src/main/java/com/eddboy/photorawsync/ImageViewerActivity.kt) · [Camera conversion](app/src/main/java/com/eddboy/photorawsync/FujiRawConversion.kt) · [JPEG export](app/src/main/java/com/eddboy/photorawsync/FujiJpegExporter.kt)

## 1. Verify read-only access to camera recipes

The X-T30 II provides seven custom settings banks, C1–C7. Each bank can hold a custom name and settings such as Film Simulation, white balance, and tone. [X-T30 II custom settings and Film Simulations](https://app.fujifilm-dsc.com/en-int/manual/x-t30-2/menu_shooting/image_quality_setting/index.html)

Verified on the physical X-T30 II running firmware 2.04 in **USB RAW CONV./BACKUP RESTORE** mode. The Fold read all seven banks twice. C1–C6 returned names, C7 returned a blank name, and each returned 23 setting values. Both passes matched. The USB slot selector returned to its original value and all nine sampled live shooting properties matched their initial values. A blank name alone is insufficient to identify an empty bank. [X-T30 II firmware 2.04 recipe protocol observations](https://github.com/cc519979682-cyber/fuji-xt30ii-webusb)

- The recipe properties are absent from the device-info property list on firmware 2.04. After verifying model and USB mode, query the recipe name (`0xD18D`) and settings (`0xD18E`–`0xD1A4`) directly. Snapshot the temporary USB slot selector (`0xD18C`), select each slot for the query, and restore the original selector at the end. [PTP recipe read flow](https://github.com/ILFforever/fujifilm-ptp-recipes/blob/main/docs/protocol.md#8-read-flow)
- Treat saved camera banks and active shooting settings as read-only. Work from a copy of each recipe. The USB selector controls which slot a read targets. **Preview** and **Save** operate on the temporary conversion profile and generated JPEG so the saved banks and active shooting settings stay intact.
- Map the recipe’s verified, RAW-compatible image settings to the camera’s temporary conversion profile. Surface any settings that cannot be applied so a partial render is clear. Verify a recipe with a visible setting beyond its Film Simulation to distinguish a full recipe from a base simulation.
- If this model or mode cannot expose the banks through read-only access, show that status and keep the built-in choices available. A phone-local recipe can be considered separately.

## 2. Build the sidebar and connect Save

- Open a scrollable right-side panel over the viewer. Close it by swiping it toward the right edge, tapping **Close**, or pressing Back. The panel handles its dismissal gesture while the viewer is open on the same RAF.
- Put named recipes first in the **Film Simulation** dropdown under **Camera recipes**. Display each recipe’s name and slot, such as **C3 · Night Street**. Use the slot number for unnamed recipes and omit a slot when the camera reliably identifies it as empty. Put **Built-in Film Simulations** below them. Start that group with Classic Chrome and ACROS and add options as they are verified on the connected model.
- Keep **Preview** and **Save** side by side in a fixed footer. Give the controls enough width on the Fold cover screen and leave more of the image visible on the inner screen.
- Use one typed settings model for the selected recipe and any per-image adjustments. Keep the controls scrollable so that white balance, exposure compensation, and tone can be added without changing the export flow.

## 3. Add camera-rendered Preview

- **Preview** renders the current settings on the camera and shows the result in a smaller pop-up over the viewer. Keep the output temporarily in the app cache and decode a bitmap sized to the pop-up. Previewing alone leaves the gallery and saved per-image edit intact.
- **Save** reuses the full-resolution preview JPEG when it matches the same RAF and settings. If the selection changes or there is no matching render, Save requests a fresh conversion. Serialize camera jobs and clean up temporary files when the preview is replaced or the editor closes.
- Keep the selection available if the camera is unplugged or conversion fails so the user can reconnect and retry.

## 4. Save and reopen an edit

- Save a new full-resolution JPEG beside the RAF with a collision-safe name. Record a versioned per-RAF profile on the phone containing the applied settings, the recipe name and slot when applicable, and the exported JPEG name. Publish the profile after the JPEG saves successfully.
- Keep the source RAF byte-for-byte intact so its original capture and sync identity are preserved. Reopening the editor loads the last saved settings from the profile. Fujifilm X RAW Studio likewise saves conversion profiles alongside the RAW files. [X RAW Studio workflow](https://www.fujifilm-x.com/global/stories/fujifilm-x-raw-studio-features-users-guide/)

## Hardware verification

- On the X-T30 II, confirm that the app lists populated bank names and values correctly and that two recipes with the same base Film Simulation but different settings render differently.
- Compare the bank names, settings, and active shooting configuration before and after discovery, Preview, Save, cancellation, and reconnect. Check the RAF’s digest before and after export.
- On the Fold cover and inner displays, verify drawer dismissal, the preview pop-up, Save with and without previewing, and the saved profile reopening correctly. Confirm the full-resolution JPEG is visible in Gallery and repeated saves use distinct filenames.
