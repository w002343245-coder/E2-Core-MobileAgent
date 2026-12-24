package com.agent.lite

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

/**
 * Native Android TextToSpeech (TTS) wrapper supporting:
 * 1) 1-tap Read Aloud / Stop on any assistant reply bubble
 * 2) Live streaming sentence-by-sentence speech when Auto-Speak is enabled
 */
class E2TtsController(context: Context) {

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    private val _speakingTag = MutableStateFlow<String?>(null)
    val speakingTag: StateFlow<String?> = _speakingTag.asStateFlow()

    private val markdownStripCodeRegex = Regex("```[\\s\\S]*?```")
    private val markdownStripSymRegex = Regex("[*_~`#>]+")
    private val markdownLinkRegex = Regex("\\[([^\\]]+)]\\([^)]+\\)")

    init {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            if (utteranceId != null && _speakingTag.value == utteranceId) {
                                _speakingTag.value = null
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            _speakingTag.value = null
                        }
                    })
                }
            }
        }
    }

    fun toggleSpeak(tag: String, rawMarkdown: String, lang: AppLang) {
        if (_speakingTag.value == tag) {
            stop()
            return
        }
        val clean = cleanForSpeech(rawMarkdown)
        if (clean.isBlank() || !ready) return

        val locale = if (lang == AppLang.ZH) Locale.SIMPLIFIED_CHINESE else Locale.US
        runCatching { tts?.language = locale }
        _speakingTag.value = tag
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, tag)
    }

    fun enqueueStreamingSentence(sentence: String, lang: AppLang) {
        val clean = cleanForSpeech(sentence)
        if (clean.isBlank() || !ready) return
        val locale = if (lang == AppLang.ZH) Locale.SIMPLIFIED_CHINESE else Locale.US
        runCatching { tts?.language = locale }
        _speakingTag.value = "streaming"
        tts?.speak(clean, TextToSpeech.QUEUE_ADD, null, "stream_${UUID.randomUUID()}")
    }

    fun stop() {
        _speakingTag.value = null
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
    }

    private fun cleanForSpeech(raw: String): String {
        return raw
            .replace(markdownStripCodeRegex, " 代码块已省略。 ")
            .replace(markdownLinkRegex, "$1")
            .replace(markdownStripSymRegex, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

/**
 * Native Android SpeechRecognizer (ASR) wrapper (must be invoked on Main thread).
 */
class E2AsrController(private val context: Context) {

    private var recognizer: SpeechRecognizer? = null

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startListening(
        lang: AppLang,
        onResultText: (text: String, isFinal: Boolean) -> Unit,
        onErrorMsg: (String) -> Unit
    ) {
        stopListening()
        if (!isAvailable()) {
            onErrorMsg(
                if (lang == AppLang.ZH) "当前设备未安装系统语音识别服务"
                else "System Speech Recognition service is not available on this device"
            )
            return
        }

        try {
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _isListening.value = true
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    // Keep _isListening = true until final onResults or onError arrives (~200-400ms on most ROMs)
                }

                override fun onError(error: Int) {
                    _isListening.value = false
                    if (error != SpeechRecognizer.ERROR_CLIENT && error != SpeechRecognizer.ERROR_NO_MATCH) {
                        val msg = if (lang == AppLang.ZH) "语音识别中断 (错误码 $error)" else "Speech error ($error)"
                        onErrorMsg(msg)
                    }
                }

                override fun onResults(results: Bundle?) {
                    _isListening.value = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val top = matches?.firstOrNull()?.trim().orEmpty()
                    if (top.isNotEmpty()) {
                        onResultText(top, true)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val top = matches?.firstOrNull()?.trim().orEmpty()
                    if (top.isNotEmpty()) {
                        onResultText(top, false)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (lang == AppLang.ZH) "zh-CN" else "en-US")
            }
            _isListening.value = true
            sr.startListening(intent)
        } catch (e: Exception) {
            _isListening.value = false
            onErrorMsg(e.message ?: "SpeechRecognizer error")
        }
    }

    fun stopListening() {
        _isListening.value = false
        runCatching {
            recognizer?.stopListening()
            recognizer?.destroy()
        }
        recognizer = null
    }
}
