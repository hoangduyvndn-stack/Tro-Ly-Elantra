package vn.duy.trolygiongnoi

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** Nút Micro trên màn hình xe: nghe một câu bằng bộ nhận giọng của Google rồi chuyển cho trợ lý. */
class CarVoice(
    private val ctx: Context,
    private val app: App,
    private val onStatus: (String) -> Unit,
    private val onHeard: (String, List<String>) -> Unit,
    /** Không nghe được câu nào (im lặng, lỗi). */
    private val onFail: () -> Unit = {},
) {
    private var rec: SpeechRecognizer? = null
    var listening = false; private set
    private var listenStart = 0L
    private var navRetry = 0

    /** [keepSpeech] = đang đọc báo thì chỉ tạm dừng (đã giữ chỗ), không huỷ bài. */
    fun listen(keepSpeech: Boolean = false) {
        if (listening) { stop(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { onStatus("Máy chưa có dịch vụ nhận giọng nói của Google"); onFail(); return }
        if (!keepSpeech) app.speaker.cancel()
        if (rec == null) rec = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        runCatching { app.wake.pause() }
        app.speaker.requestFocus(exclusive = true)
        runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70).startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
        listening = true
        listenStart = System.currentTimeMillis()
        onStatus("Em đang nghe anh nói…")
        runCatching { rec?.startListening(intent) }.onFailure { done(); onStatus("Không mở được micro") }
    }

    fun stop() { runCatching { rec?.cancel() }; done() }

    fun release() { runCatching { rec?.destroy() }; rec = null; done() }

    private fun done() {
        if (!listening) return
        listening = false
        app.speaker.abandonFocus()
        runCatching { app.wake.resume() }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { onStatus("Em đang nghĩ…") }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onError(error: Int) {
            done()
            onFail()
            onStatus(if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                "Em chưa nghe rõ, anh bấm Micro nói lại nhé" else "Micro lỗi ($error), anh bấm lại nhé")
        }
        override fun onResults(results: Bundle?) {
            done()
            val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().map { app.voice.correct(it) }
            var text = all.firstOrNull().orEmpty()
            // VietMap nói chen lúc đang nghe: câu nghe được là của bản đồ, không phải lệnh của anh → nghe lại
            if (NavAudio.heardSince(listenStart) && navRetry < 2) {
                navRetry++
                AiLog.add("Âm thanh dẫn đường", "bỏ câu nghe được lúc VietMap đang nói: $text", "")
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ listen() }, 2000); return
            }
            navRetry = 0
            WakeMatcher.find(text, app.voice.wakeAliases)?.takeIf { it.start <= 1 }?.let { text = Assistant.capitalizeFirst(it.command) }
            if (text.isBlank()) { onStatus("Em chưa nghe rõ, anh bấm Micro nói lại nhé"); onFail(); return }
            onHeard(text, all)
        }
    }
}
