package com.eddboy.photorawsync

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal class GalleryRatings(context: Context) {
    private val resolver = context.contentResolver
    private val database = GalleryRatingStore(context)
    private val fingerprints = ImportHistory(context)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + disk)
    private val hashing = Mutex()
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    suspend fun applyTo(folder: Uri, items: List<GalleryItem>): List<GalleryItem> = withContext(disk) {
        val recordsByUri = database.read(folder).groupBy(RatedDocument::uri)
        val singlesByRating = mutableMapOf<Long, MutableList<GalleryItem>>()
        val rated = items.map { item ->
            val records = item.files.mapNotNull { file ->
                recordsByUri[file.uri.toString()]?.firstOrNull { it.matches(file) }
            }
            val saved = records.cullingState()
            val physicalFolder = item.files.firstOrNull { it.galleryFolder != GalleryFolder.ACTIVE }?.galleryFolder
            val state = saved.inFolder(physicalFolder ?: saved.folder)
            val display = if (item.cullingState == state) item else item.withCulling(state)
            if (state.folder != GalleryFolder.ACTIVE && item.rawAlternative == null) {
                records.singleOrNull()?.let { record ->
                    singlesByRating.getOrPut(record.ratingId) { mutableListOf() }.add(display)
                }
            }
            display
        }

        // A provider can complete only one side of a pair. Match its saved identity across folders.
        val partners = mutableMapOf<Uri, MediaDocument>()
        for (group in singlesByRating.values) {
            if (group.size != 2) continue
            val jpeg = group.singleOrNull { it.primary.isJpeg } ?: continue
            val raw = group.singleOrNull { it.primary.isRaw } ?: continue
            if (jpeg.cullingFolder == raw.cullingFolder && jpeg.primary.galleryFolder != raw.primary.galleryFolder) {
                partners[jpeg.primary.uri] = raw.primary
            }
        }
        if (partners.isEmpty()) return@withContext rated

        val pairedRaw = partners.values.mapTo(mutableSetOf(), MediaDocument::uri)
        rated.filterNot { it.primary.uri in pairedRaw }
            .map { item ->
                partners[item.primary.uri]?.let { item.copy(rawAlternative = it) } ?: item
            }.sortedWith(galleryOrder)
    }

    fun toggleRating(folder: Uri, item: GalleryItem, stars: Int): Deferred<CullingState> =
        update(folder, item) { state -> state.copy(stars = stars.takeUnless { it == state.stars }) }

    fun setCullingFolder(folder: Uri, item: GalleryItem, target: GalleryFolder): Deferred<CullingState> =
        update(folder, item) { it.inFolder(target) }

    private fun update(
        folder: Uri,
        item: GalleryItem,
        transform: (CullingState) -> CullingState
    ): Deferred<CullingState> = scope.async {
        val saved = database.update(folder, item.files, transform)
        revision.update { it + 1 }
        if (saved.any { it.digest == null }) {
            scope.launch(Dispatchers.IO) {
                try {
                    hashing.withLock {
                        val current = withContext(disk) { database.read(folder) }
                        for (file in item.files) {
                            val record = current.firstOrNull { it.matches(file) }
                            if (record != null && record.digest == null) rememberDigest(folder, record, file)
                        }
                    }
                } catch (_: SQLiteException) {
                    // The decision is saved. Indexing can retry when this folder opens again.
                }
            }
        }
        saved.firstOrNull()?.state ?: CullingState()
    }

    /** Save the aliases and fingerprints before any provider URIs can change. */
    suspend fun prepareMove(folder: Uri, item: GalleryItem, target: GalleryFolder): CullingState = withContext(Dispatchers.IO) {
        hashing.withLock {
            val records = withContext(disk) {
                database.update(folder, item.files) { it.inFolder(target) }
            }
            for (record in records.filter { it.digest == null }) {
                val file = item.files.first { record.matches(it) }
                val digest = verifiedFingerprint(folder, file)
                withContext(disk) { database.rememberDigest(folder, record, digest) }
            }
            records.first().state
        }
    }

    suspend fun knownFingerprints(folder: Uri, files: List<MediaDocument>): Map<Uri, String> = withContext(disk) {
        val records = database.read(folder).groupBy(RatedDocument::uri)
        files.mapNotNull { file ->
            records[file.uri.toString()]?.firstOrNull { it.matches(file) && it.digest != null }
                ?.digest?.let { file.uri to it }
        }.toMap()
    }

    suspend fun forgetDeleted(folder: Uri, file: MediaDocument) = withContext(disk) {
        database.forgetDeleted(folder, file)
        revision.update { it + 1 }
    }

    suspend fun relocate(folder: Uri, previous: List<MediaDocument>, current: MediaDocument) = withContext(disk) {
        database.relocate(folder, previous, current)
    }

    suspend fun replaceDocuments(
        folder: Uri,
        previous: List<MediaDocument>,
        updated: Map<MediaDocument, String>
    ) = withContext(disk) {
        if (database.replaceDocuments(folder, previous, updated)) revision.update { it + 1 }
    }

    /** Reconcile saved culling decisions and unmatched candidates with a matching byte count. */
    suspend fun reconcile(folder: Uri, items: List<GalleryItem>) = withContext(Dispatchers.IO) {
        hashing.withLock {
            val files = items.flatMap(GalleryItem::files)
            val byUri = files.associateBy { it.uri.toString() }
            val records = withContext(disk) { database.read(folder) }
            val (present, missing) = records.partition { record -> byUri[record.uri]?.let(record::matches) == true }
            val known = present.mapTo(mutableSetOf(), RatedDocument::uri)
            val candidatesBySize = files.filter { it.uri.toString() !in known }.groupBy(MediaDocument::size)
            val renamed = missing.filter { it.digest != null }.groupBy(RatedDocument::size).flatMap { (size, old) ->
                val candidates = candidatesBySize[size].orEmpty().groupBy { fingerprint(folder, it) }
                old.groupBy(RatedDocument::digest).mapNotNull { (digest, originals) ->
                    val candidate = candidates[digest]?.singleOrNull() ?: return@mapNotNull null
                    val record = originals.singleOrNull() ?: return@mapNotNull null
                    record to candidate
                }
            }
            if (renamed.isNotEmpty()) {
                withContext(disk) {
                    if (database.attach(folder, renamed, renamed = true)) revision.update { it + 1 }
                }
            }

            val current = withContext(disk) { database.read(folder) }
            val currentByUri = current.groupBy(RatedDocument::uri)
            val partners = items.mapNotNull { item ->
                val pair = item.rawAlternative ?: return@mapNotNull null
                val jpegRating = currentByUri[item.primary.uri.toString()]?.firstOrNull { it.matches(item.primary) }
                val rawRating = currentByUri[pair.uri.toString()]?.firstOrNull { it.matches(pair) }
                when {
                    jpegRating != null && rawRating == null -> jpegRating to pair
                    rawRating != null && jpegRating == null -> rawRating to item.primary
                    else -> null
                }
            }
            if (partners.isNotEmpty()) {
                withContext(disk) {
                    if (database.attach(folder, partners, renamed = false)) revision.update { it + 1 }
                }
            }
            val needsDigest = withContext(disk) { database.read(folder) }.filter { it.digest == null }
            for (record in needsDigest) {
                val file = byUri[record.uri]?.takeIf(record::matches) ?: continue
                rememberDigest(folder, record, file)
            }
        }
    }

    private suspend fun rememberDigest(folder: Uri, record: RatedDocument, file: MediaDocument) {
        val digest = fingerprint(folder, file) ?: return
        withContext(disk) { database.rememberDigest(folder, record, digest) }
    }

    private suspend fun fingerprint(folder: Uri, file: MediaDocument): String? = try {
        verifiedFingerprint(folder, file)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private suspend fun verifiedFingerprint(folder: Uri, file: MediaDocument): String {
        val destination = folder.toString()
        val cached = try {
            fingerprints.fingerprint(destination, file)
        } catch (_: SQLiteException) {
            null
        }
        if (cached != null) return cached
        val digest = fingerprintMedia(resolver, file)
        try {
            fingerprints.rememberFingerprint(destination, file, digest)
        } catch (_: SQLiteException) {
            // The rating store can still keep the verified digest for this move.
        }
        return digest
    }

    companion object {
        @Volatile private var instance: GalleryRatings? = null

        fun get(context: Context): GalleryRatings = instance ?: synchronized(this) {
            instance ?: GalleryRatings(context.applicationContext).also { instance = it }
        }
    }
}
