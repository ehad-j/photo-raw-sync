package com.eddboy.photorawsync

import androidx.annotation.StringRes

internal enum class GalleryFilter(
    @get:StringRes val label: Int,
    @get:StringRes val emptyMessage: Int,
    private val matches: (GalleryItem) -> Boolean
) {
    ALL(R.string.gallery_filter_all, R.string.gallery_empty, { true }),
    PHOTOS(R.string.gallery_filter_photos, R.string.gallery_empty_photos, { !it.primary.isVideo }),
    VIDEOS(R.string.gallery_filter_videos, R.string.gallery_empty_videos, { it.primary.isVideo });

    fun applyTo(items: List<GalleryItem>): List<GalleryItem> = items.filter(matches)

    companion object {
        fun fromName(name: String?): GalleryFilter = entries.firstOrNull { it.name == name } ?: ALL
    }
}
