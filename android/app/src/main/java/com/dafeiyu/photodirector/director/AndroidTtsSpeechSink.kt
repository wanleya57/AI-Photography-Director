package com.dafeiyu.photodirector.director

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Android system TextToSpeech adapter for Chinese voice cues and countdown prompts.
 *
 * - Uses QUEUE_ADD on speak() and explicit stop() only on flush(), so consecutive NONE frames
 *   with flushSpeechQueue=false never truncate an in-flight corrective prompt.
 * - Universal fallback: on ROMs without any installed Chinese TTS engine (status=-1 / missing
 *   language data), falls back to subtle ToneGenerator beeps for countdown / stop / capture cues
 *   while NEVER invoking [onStarted], so GuidanceTrialRecorder.utteranceStartsCsv() stays honest.
 */
class AndroidTtsSpeechSink(
    context: Context,
    private val onAvailabilityChanged: (available: Boolean, detail: String) -> Unit = { _, _ -> },
) : SpeechSink {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val startCallbacks = ConcurrentHashMap<String, (Long) -> Unit>()
    @Volatile private var ready = false
    @Volatile private var shutdownCalled = false
    private var tts: TextToSpeech? = null
    private var toneGenerator: ToneGenerator? = null

    init {
        val appCtx = context.applicationContext
        tts = TextToSpeech(appCtx) { status ->
            if (shutdownCalled) return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                ready = false
                ensureToneFallback()
                mainHandler.post {
                    onAvailabilityChanged(false, "系统无 TTS 引擎(status=$status)，已启用提示音+字幕兜底")
                }
                return@TextToSpeech
            }
            val engine = tts ?: return@TextToSpeech
            val langResult = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
            val langOk = langResult != TextToSpeech.LANG_MISSING_DATA &&
                langResult != TextToSpeech.LANG_NOT_SUPPORTED
            if (!langOk) {
                ready = false
                ensureToneFallback()
                mainHandler.post {
                    onAvailabilityChanged(false, "缺少中文 TTS 语音包(code=$langResult)，已启用提示音+字幕兜底")
                }
                return@TextToSpeech
            }
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId == null) return
                    val startedNs = SystemClock.elapsedRealtimeNanos()
                    val cb = startCallbacks.remove(utteranceId) ?: return
                    mainHandler.post { cb(startedNs) }
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null) startCallbacks.remove(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId != null) startCallbacks.remove(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) startCallbacks.remove(utteranceId)
                }
            })
            ready = true
            mainHandler.post { onAvailabilityChanged(true, "中文 TTS 就绪") }
        }
    }

    override fun flush() {
        startCallbacks.clear()
        runCatching { tts?.stop() }
        runCatching { toneGenerator?.stopTone() }
    }

    override fun speak(text: String, utteranceId: String, onStarted: (startedAtNs: Long) -> Unit) {
        if (shutdownCalled || text.isBlank()) return
        if (!ready) {
            playFallbackTone(text)
            return
        }
        startCallbacks[utteranceId] = onStarted
        val code = runCatching {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId) ?: TextToSpeech.ERROR
        }.getOrDefault(TextToSpeech.ERROR)
        if (code != TextToSpeech.SUCCESS) {
            startCallbacks.remove(utteranceId)
        }
    }

    override fun shutdown() {
        if (shutdownCalled) return
        shutdownCalled = true
        ready = false
        startCallbacks.clear()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        synchronized(this) {
            runCatching { toneGenerator?.release() }
            toneGenerator = null
        }
    }

    private fun ensureToneFallback() {
        synchronized(this) {
            if (shutdownCalled || toneGenerator != null) return
            toneGenerator = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }.getOrNull()
        }
    }

    private fun playFallbackTone(text: String) {
        val tg = synchronized(this) { toneGenerator } ?: return
        val (tone, durationMs) = when (text) {
            "三", "二", "一" -> ToneGenerator.TONE_PROP_BEEP to 120
            "停住，保持不动" -> ToneGenerator.TONE_PROP_BEEP2 to 160
            "拍好了" -> ToneGenerator.TONE_PROP_ACK to 200
            else -> return
        }
        runCatching { tg.startTone(tone, durationMs) }
    }
}
