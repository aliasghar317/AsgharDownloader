package com.asghar.downloader

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ProgressBar
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.asghar.downloader.utils.DownloadStore

/**
 * Premium in-app video player built on Media3/ExoPlayer, replacing the
 * previous plain VideoView + MediaController. ExoPlayer also fixes the
 * back-button bug the old player had: VideoView's MediaController overlay
 * could swallow the system back gesture/button, so users had to tap the
 * on-screen close ("cut") icon instead. PlayerView's controls never
 * intercept back, and an explicit OnBackPressedCallback here guarantees
 * the hardware/gesture back action always closes the player and saves
 * playback position first.
 */
@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var bufferingSpinner: ProgressBar
    private val handler = Handler(Looper.getMainLooper())
    private var taskId: String? = null

    private val progressSaver = object : Runnable {
        override fun run() {
            savePlayback()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_video_player)

        playerView = findViewById(R.id.playerView)
        bufferingSpinner = findViewById(R.id.bufferingSpinner)
        taskId = intent.getStringExtra("TASK_ID")
        val raw = intent.getStringExtra("URI") ?: run { finish(); return }
        // DownloadsAdapter passes a plain absolute file path (e.g.
        // "/storage/emulated/0/.../video.mp4"), not a "file://" URI.
        // Uri.parse() on a bare path produces a relative-looking Uri with
        // no scheme, which some ExoPlayer data sources reject; normalize
        // it to a proper file:// Uri when it has no scheme already.
        val videoUri = if (raw.contains("://")) Uri.parse(raw) else Uri.fromFile(java.io.File(raw))

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finishAndSave() }

        // Explicit back handling: this is the actual fix for the old
        // "back button doesn't close the player" bug. PlayerView's own
        // control overlay does not consume the back action, so without
        // this callback the system would just fall through to default
        // behavior (which worked inconsistently with the old
        // VideoView/MediaController pairing on some devices/gestures).
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { finishAndSave() }
        })

        val exoPlayer = ExoPlayer.Builder(this).build()
        player = exoPlayer
        playerView.player = exoPlayer

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                bufferingSpinner.visibility =
                    if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_ENDED) {
                    taskId?.let { id ->
                        DownloadStore.get(this@VideoPlayerActivity, id)?.let { task ->
                            val dur = exoPlayer.duration.takeIf { it > 0 } ?: task.durationMs
                            DownloadStore.upsert(
                                this@VideoPlayerActivity,
                                task.copy(watchedPercent = 100, playbackPositionMs = dur, durationMs = dur)
                            )
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                bufferingSpinner.visibility = View.GONE
            }
        })

        exoPlayer.setMediaItem(MediaItem.fromUri(videoUri))
        val task = taskId?.let { id -> DownloadStore.get(this, id) }
        if (task != null && task.playbackPositionMs > 0 && task.playbackPositionMs < task.durationMs) {
            exoPlayer.seekTo(task.playbackPositionMs)
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        handler.removeCallbacks(progressSaver)
        handler.post(progressSaver)
    }

    private fun finishAndSave() {
        savePlayback()
        finish()
    }

    override fun onPause() {
        savePlayback()
        player?.pause()
        handler.removeCallbacks(progressSaver)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(progressSaver)
        handler.post(progressSaver)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun savePlayback() {
        val id = taskId ?: return
        val exoPlayer = player ?: return
        val pos = exoPlayer.currentPosition
        val dur = exoPlayer.duration
        if (dur <= 0) return
        val percent = ((pos * 100L) / dur).toInt().coerceIn(0, 100)
        DownloadStore.get(this, id)?.let { task ->
            DownloadStore.upsert(this, task.copy(watchedPercent = percent, playbackPositionMs = pos, durationMs = dur))
        }
    }
}
