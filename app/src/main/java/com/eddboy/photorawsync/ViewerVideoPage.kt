package com.eddboy.photorawsync

import android.net.Uri
import android.util.Size
import android.view.View
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.view.isVisible
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView

internal data class VideoPlaybackState(
    val positionMs: Long = 0L,
    val playWhenReady: Boolean = true
)

@OptIn(UnstableApi::class)
internal class ViewerVideoPage(
    view: View,
    onTap: () -> Unit,
    private val onSizeChanged: () -> Unit
) : RecyclerView.ViewHolder(view) {
    var uri: Uri? = null

    private val playerView: PlayerView = view.requireViewById(R.id.video_player)
    private val message: TextView = view.requireViewById(R.id.video_error)
    private var player: ExoPlayer? = null
    private var frameRendered = false

    val loadedSize: Size?
        get() = if (frameRendered) player?.videoSize?.let { orientedSize(it.width, it.height) } else null

    init {
        playerView.setOnClickListener { onTap() }
    }

    fun start(state: VideoPlaybackState) {
        val source = requireNotNull(uri)
        val context = itemView.context
        message.isVisible = false

        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        val playback = ExoPlayer.Builder(context, renderers).build()
        player = playback
        playerView.player = playback
        playback.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )
        playback.setHandleAudioBecomingNoisy(true)
        playback.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                frameRendered = true
                onSizeChanged()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                onSizeChanged()
            }

            override fun onPlayerError(error: PlaybackException) {
                frameRendered = false
                onSizeChanged()
                val exceedsCapabilities = (error as? ExoPlaybackException)?.rendererFormatSupport ==
                    C.FORMAT_EXCEEDS_CAPABILITIES
                val unsupported = exceedsCapabilities ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                message.setText(
                    if (unsupported) R.string.viewer_video_unsupported else R.string.viewer_video_unavailable
                )
                message.isVisible = true
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playerView.keepScreenOn = isPlaying
            }
        })
        playback.setMediaItem(MediaItem.fromUri(source), state.positionMs)
        playback.playWhenReady = state.playWhenReady
        playback.prepare()
    }

    fun playbackState(): VideoPlaybackState? = player?.let {
        VideoPlaybackState(it.currentPosition, it.playWhenReady)
    }

    fun release() {
        frameRendered = false
        playerView.player = null
        playerView.keepScreenOn = false
        player?.release()
        player = null
        message.isVisible = false
    }
}
