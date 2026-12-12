# PhotoRawSync

PhotoRawSync is an Android app for importing original photos and videos from a camera memory card to a folder on your phone. You can browse your imports in the built-in Gallery. The app remembers what it has imported, so you can delete unwanted copies from your phone and use the same card to bring in new shots later.

## What it can do

- Detect SD cards and USB drives that Android mounts as removable storage. Select a card to open Android’s folder picker at its `DCIM` folder. PhotoRawSync remembers the folder you approve for that card.
- Scan the selected folder and its subfolders. Approve all of `DCIM` to import across camera folders, or select a single subfolder to limit the import. Manual folder selection works with any folder Android lets you open.
- Copy original files into a phone folder you choose. PhotoRawSync compares file contents to recognize repeat imports and adds a numbered suffix when different files share a filename.
- Browse destination photos in a thumbnail grid, tap to open a photo full-screen, pinch or double-tap to zoom, and swipe between photos. A JPEG and RAW with the same filename stem share one tile. Switch between them in the viewer when both files are present. Tap **HQ** to view a JPEG or an embedded RAW preview at its original size. HQ turns off when you change photos.
- Adapt the layout to the available window width. Folder controls stack on narrow screens and sit side by side on wider foldable and tablet screens.

## Supported files

PhotoRawSync imports files Android identifies as photos or videos. It also recognizes these extensions when the storage provider supplies a generic file type.

- **Photos** — `.jpg`, `.jpeg`, `.heic`, `.heif`, and `.raf` RAW files
- **Videos** — `.mov` and `.mp4`

## Import and cull

1. Connect your card reader to your phone and select the card under **From SD card → Select device**. The first time, approve the folder in Android’s picker. To pick a source folder manually, tap **Choose a folder instead**.
2. Under **To phone**, choose or create a folder for your imports.
3. Tap **Sync** to import the originals.
4. Open **Gallery** to review the photos. Use Android Files or your gallery app to delete unwanted copies.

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
