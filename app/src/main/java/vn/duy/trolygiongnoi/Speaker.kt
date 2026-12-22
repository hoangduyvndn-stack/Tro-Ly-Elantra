package vn.duy.trolygiongnoi

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/**
 * Đọc thành tiếng bằng Google TTS (offline), chia câu để hỗ trợ
 * Tạm dừng / Tiếp tục / Huỷ / Lặp lại từ đầu.
 */
class Speaker(private val context: Context, private val prefs: Prefs) {

    enum class State { IDLE, PLAYING, PAUSED }

    interface Listener {
        fun onStateChanged(state: State)
        fun onSentence(index: Int, text: String) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    var ready = false; private set
    var initError: String? = null; private set
    private val pendingAfterInit = mutableListOf<() -> Unit>()

    private val sentences = mutableListOf<String>()
    private var index = 0
    private var generation = 0
    private var speaking = false
    /** true khi văn bản còn đang được sinh thêm (LLM đang trả lời) */
    private var streamOpen = false

    var state = State.IDLE; private set
    /** Câu đang đọc (bộ nghe tiếng gọi dùng để không tự nghe tên mình). */
    @Volatile var currentText = ""; private set
    private val recent = ArrayDeque<Pair<Long, String>>()

    /** Những câu trợ lý vừa đọc trong [ms] mili giây gần đây (tiếng vọng có thể tới trễ). */
    fun recentSpeech(ms: Long): String = synchronized(recent) {
        val from = System.currentTimeMillis() - ms
        recent.filter { it.first >= from }.joinToString(" ") { it.second }
    }
    var listener: Listener? = null
    /** Thêm người nghe trạng thái (ví dụ trình phát cho Android Auto), ngoài [listener] của màn hình chính. */
    val observers = java.util.concurrent.CopyOnWriteArrayList<Listener>()
    /** Tăng mỗi khi bắt đầu nội dung mới hoặc huỷ: biết nội dung đang đọc có còn là của mình không. */
    @Volatile var session = 0; private set

    val engineVoices: List<Voice>
        get() = tts?.voices?.filter { it.locale.language == "vi" }
            ?.sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name })) ?: emptyList()

    val currentVoiceName: String? get() = tts?.voice?.name

    init { start() }

    private fun start() {
        tts = TextToSpeech(context, { status ->
            main.post {
                if (status == TextToSpeech.SUCCESS) onReady() else {
                    initError = "Không khởi động được Google TTS. Hãy cài/cập nhật “Dịch vụ lời nói của Google”."
                }
            }
        }, GOOGLE_TTS)
    }

    private fun onReady() {
        val t = tts ?: return
        t.setAudioAttributes(if (mediaOwner) mediaAttrs else attrs)
        val res = t.setLanguage(VI)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            initError = "Chưa có giọng tiếng Việt. Vào Trang truy cập → Tải giọng tiếng Việt offline."
        }
        applyVoice()
        t.setSpeechRate(prefs.speechRate)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = main.post { onUtteranceDone(id) }.let { }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = main.post { onUtteranceDone(id) }.let { }
            override fun onError(id: String, code: Int) = main.post { onUtteranceDone(id) }.let { }
        })
        ready = true
        pendingAfterInit.forEach { it() }
        pendingAfterInit.clear()
    }

    /** Chọn giọng: giọng đã lưu, nếu không có thì giọng nữ tiếng Việt offline đầu tiên. */
    fun applyVoice() {
        val t = tts ?: return
        val voices = engineVoices
        val saved = prefs.voiceName?.let { n -> voices.firstOrNull { it.name == n } }
        val chosen = saved
            ?: PREFERRED_FEMALE.firstNotNullOfOrNull { key ->
                voices.firstOrNull { it.name.contains(key) && !it.isNetworkConnectionRequired }
            }
            ?: voices.firstOrNull { !it.isNetworkConnectionRequired }
        chosen?.let { t.voice = it }
    }

    fun setVoice(name: String) {
        prefs.voiceName = name
        applyVoice()
    }

    fun updateRate() { tts?.setSpeechRate(prefs.speechRate) }

    fun preview(text: String) {
        whenReady { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preview") }
    }

    private fun whenReady(block: () -> Unit) {
        if (ready) block() else pendingAfterInit += block
    }

    // ---------------- Hàng đợi câu ----------------

    /** Bắt đầu một câu trả lời mới. [streaming] = true nếu văn bản sẽ còn được thêm vào. */
    fun begin(streaming: Boolean) {
        session++
        news = pendingNews; pendingNews = false
        stopInternal()
        sentences.clear()
        index = 0
        streamOpen = streaming
        setState(State.PLAYING)
    }

    fun append(text: String) {
        val parts = splitSentences(text)
        if (parts.isEmpty()) return
        sentences += parts
        if (state == State.PLAYING && !speaking) whenReady { speakCurrent() }
    }

    fun endStream() {
        streamOpen = false
        if (state == State.PLAYING && !speaking && index >= sentences.size) setState(State.IDLE)
    }

    fun say(text: String) {
        begin(streaming = false)
        append(text)
        if (sentences.isEmpty()) setState(State.IDLE)
    }

    fun pause() {
        if (state != State.PLAYING) return
        setState(State.PAUSED)
        stopInternal()
    }

    fun resume() {
        if (state != State.PAUSED) return
        setState(State.PLAYING)
        whenReady { speakCurrent() }
    }

    fun cancel() {
        session++
        news = false; pendingNews = false
        stopInternal()
        sentences.clear()
        index = 0
        streamOpen = false
        setState(State.IDLE)
    }

    /** Đang đọc báo (bài hay danh sách tin): bộ nghe nền nhận lệnh của anh mà không cần gọi tên. */
    @Volatile var news = false; private set
    private var pendingNews = false
    /** Đánh dấu lời sắp đọc (hoặc luồng đang mở) là đọc báo. */
    fun markNews() { if (state == State.PLAYING && streamOpen) news = true else pendingNews = true }
    val readingNews get() = news && state == State.PLAYING

    fun restart() {
        if (sentences.isEmpty()) return
        stopInternal()
        index = 0
        setState(State.PLAYING)
        whenReady { speakCurrent() }
    }

    val hasContent: Boolean get() = sentences.isNotEmpty()

    /** Các câu sắp đọc tiếp sau câu hiện tại. */
    fun upcoming(n: Int): List<String> = sentences.drop(index + 1).take(n)

    private fun stopInternal() {
        generation++
        speaking = false
        tts?.stop()
    }

    private fun speakCurrent() {
        if (state != State.PLAYING) return
        if (index >= sentences.size) {
            speaking = false
            if (!streamOpen) setState(State.IDLE)
            return
        }
        val text = sentences[index]
        speaking = true
        currentText = text
        synchronized(recent) { recent.addLast(System.currentTimeMillis() to text); while (recent.size > 8) recent.removeFirst() }
        listener?.onSentence(index, text)
        observers.forEach { it.onSentence(index, text) }
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "g${generation}_$index")
    }

    private fun onUtteranceDone(id: String) {
        if (!id.startsWith("g${generation}_")) return
        speaking = false
        index++
        speakCurrent()
    }

    // ---------------- Nhạc tự nhỏ lại khi trợ lý nói ----------------

    private val audioManager = context.getSystemService(android.media.AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private var focus: android.media.AudioFocusRequest? = null

    private val mediaAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /**
     * true khi Elantra đang phát như một app nghe trên Android Auto: giữ hẳn quyền phát âm thanh (nhạc khác tạm dừng hẳn,
     * không tự phát lại giữa các bài), để màn hình xe không nhảy qua lại giữa Elantra và YouTube Music.
     */
    @Volatile var mediaOwner = false
        private set
    private var mediaFocus: android.media.AudioFocusRequest? = null
    private var pausedByFocus = false

    fun takeMedia() {
        if (!mediaOwner) { mediaOwner = true; tts?.setAudioAttributes(mediaAttrs) }
        if (mediaFocus != null) return
        abandonFocus()
        val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAttrs)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change -> onMediaFocus(change) }, main)
            .build()
        runCatching { audioManager.requestAudioFocus(req) }
        mediaFocus = req
    }

    fun releaseMedia() {
        mediaFocus?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        mediaFocus = null
        pausedByFocus = false
        if (mediaOwner) { mediaOwner = false; tts?.setAudioAttributes(attrs) }
    }

    private fun onMediaFocus(change: Int) {
        when (change) {
            android.media.AudioManager.AUDIOFOCUS_LOSS -> {
                // App khác (YouTube Music...) phát: Elantra tạm dừng và nhường hẳn
                mediaFocus = null
                pause()
                releaseMedia()
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (state == State.PLAYING) { pausedByFocus = true; pause() }
            android.media.AudioManager.AUDIOFOCUS_GAIN -> if (pausedByFocus) { pausedByFocus = false; resume() }
        }
    }

    /** [exclusive] = true khi đang nghe micro (tạm dừng nhạc), false khi đang nói (chỉ vặn nhỏ nhạc). */
    fun requestFocus(exclusive: Boolean = false) {
        if (mediaOwner) return // đã giữ quyền phát (Android Auto)
        if (!AppConfig.bool("nhac_nho_khi_noi") && !exclusive) return
        abandonFocus()
        val req = android.media.AudioFocusRequest.Builder(
            if (exclusive) android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            else android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        ).setAudioAttributes(attrs).build()
        runCatching { audioManager.requestAudioFocus(req) }
        focus = req
    }

    fun abandonFocus() {
        focus?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focus = null
    }

    private fun setState(s: State) {
        if (state == s) return
        if (mediaOwner) {
            if (s == State.PLAYING) takeMedia()
        } else if (s == State.PLAYING) requestFocus() else abandonFocus()
        state = s
        listener?.onStateChanged(s)
        observers.forEach { it.onStateChanged(s) }
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
    }

    companion object {
        const val GOOGLE_TTS = "com.google.android.tts"
        val VI: Locale = Locale.forLanguageTag("vi-VN")
        /** Mã giọng nữ tiếng Việt thường gặp trong Google TTS (ưu tiên theo thứ tự). */
        private val PREFERRED_FEMALE = listOf("vi-vn-x-gft", "vi-vn-x-vic", "vi-vn-x-vie")

        fun splitSentences(text: String): List<String> {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) return emptyList()
            val out = mutableListOf<String>()
            val sb = StringBuilder()
            for (ch in clean) {
                sb.append(ch)
                if ((ch == '.' || ch == '!' || ch == '?' || ch == ';' || ch == ':' || ch == '…') && sb.length > 20) {
                    out += sb.toString().trim(); sb.clear()
                } else if (sb.length > 350 && ch == ',') {
                    out += sb.toString().trim(); sb.clear()
                }
            }
            if (sb.isNotBlank()) out += sb.toString().trim()
            return out.filter { it.any(Char::isLetterOrDigit) }
        }
    }
}
