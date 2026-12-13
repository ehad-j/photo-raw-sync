package com.eddboy.photorawsync

import android.content.ClipData
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

private const val OCTET_STREAM = "application/octet-stream"

/** ACTION_SEND: the recipient reads the file from Storage Access Framework itself. */
private fun shareIntentFor(media: MediaDocument): Intent =
    Intent(Intent.ACTION_SEND).apply {
        type = media.mime.ifBlank { OCTET_STREAM }
        clipData = ClipData.newRawUri(media.name, media.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        putExtra(Intent.EXTRA_STREAM, media.uri)
    }

/** ACTION_VIEW: any app registered for this kind of file can take the file. */
private fun viewIntentFor(media: MediaDocument): Intent =
    Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(media.uri, media.mime.ifBlank { OCTET_STREAM })
        clipData = ClipData.newRawUri(media.name, media.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

/** Viewer menu actions in display order. [enabledFor] filters them for the selected file. */
internal enum class ViewerAction(
    @get:StringRes val label: Int,
    @get:DrawableRes val icon: Int,
    /** Shown when no other app on the device carries out the action. */
    @get:StringRes val unavailable: Int,
    private val intentFor: (MediaDocument) -> Intent,
    private val appliesTo: (MediaDocument) -> Boolean
) {
    SHARE(
        R.string.viewer_menu_share,
        R.drawable.ic_share,
        R.string.viewer_menu_share_unavailable,
        { media -> shareIntentFor(media) },
        { true }
    ),
    OPEN_WITH(
        R.string.viewer_menu_open_with,
        R.drawable.ic_open_in,
        R.string.viewer_menu_open_unavailable,
        { media -> viewIntentFor(media) },
        { true }
    );

    fun intent(media: MediaDocument): Intent =
        Intent.createChooser(intentFor(media), null).apply {
            if (this@ViewerAction == OPEN_WITH) {
                putExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, false)
            }
        }

    companion object {
        /** The options the menu offers for one file, in declaration order. */
        fun enabledFor(media: MediaDocument): List<ViewerAction> =
            entries.filter { it.appliesTo(media) }
    }
}
