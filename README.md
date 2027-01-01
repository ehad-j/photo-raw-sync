# PhotoRawSync

PhotoRawSync is an Android app for importing original photos and videos from a camera memory card to a folder on your phone. Use the built-in Gallery to review, rate, and cull imports. Sync remembers which files it has already copied, so you can delete unwanted copies and bring in new shots from the same card later.

## What it can do

- Detect SD cards and USB drives that Android mounts as removable storage. Select a card to open Android’s folder picker at its `DCIM` folder. PhotoRawSync remembers the folder you approve for that card.
- Scan the selected folder and its subfolders. Approve all of `DCIM` to import across camera folders, or select a single subfolder to limit the import. Manual folder selection works with any folder Android lets you open.
- Copy original files into a phone folder you choose. PhotoRawSync compares file contents to recognize repeat imports and adds a numbered suffix when different files share a filename.
- Review photos and videos with zoom, JPEG/RAW switching, **HQ** previews, and file information.
- Develop supported RAW files with a connected camera and save the result as a paired or standalone JPEG.
- Rate files from one to five stars, select favorites into `_selected`, or reject items into `_rejected`. Restore items from either view or permanently delete them from Rejected.
- Adapt the layout to the available window width. Folder controls stack on narrow screens and sit side by side on wider foldable and tablet screens.

## Supported files

PhotoRawSync copies files Android identifies as photos or videos. It also imports files with the extensions below when the storage provider reports a generic file type. Gallery previews and playback depend on the image and video formats your device can read.

- **Photos** — `.jpg`, `.jpeg`, `.heic`, `.heif`, and `.raf` RAW files
- **Videos** — `.mov` and `.mp4`

## Import and cull

1. Connect your card reader to your phone and select the card under **From SD card → Select device**. The first time, approve the folder in Android’s picker. To pick a source folder manually, tap **Choose a folder instead**.
2. Under **To phone**, choose or create a folder for your imports.
3. Tap **Sync** to import the originals.

Sync normally reads new files from the source once, calculates their fingerprints as it copies them, and verifies the temporary copies in the phone folder before publishing them. When the phone folder contains a possible duplicate, Sync checks file contents before writing a copy.

Sync automatically caches verified fingerprints for source files and for existing copies it checks in the phone folder, `_selected`, and `_rejected`. The first content check reads the file in full. Later syncs reuse the fingerprint while the document ID, size, and modification time match.
4. Open **Gallery** to review, rate, or reject photos and videos. Use **Rejected** to restore files or select them for permanent deletion.

### Gallery and viewer

- Use **All**, **Photos**, or **Videos** below the Gallery tab to choose what appears in the grid and viewer. With **All** selected, you can swipe between photos and videos.
- The Gallery shows square, center-cropped thumbnails with format labels such as **JPEG**, **RAW**, and **JPEG + RAW**. It keeps separate thumbnail sizes for compact and wide layouts. After Sync completes, it prepares both sizes for the first few rows in the background and reuses cached thumbnails on later visits. A single JPEG and RAW with the same filename before the extension share one tile, which uses the JPEG as its thumbnail. Ambiguous matches appear as separate tiles.
- Open a photo and use **JPEG | RAW** to switch versions when both are available. On compact screens, the switch sits beside the back arrow. Swipe to browse, pinch or double-tap to zoom, and drag to pan when zoomed. A single tap hides or restores the viewer controls and system bars. The controls stay hidden as you swipe.
- On unfolded and tablet-sized windows, the toolbar shows the active filename and its position in the open list. When the list has multiple items, tap a filmstrip thumbnail or use the arrows to browse. Use the filmstrip button in the toolbar to show or hide the strip.
- The wide viewer shows stars and culling controls by default. Use **Show rating** or **Hide rating** in the three-dot menu to toggle those controls in either layout. Tap one to five stars to rate a photo or video, or tap the selected star again to clear the rating. JPEG and RAW variants share one rating. Rated items show a star badge in fullscreen and on their gallery tiles.
- Use **Rating** alongside **All**, **Photos**, or **Videos** to show all items, unrated items, or an exact star rating. Keep rating as you swipe through the open list or use the arrows beside the stars on compact screens. The Gallery applies the new ratings when you return.
- Tap the three-dot menu and choose **Open with** to pick an installed app that supports the selected file. Use **Share** for apps that import through Android’s share sheet.
- Tap **View info** in the viewer toolbar to open the bottom sheet for the active JPEG, RAW, or video. It shows the filename, format, file size, original dimensions, and the resolution the viewer has loaded. Camera body, lens, focal length, shutter speed, aperture, and ISO appear when readable EXIF data is available. The sheet shows the recorded date and time when available and the file’s modified time as a fallback.
- On a JPEG, tap the **Edit photo** pencil to adjust the picture. On narrow screens, look just below the toolbar. Rotate 90°, crop with the Original, 1:1, 4:3, or 16:9 ratios, flip, and straighten up to ±45°. The **Light** panel offers exposure, contrast, highlights, and shadows; the **Color** panel offers warmth, tint, and saturation, and the preview follows each slider as you drag it. Each completed slider drag or keyboard adjustment is one step for **Undo**. **Reset** restores the original. Hold **Compare** to see the original while you press it. With keyboard or accessibility controls, activate **Compare** to toggle views. After an edit, tap **Save** to replace the phone JPEG at its current filename and folder while keeping its rating, culling status, and RAW pairing. **Save as copy** exports a full-resolution JPEG to the main Gallery as a new unrated item, including from Selected or Rejected. Both save actions return you to the same viewer page. **Cancel** discards the draft.
- Tap **HQ** in the top right to load a JPEG at full resolution or an embedded RAF preview at its original size. HQ keeps your zoom and turns off when you change photos. Other RAW previews depend on Android and the storage provider.
- Video tiles show a play icon and a file format label. Tap a tile to watch the video with playback and seeking controls. Playback depends on the device’s supported codecs.

### Develop RAW with a camera

Camera-assisted development currently supports X-T30 II RAF files over USB.

1. Connect the camera to your phone with a USB data cable in **USB RAW CONV./BACKUP RESTORE** mode. Open a RAF or JPEG/RAW pair in the Gallery, then choose **Develop RAW with camera** from the three-dot menu. Allow USB access when Android asks.
2. The editor fills **Film Simulation** and the other adjustments from the RAW. **Custom camera profile** lists C1–C7 and selects a saved profile if exactly one named profile matches the as-shot settings. Otherwise, the field stays blank. Pick a profile to apply its recipe, change **Film Simulation** independently, or use **Reset to As Shot** to restore the original settings. Reopening an edited RAF restores your saved adjustments.
3. Tap **Preview** to see the camera-rendered JPEG fullscreen. Pinch to zoom, or tap **HQ** when available to load the preview at its native size.
4. Tap **Save** to store the development settings in the RAF and replace its paired JPEG. If the RAF has no JPEG and the pairing is unambiguous, the app creates one. The **JPEG | RAW** toggle shows the developed JPEG and the original RAW capture preview. **Save as copy** exports a separate JPEG and keeps the existing pair intact.

### Select, reject, and delete

- Tap **Select** to move a photo into `_selected`, or tap **Reject** to move an item into `_rejected`. If those controls are hidden, choose **Show rating** from the viewer’s three-dot menu. The viewer advances to the next available item while the move finishes. JPEG/RAW pairs move together and keep their rating.
- Tap **Selected** or **Rejected** in the Gallery filter bar to browse the corresponding folder. Tap **Unrated** to see photos and videos you have not rated or filed into `_selected` or `_rejected`. Tap **Undo** after a move, or open an item from its filtered view and choose **Restore to Gallery**. The viewer shows another item in that view while the restore finishes. When there are no more items to review, it returns to Gallery after restoring the photo.
- Rejected items have a red badge on their thumbnails. Use the filters to narrow the Rejected gallery before deleting.
- Tap **Delete all** at the bottom of **Rejected** to delete the moved items shown. The button reads **Delete all shown** when a filter is active. To delete specific items, touch and hold a thumbnail, select any others, then tap **Delete** in the bottom bar. Review the confirmation’s item and file counts before choosing **Delete permanently**. A paired JPEG and RAW count as one item and two files.

### Deleted files

**Skip deleted files** is on by default. PhotoRawSync keeps import history for each destination folder and skips previously imported files you’ve deleted. It also records copies you delete through Rejected.

Turn **Skip deleted files** off to restore missing copies on subsequent syncs. For a one-time reset, tap **Settings → Clear deleted history** and confirm. Files in `_selected` and `_rejected` count as existing copies with either setting.

## Run from source

Open the project in Android Studio, let Gradle sync, and run the `app` configuration on a device or emulator running Android 10 (API 29) or newer. The project compiles against Android SDK 37.

To build a debug APK and run the checks from the project directory, use the Gradle wrapper.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

On Windows, use `.\gradlew.bat` with the same tasks.

### GitHub Actions APK builds

The [Build APK](.github/workflows/build-apk.yml) workflow builds APKs automatically when a pull request is merged into `main`, and can be triggered manually from the GitHub **Actions** tab (`workflow_dispatch`).

- Every run builds `PhotoRawSync-debug.apk` (unless you select `release` manually) and uploads it as the `photorawsync-debug-apk` workflow artifact.
- To also build a signed `PhotoRawSync-release.apk` (`photorawsync-release-apk`), add these repository secrets in GitHub (**Settings → Secrets and variables → Actions**):
  - `SIGNING_KEYSTORE_BASE64` — Base64-encoded `.jks`/`.keystore` file
  - `SIGNING_KEYSTORE_PASSWORD` — Keystore password
  - `SIGNING_KEY_ALIAS` — Signing key alias
  - `SIGNING_KEY_PASSWORD` — Key password

