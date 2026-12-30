package com.eddboy.photorawsync

import android.content.Context
import android.net.Uri

internal enum class RatingFilter(val stars: Int? = null) {
    ALL, UNRATED, ONE(1), TWO(2), THREE(3), FOUR(4), FIVE(5);

    fun label(context: Context): String = when (this) {
        ALL -> context.getString(R.string.gallery_filter_all)
        UNRATED -> context.getString(R.string.rating_unrated)
        else -> ratingDescription(context, requireNotNull(stars))
    }

    companion object {
        fun fromName(name: String?): RatingFilter = entries.firstOrNull { it.name == name } ?: ALL
    }
}

internal data class GallerySelection(
    val media: GalleryFilter = GalleryFilter.ALL,
    val rating: RatingFilter = RatingFilter.ALL,
    val folder: GalleryFolder = GalleryFolder.ACTIVE
) {
    val rejectedOnly: Boolean get() = folder == GalleryFolder.REJECTED

    /** Unreviewed media: no rating saved and not filed into the culling folders. */
    val unreviewedOnly: Boolean get() = rating == RatingFilter.UNRATED && folder == GalleryFolder.ACTIVE

    fun withFolder(folder: GalleryFolder): GallerySelection = copy(
        folder = folder,
        rating = if (folder != GalleryFolder.ACTIVE && rating == RatingFilter.UNRATED) RatingFilter.ALL else rating
    )

    fun applyTo(items: List<GalleryItem>, keepOpen: Uri? = null): List<GalleryItem> =
        items.filter {
            (it.cullingFolder == folder && media.matches(it) &&
                (rating == RatingFilter.ALL || it.rating == rating.stars)) ||
                (keepOpen != null && it.contains(keepOpen))
        }
}

internal fun ratingDescription(context: Context, stars: Int): String =
    context.resources.getQuantityString(R.plurals.rating_stars, stars, stars)
