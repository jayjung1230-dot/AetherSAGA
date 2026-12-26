package com.aether.reader.features.tts

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.view.KeyEvent

/**
 * Zero-dependency native Android [MediaSession] controller for USB-C inline earphone remotes
 * and Bluetooth headset media buttons.
 *
 * - Single tap (HEADSETHOOK / PLAY_PAUSE): Play/Pause TTS (or start TTS when idle)
 * - Double tap (HEADSETHOOK) or MEDIA_NEXT: Next sentence (or next page when idle)
 * - Triple tap (HEADSETHOOK) or MEDIA_PREVIOUS: Previous sentence (or previous page when idle)
 */
class MediaButtonSessionHelper(
    context: Context,
    private val handler: Handler,
    private val onPlayPause: () -> Unit,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit
) {
    private var session: MediaSession? = null
    private var hookTapCount = 0
    private var lastHandledDownTime = -1L

    private val hookCommitRunnable = Runnable {
        val taps = hookTapCount
        hookTapCount = 0
        when {
            taps == 1 -> onPlayPause()
            taps == 2 -> onNext()
            taps >= 3 -> onPrevious()
        }
    }

    init {
        try {
            val ms = MediaSession(context.applicationContext, "AetherSAGA_TTS")
            @Suppress("DEPRECATION")
            ms.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            ms.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ev: KeyEvent? = if (Build.VERSION.SDK_INT >= 33) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    return if (ev != null) handleDirectKeyEvent(ev) else super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() { handler.post { this@MediaButtonSessionHelper.onPlay() } }
                override fun onPause() { handler.post { this@MediaButtonSessionHelper.onPause() } }
                override fun onStop() { handler.post { this@MediaButtonSessionHelper.onPause() } }
                override fun onSkipToNext() { handler.post { this@MediaButtonSessionHelper.onNext() } }
                override fun onSkipToPrevious() { handler.post { this@MediaButtonSessionHelper.onPrevious() } }
            }, handler)
            session = ms
            updatePlaybackState(isPlaying = false)
            ms.isActive = true
        } catch (_: Throwable) {
            session = null
        }
    }

    fun setActive(active: Boolean) {
        if (!active) {
            handler.removeCallbacks(hookCommitRunnable)
            hookTapCount = 0
        }
        try {
            session?.isActive = active
        } catch (_: Throwable) {}
    }

    fun updatePlaybackState(isPlaying: Boolean) {
        val ms = session ?: return
        try {
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_STOP
            val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            val pb = PlaybackState.Builder()
                .setActions(actions)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .build()
            ms.setPlaybackState(pb)
        } catch (_: Throwable) {}
    }

    /** Handles media button KeyEvents delivered either via MediaSession or foreground Activity. */
    fun handleDirectKeyEvent(ev: KeyEvent): Boolean {
        val code = ev.keyCode
        val isMediaKey = code == KeyEvent.KEYCODE_HEADSETHOOK ||
            code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            code == KeyEvent.KEYCODE_MEDIA_PLAY ||
            code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
            code == KeyEvent.KEYCODE_MEDIA_STOP ||
            code == KeyEvent.KEYCODE_MEDIA_NEXT ||
            code == KeyEvent.KEYCODE_MEDIA_PREVIOUS
        if (!isMediaKey) return false

        // Trigger on ACTION_UP (deduped by non-zero downTime; some BT AVRCP stacks emit downTime == 0L)
        if (ev.action != KeyEvent.ACTION_UP) return true
        if (ev.downTime > 0L && ev.downTime == lastHandledDownTime) return true
        if (ev.downTime > 0L) lastHandledDownTime = ev.downTime

        when (code) {
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                hookTapCount++
                handler.removeCallbacks(hookCommitRunnable)
                if (hookTapCount >= 3) {
                    handler.post(hookCommitRunnable)
                } else {
                    handler.postDelayed(hookCommitRunnable, 340L)
                }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> handler.post { onPlay() }
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP -> handler.post { onPause() }
            KeyEvent.KEYCODE_MEDIA_NEXT -> handler.post { onNext() }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> handler.post { onPrevious() }
        }
        return true
    }

    fun release() {
        handler.removeCallbacks(hookCommitRunnable)
        hookTapCount = 0
        try {
            session?.isActive = false
            session?.setCallback(null)
            session?.release()
        } catch (_: Throwable) {}
        session = null
    }
}
