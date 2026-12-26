package com.aether.reader.features.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/**
 * TextToSpeech controller with display hardware profile awareness.
 * - LCD/OLED tablets & phones: Allows speech reading directly via built-in speaker or any connected audio output.
 * - E-Ink devices: Requires Bluetooth audio or connected earphones/headset to prevent unintended loud playback.
 */
class TtsEngineController(
    private val ctx: Context,
    private val allowSpeaker: () -> Boolean = { false },
    private val onPageDone: () -> Unit
) {
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var isShutdown = false
    @Volatile var speaking = false
        private set
    @Volatile var isPaused = false
        private set
    private val pendingReadyCallbacks = ArrayList<() -> Unit>()
    private var pendingUtterance: Pair<String, String>? = null
    var currentSpeed: Float = 1.0f
        private set
    var currentPitch: Float = 1.0f
        private set
    @Volatile private var activePitchOverride: Float? = null
    var currentVoiceName: String = ""
        private set

    var onSentenceDone: ((String) -> Unit)? = null
    var onSentenceStart: ((String) -> Unit)? = null

    fun setSpeed(rate: Float) {
        currentSpeed = rate.coerceIn(0.5f, 2.0f)
        if (ready) {
            tts?.setSpeechRate(currentSpeed)
        }
    }

    fun setPitch(pitch: Float) {
        currentPitch = pitch.coerceIn(0.5f, 2.0f)
        if (ready) {
            tts?.setPitch(currentPitch)
        }
    }

    fun setDialogueMode(isDialogue: Boolean, targetPitch: Float) {
        val clamped = targetPitch.coerceIn(0.5f, 2.0f)
        activePitchOverride = if (isDialogue) clamped else null
        if (ready) {
            tts?.setPitch(activePitchOverride ?: clamped)
        }
    }

    fun setVoiceByName(voiceName: String) {
        currentVoiceName = voiceName
        if (ready && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            if (voiceName.isBlank()) {
                tts?.voice = tts?.defaultVoice
            } else {
                val found = tts?.voices?.find { it.name == voiceName }
                if (found != null) {
                    tts?.voice = found
                }
            }
        }
    }

    fun getAvailableVoices(): List<Voice> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            return tts?.voices?.filter {
                val loc = it.locale
                loc.language == "ko" || loc.language == "en" || loc == Locale.getDefault()
            }?.sortedBy { it.name } ?: emptyList()
        }
        return emptyList()
    }

    /**
     * Returns a compact, deduplicated list of offline-preferred voices for [language]
     * (removes `-local` / `-network` duplicates per speaker and restricts English to US/GB).
     */
    fun getCuratedVoices(language: String = "ko", maxCount: Int = 8): List<Voice> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return emptyList()
        val all = tts?.voices ?: return emptyList()
        val filtered = all.filter { v ->
            if (!v.locale.language.equals(language, ignoreCase = true)) return@filter false
            if (language.equals("en", ignoreCase = true)) {
                val c = v.locale.country.uppercase(Locale.ROOT)
                c == "US" || c == "GB" || c.isEmpty()
            } else {
                true
            }
        }
        // Deduplicate speakers that appear as both "-local" and "-network", preferring offline local voices
        val bySpeaker = LinkedHashMap<String, Voice>()
        for (v in filtered.sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenByDescending { it.quality }.thenBy { it.name })) {
            val key = v.name
                .removeSuffix("-local")
                .removeSuffix("-network")
                .lowercase(Locale.ROOT)
            if (!bySpeaker.containsKey(key)) {
                bySpeaker[key] = v
            }
        }
        val offlineOnly = bySpeaker.values.filter { !it.isNetworkConnectionRequired }
        val result = if (offlineOnly.isNotEmpty()) offlineOnly else bySpeaker.values.toList()
        return result.take(maxCount)
    }

    fun formatFriendlyVoiceLabel(v: Voice, index: Int): String {
        val parts = v.name.removeSuffix("-local").removeSuffix("-network").split("-")
        val code = parts.lastOrNull()?.takeIf { it.isNotBlank() } ?: v.name
        val netTag = if (v.isNetworkConnectionRequired) " · Online" else ""
        val langName = when (v.locale.language.lowercase(Locale.ROOT)) {
            "ko" -> "한국어"
            "ja" -> "日本語"
            "zh" -> if (v.locale.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")) "繁體中文" else "简体中文"
            "de" -> "Deutsch"
            "es" -> "Español"
            "fr" -> "Français"
            "it" -> "Italiano"
            "pt" -> "Português"
            "en" -> v.locale.country.uppercase(Locale.ROOT).ifBlank { "EN" }
            else -> v.locale.displayLanguage.ifBlank { v.locale.language.uppercase(Locale.ROOT) }
        }
        return "$langName #${index + 1} ($code$netTag)"
    }

    fun speakSample(text: String, voiceName: String? = null, pitch: Float? = null) {
        if (!isAudioOutputAvailable()) return
        ensureInitialized {
            pitch?.let { tts?.setPitch(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && !voiceName.isNullOrBlank()) {
                tts?.voices?.find { it.name == voiceName }?.let { tts?.voice = it }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sample_preview")
            } else {
                @Suppress("DEPRECATION")
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null)
            }
        }
    }

    fun ensureInitialized(onReady: () -> Unit = {}) {
        synchronized(this) {
            if (ready && tts != null) {
                // invoke outside lock below
            } else {
                isShutdown = false
                pendingReadyCallbacks.add(onReady)
                if (tts == null) {
                    tts = TextToSpeech(ctx.applicationContext) { st ->
                        val callbacksToRun: List<() -> Unit>
                        val queuedUtterance: Pair<String, String>?
                        synchronized(this) {
                            if (isShutdown || tts == null) {
                                ready = false
                                pendingReadyCallbacks.clear()
                                pendingUtterance = null
                                return@TextToSpeech
                            }
                            ready = st == TextToSpeech.SUCCESS
                            if (!ready) {
                                speaking = false
                                pendingReadyCallbacks.clear()
                                pendingUtterance = null
                                return@TextToSpeech
                            }
                            tts?.language = Locale.getDefault()
                            tts?.setSpeechRate(currentSpeed)
                            tts?.setPitch(currentPitch)
                            if (currentVoiceName.isNotBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                tts?.voices?.find { it.name == currentVoiceName }?.let { tts?.voice = it }
                            }
                            val attrs = AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                            tts?.setAudioAttributes(attrs)
                            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(id: String?) {
                                    if (id != null && id != "sample_preview") onSentenceStart?.invoke(id)
                                }
                                override fun onError(id: String?) {
                                    if (id != "sample_preview") speaking = false
                                }
                                override fun onDone(id: String?) {
                                    if (id == "sample_preview") return
                                    if (speaking) {
                                        if (id != null && id != "page" && onSentenceDone != null) {
                                            onSentenceDone?.invoke(id)
                                        } else {
                                            onPageDone()
                                        }
                                    }
                                }
                            })
                            callbacksToRun = pendingReadyCallbacks.toList()
                            pendingReadyCallbacks.clear()
                            queuedUtterance = if (speaking) pendingUtterance else null
                            pendingUtterance = null
                        }
                        callbacksToRun.forEach { it() }
                        if (queuedUtterance != null && speaking) {
                            applyConfiguredVoiceAndPitch()
                            tts?.speak(queuedUtterance.first, TextToSpeech.QUEUE_FLUSH, null, queuedUtterance.second)
                        }
                    }
                }
                return
            }
        }
        onReady()
    }

    private fun applyConfiguredVoiceAndPitch() {
        tts?.setSpeechRate(currentSpeed)
        tts?.setPitch(activePitchOverride ?: currentPitch)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            if (currentVoiceName.isBlank()) {
                tts?.defaultVoice?.let { tts?.voice = it }
            } else {
                tts?.voices?.find { it.name == currentVoiceName }?.let { tts?.voice = it }
            }
        }
    }

    fun isBtAudioConnected(): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
    }

    fun isHeadsetConnected(): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    fun isAudioOutputAvailable(): Boolean {
        if (allowSpeaker()) return true
        return isBtAudioConnected() || isHeadsetConnected()
    }

    fun speakSentence(text: String, utteranceId: String): Boolean {
        if (!isAudioOutputAvailable()) return false
        speaking = true
        isPaused = false
        synchronized(this) {
            if (!ready || tts == null) {
                pendingUtterance = text to utteranceId
                ensureInitialized()
                return true
            }
        }
        applyConfiguredVoiceAndPitch()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        return true
    }

    fun speak(text: String): Boolean = speakSentence(text, "page")

    fun pause() {
        synchronized(this) {
            speaking = false
            isPaused = true
            pendingUtterance = null
        }
        tts?.stop()
    }

    fun stop() {
        synchronized(this) {
            speaking = false
            isPaused = false
            pendingUtterance = null
        }
        tts?.stop()
    }

    fun shutdown() {
        val engineToShutdown: TextToSpeech?
        synchronized(this) {
            isShutdown = true
            speaking = false
            isPaused = false
            ready = false
            pendingReadyCallbacks.clear()
            pendingUtterance = null
            engineToShutdown = tts
            tts = null
        }
        engineToShutdown?.shutdown()
    }
}
