package com.dafeiyu.photodirector.director

import android.content.Context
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
 * Uses QUEUE_ADD on speak() and explicit stop() only on flush(), so consecutive NONE frames
 * with flushSpeechQueue=false never truncate an in-flight corrective prompt.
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

    init {
        val appCtx = context.applicationContext
        tts = TextToSpeech(appCtx) { status ->
            if (shutdownCalled) return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                ready = false
                mainHandler.post { onAvailabilityChanged(false, "TTS 初始化失败(status=$status)") }
                return@TextToSpeech
            }
            val engine = tts ?: return@TextToSpeech
            val langResult = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
            val langOk = langResult != TextToSpeech.LANG_MISSING_DATA &&
                langResult != TextToSpeech.LANG_NOT_SUPPORTED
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
            ready = langOk
            val msg = if (langOk) "中文 TTS 就绪" else "中文 TTS 语音包不可用(code=$langResult)"
            mainHandler.post { onAvailabilityChanged(langOk, msg) }
        }
    }

    override fun flush() {
        startCallbacks.clear()
        runCatching { tts?.stop() }
    }

    override fun speak(text: String, utteranceId: String, onStarted: (startedAtNs: Long) -> Unit) {
        if (!ready || shutdownCalled || text.isBlank()) return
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
    }
}
