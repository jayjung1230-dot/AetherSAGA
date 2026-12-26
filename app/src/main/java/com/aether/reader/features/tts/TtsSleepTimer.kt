package com.aether.reader.features.tts

import android.os.Handler
import android.os.SystemClock

/**
 * Modular time-based Sleep Timer (15 / 30 / 45 / 60 min) for TTS Read Aloud.
 * Uses Android Handler with monotonic elapsedRealtime so clock changes cannot break countdowns.
 */
class TtsSleepTimer(
    private val handler: Handler,
    private val onTick: (remainingMinutes: Int) -> Unit,
    private val onExpired: () -> Unit
) {
    private var endElapsedMs: Long = 0L
    private var active: Boolean = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            val remMs = endElapsedMs - SystemClock.elapsedRealtime()
            if (remMs <= 0L) {
                cancel()
                onExpired()
            } else {
                val remMin = ((remMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                onTick(remMin)
                handler.postDelayed(this, 15_000L)
            }
        }
    }

    val isActive: Boolean get() = active

    fun remainingMinutes(): Int {
        if (!active) return 0
        val remMs = endElapsedMs - SystemClock.elapsedRealtime()
        return if (remMs <= 0L) 0 else ((remMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    }

    fun start(minutes: Int) {
        cancel()
        if (minutes <= 0) return
        active = true
        endElapsedMs = SystemClock.elapsedRealtime() + minutes * 60_000L
        onTick(minutes)
        handler.postDelayed(tickRunnable, 15_000L)
    }

    fun cancel() {
        active = false
        endElapsedMs = 0L
        handler.removeCallbacks(tickRunnable)
        onTick(0)
    }

    companion object {
        val PRESET_MINUTES = intArrayOf(0, 15, 30, 45, 60)
    }
}
