package com.eddboy.photorawsync

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

@OptIn(UnstableApi::class)
class VideoViewerActivity : AppCompatActivity() {
    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
    private var videoUri: Uri? = null
    private var playbackPosition = 0L
    private var playWhenReady = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_video_viewer)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.video_root)) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        playerView = findViewById(R.id.video_player)
        findViewById<View>(R.id.video_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.video_name).text = intent.getStringExtra(TITLE)
        videoUri = intent.data?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
        if (videoUri == null) {
            finish()
            return
        }
        playbackPosition = savedInstanceState?.getLong(POSITION) ?: 0L
        playWhenReady = savedInstanceState?.getBoolean(PLAYING, true) ?: true
    }

    override fun onStart() {
        super.onStart()
        val uri = videoUri ?: return
        val message = findViewById<TextView>(R.id.video_error)
        message.isVisible = false

        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val playback = ExoPlayer.Builder(this, renderers).build()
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
            override fun onPlayerError(error: PlaybackException) {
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
        playback.setMediaItem(MediaItem.fromUri(uri), playbackPosition)
        playback.playWhenReady = playWhenReady
        playback.prepare()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(POSITION, player?.currentPosition ?: playbackPosition)
        outState.putBoolean(PLAYING, player?.playWhenReady ?: playWhenReady)
    }

    override fun onStop() {
        player?.let { playback ->
            playbackPosition = playback.currentPosition
            playWhenReady = playback.playWhenReady
            playerView.player = null
            playerView.keepScreenOn = false
            playback.release()
        }
        player = null
        super.onStop()
    }

    companion object {
        private const val TITLE = "video_title"
        private const val POSITION = "video_position"
        private const val PLAYING = "video_play_when_ready"

        internal fun intent(context: Context, video: MediaDocument): Intent =
            Intent(context, VideoViewerActivity::class.java)
                .setData(video.uri)
                .putExtra(TITLE, video.name)
    }
}
