# PhotoRawSync agent guide

## Project context

PhotoRawSync is a single-module Android app that copies original photos and videos from a camera card or an approved source folder into a phone folder. Sync runs when the user taps **Sync**. The built-in **Gallery** tab shows photos from the selected destination. Deletion currently happens in Android Files or another gallery app. In-app ratings are planned. See [README.md](README.md) for the user-facing workflow.

The app uses Kotlin, Android Views and XML, AppCompat, Material 3, and coroutines. The module is `:app` and the package is `com.eddboy.photorawsync`. [app/build.gradle.kts](app/build.gradle.kts) defines Android 10 as the minimum (`minSdk 29`) and currently compiles against and targets SDK 37. Dependencies are in [gradle/libs.versions.toml](gradle/libs.versions.toml).

## Code map

Production Kotlin files are under `app/src/main/java/com/eddboy/photorawsync/`.

- `MainActivity.kt` hosts the Sync and Gallery tabs, launches Android folder pickers, and refreshes the device list when storage changes.
- `SyncViewModel.kt` owns screen state and runs sync and history operations on the IO dispatcher. It stores folder selections, source mode, and the **Skip deleted files** preference in `folders`.
- `CameraCards.kt` lists mounted removable storage, creates the device folder picker intent, and stores approved folders per card in `camera_cards`.
- `MediaImporter.kt` scans source trees, copies media, checks for duplicates, and recovers interrupted imports. `FolderDocuments.kt` holds shared Storage Access Framework queries and media filtering.
- `GalleryFragment.kt` shows a width-adaptive photo grid for the selected phone folder. `GalleryImages.kt` lists the folder's direct child photos and decodes previews off the main thread. `GalleryPhoto.kt` groups unique JPEG and RAW files with the same case-insensitive filename stem for the grid and viewer. `RafPreview.kt` reads the embedded JPEG range from seekable RAF files for the viewer, with Android's preview APIs as the fallback.
- `ImageViewerActivity.kt` opens the selected photo in a ViewPager2 and lets the user switch between the JPEG and RAW versions of a pair. HQ is scoped to the selected page and decodes the original JPEG or embedded RAF preview at its native dimensions. `ZoomablePhotoView.kt` handles zoom and pan and hands horizontal swipes to the pager when the image reaches its edge.
- `ImportHistory.kt` manages the SQLite copy journal in `import_history.db`.
- `SyncSettingsDialog.kt` contains the deleted-files switch and history-clear confirmation. The home and Settings layouts are in `app/src/main/res/layout/`.

## Storage and sync behavior

- Keep using the Storage Access Framework and persisted tree URI grants. The source needs read access and the destination needs read and write access. A manual source, a phone folder, and a remembered device folder can share the same grant, so check all references before releasing it.
- Device mode lists volumes Android reports as mounted removable storage, including read-only cards. It opens at `DCIM` and accepts that folder or a descendant on the selected card. Manual mode accepts any approved source tree. Treat camera subfolder names as arbitrary and scan recursively.
- The importer accepts image and video MIME types and falls back to the extensions listed in `FolderDocuments.kt`. Importing a format is a byte-copy operation and is separate from viewing it.
- Imported files go directly into the chosen destination folder. SHA-256 content digests identify repeat imports per destination tree URI. Different files can have the same name, so preserve the numeric suffix behavior for collisions.
- **Skip deleted files** is on by default. A completed import stays in history even after the phone copy is removed. With the switch off, sync compares current destination contents so it can restore missing files while skipping copies already present.
- **Clear deleted history** clears deletion suppression across destinations while retaining the copy journal. Later syncs recheck affected files and resume tracking when a copy is found or restored. Sync and history clearing share a mutex.
- Preserve the staged-write sequence. The importer records the temporary file, copies and verifies it, marks it ready, publishes it under its final name, then finishes the journal entry. Retry logic reconciles interrupted stages. The current schema is version 3 and has migrations from versions 1 and 2.

## Layout and verification

The home screen adapts to available window width. Folder cards stack on narrow screens and sit side by side at 600 dp and above. The wide-screen overrides are in `app/src/main/res/values-w600dp/sync_layout.xml`. Each card sizes to its own contents. The Z Fold 6 cover and inner emulator profiles have been used to verify both layouts, including resizing while Settings is open.

Run the Gradle wrapper from the project root. Use `.\gradlew.bat` on Windows. The daemon JVM is pinned to Java 25 in `gradle/gradle-daemon-jvm.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

- `CameraCardsTest` covers mounted-card filtering, initial picker location, and reuse of a persisted approval.
- `MediaImporterTest` covers deletion tracking, restoring missing media, duplicate and filename handling, migration of the import journal, and filtering active destination photos for Gallery. These tests run on the host with Robolectric at API 29.
- A virtual SD card can exercise detection, the Android picker, and saved grants on an emulator. Use a physical phone and reader to verify hardware compatibility.

## Planned culling features

Star ratings are planned. The viewer decodes JPEGs, reads embedded RAF previews directly, and uses Android previews for other supported RAW files. Test preview resolution with real samples for zoomed focus checks. Full-resolution RAW rendering would use a dedicated decoder and needs camera and format coverage testing. Use a stable photo identity for ratings so that renaming a file preserves its rating.
