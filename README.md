# PhotoRawSync

PhotoRawSync is an Android app for importing original photos and videos from a camera memory card to a folder on your phone. You can browse your imports in the built-in Gallery. The app remembers what it has imported, so you can delete unwanted copies from your phone and use the same card to bring in new shots later.

## What it can do

- Detect SD cards and USB drives that Android mounts as removable storage. Select a card to open Android’s folder picker at its `DCIM` folder. PhotoRawSync remembers the folder you approve for that card.
- Scan the selected folder and its subfolders. Approve all of `DCIM` to import across camera folders, or select a single subfolder to limit the import. Manual folder selection works with any folder Android lets you open.
- Copy original files into a phone folder you choose. PhotoRawSync compares file contents to recognize repeat imports and adds a numbered suffix when different files share a filename.
- Review photos and play synced videos in the built-in Gallery. The photo viewer supports JPEG and RAW switching, zoom, and **HQ** mode.
- Adapt the layout to the available window width. Folder controls stack on narrow screens and sit side by side on wider foldable and tablet screens.

## Supported files

PhotoRawSync imports files Android identifies as photos or videos. It also recognizes these extensions when the storage provider supplies a generic file type.

- **Photos** — `.jpg`, `.jpeg`, `.heic`, `.heif`, and `.raf` RAW files
- **Videos** — `.mov` and `.mp4`

## Import and cull

1. Connect your card reader to your phone and select the card under **From SD card → Select device**. The first time, approve the folder in Android’s picker. To pick a source folder manually, tap **Choose a folder instead**.
2. Under **To phone**, choose or create a folder for your imports.
3. Tap **Sync** to import the originals.
4. Open **Gallery** to review, rate, or reject photos and videos. Use **Rejected** to restore files or select them for permanent deletion.

### Gallery and viewer

- Use **All**, **Photos**, or **Videos** below the Gallery tab to choose what appears in the grid and viewer. With **All** selected, you can swipe between photos and videos.
- The Gallery shows square, center-cropped thumbnails with format labels such as **JPEG**, **RAW**, and **JPEG + RAW**. A single JPEG and RAW with the same filename before the extension share one tile, which uses the JPEG as its thumbnail. Ambiguous matches appear as separate tiles.
- Open a photo and use **JPEG | RAW** to switch versions when both are available. Swipe to browse, pinch or double-tap to zoom, and drag to pan when zoomed. A single tap hides or restores the viewer controls and system bars. The controls stay hidden as you swipe.
- Choose **Show rating** from the viewer’s three-dot menu to open the rating controls. Choose **Hide rating** to close them. Tap one to five stars to rate a photo or video, or tap the selected star again to clear the rating. JPEG and RAW variants share one rating. Rated items show a star badge in fullscreen and on their gallery tiles.
- Tap **Reject** below the stars to move an item into `_rejected` in the selected phone folder and advance. **Undo** moves it back. Rejected tiles have a red icon, and **Restore to Gallery** moves a rejected item back and clears its rejection. Sync recognizes copies in `_rejected`.
- In **Rejected**, tap **Delete all** at the bottom of the screen to delete the moved items shown by your current filters. With filters applied, the button says **Delete all shown**. To delete specific items, touch and hold a thumbnail, select any others, then tap **Delete**. A JPEG/RAW pair counts as one item. Review the item and file counts, then confirm **Delete permanently**. **Skip deleted files** governs whether sync can bring those files back.
- Use **Rating** alongside **All**, **Photos**, or **Videos** to show all items, unrated items, or an exact star rating. You can rate and keep browsing through the open list with the arrows beside the stars or by swiping. The gallery applies the new ratings when you return.
- Tap the three-dot menu and choose **Open with** to pick an installed app that supports the selected file. Use **Share** for apps that import through Android’s share sheet.
- Choose **View info** from the same menu to see the selected file’s format, available camera and exposure metadata, and its dimensions and loaded size. When available, the sheet shows the recorded date and time.
- Tap **HQ** in the top right to load a JPEG at full resolution or an embedded RAF preview at its original size. HQ keeps your zoom and turns off when you change photos. Other RAW previews depend on Android and the storage provider.
- Video tiles show a play icon and a file format label. Tap a tile to watch the video with playback and seeking controls. Playback depends on the device’s supported codecs.

### Deleted files

**Skip deleted files** is on by default. PhotoRawSync keeps import history for each destination folder, so a later sync skips previously imported files you’ve deleted from that folder.

Turn **Skip deleted files** off to restore missing copies on subsequent syncs. For a one-time reset, tap **Settings → Clear deleted history** and confirm. The next sync can restore missing files still on the card while skipping existing copies.

## Run from source

Open the project in Android Studio, let Gradle sync, and run the `app` configuration on a device or emulator running Android 10 (API 29) or newer. The project compiles against Android SDK 37.

To build a debug APK and run the checks from the project directory, use the Gradle wrapper.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

On Windows, use `.\gradlew.bat` with the same tasks.
