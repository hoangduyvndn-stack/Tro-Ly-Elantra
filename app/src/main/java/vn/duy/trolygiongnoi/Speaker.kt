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
        clearOtherPause(); held = null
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
        clearOtherPause(); held = null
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
    val readingNews get() = news && (state == State.PLAYING || held != null)

    // ---- Hỏi xen giữa bài: giữ chỗ đang đọc, trả lời, rồi đọc tiếp từ câu bị ngắt ----
    private data class Held(val sentences: List<String>, val index: Int, val news: Boolean, val streamOpen: Boolean)
    private var held: Held? = null

    /** Tạm dừng và nhớ chỗ đang đọc (để trả lời câu hỏi xen). */
    fun hold(): Boolean {
        if (held != null) return true
        if (sentences.isEmpty() || (state != State.PLAYING && state != State.PAUSED)) return false
        clearOtherPause()
        held = Held(sentences.toList(), index, news, streamOpen)
        if (state == State.PLAYING) pause()
        return true
    }

    /** Không trả lời gì: đọc tiếp bài như cũ. */
    fun resumeHeld() {
        val h = held ?: return
        held = null
        restore(h)
        if (state == State.PAUSED) resume() else { setState(State.PLAYING); whenReady { speakCurrent() } }
    }

    /** Nói câu trả lời xen vào, xong tự đọc tiếp bài từ câu bị ngắt. */
    fun interject(text: String) {
        if (held == null && !hold()) { say(text); return }
        val parts = splitSentences(text)
        if (parts.isEmpty()) { resumeHeld(); return }
        stopInternal()
        sentences.clear(); sentences += parts
        index = 0; streamOpen = false
        setState(State.PLAYING)
        whenReady { speakCurrent() }
    }

    private fun restore(h: Held) {
        stopInternal()
        sentences.clear(); sentences += h.sentences
        index = h.index.coerceAtMost(h.sentences.size); news = h.news; streamOpen = h.streamOpen
    }

    /** Nghe lại: lùi [n] câu (tính cả câu đang đọc dở) rồi đọc tiếp từ đó. */
    fun rewind(n: Int) {
        held?.let { h -> held = null; restore(h) }
        if (sentences.isEmpty()) return
        stopInternal()
        index = (index - n).coerceAtLeast(0)
        setState(State.PLAYING)
        whenReady { speakCurrent() }
    }

    /** Phần bài đã đọc tới (kèm vài câu sắp đọc), để trả lời câu hỏi theo đúng bài. */
    fun readSoFar(maxChars: Int = 6000): String {
        val src = held?.let { it.sentences to it.index } ?: (sentences.toList() to index)
        val text = src.first.take((src.second + 3).coerceAtMost(src.first.size)).joinToString(" ")
        return if (text.length > maxChars) text.takeLast(maxChars) else text
    }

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
            if (!streamOpen) {
                val h = held
                if (h != null) { held = null; restore(h); speakCurrent(); return } // trả lời xong: đọc tiếp bài
                setState(State.IDLE)
            }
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

    // ---- Nhường tiếng cho app khác (cảnh báo của VietMap…): dừng đọc, tiếng đó tắt thì 2 giây sau đọc tiếp ----
    private var otherPaused = false
    private val resumeOther = Runnable {
        if (otherPaused && state == State.PAUSED && !NavAudio.active) { otherPaused = false; resume() }
    }
    fun pauseForOther(why: String) {
        main.removeCallbacks(resumeOther)
        if (state == State.PLAYING) { otherPaused = true; pause() }
    }
    fun resumeAfterOther() {
        if (!otherPaused) return
        main.removeCallbacks(resumeOther)
        main.postDelayed(resumeOther, 2000)
    }
    private fun clearOtherPause() { otherPaused = false; main.removeCallbacks(resumeOther) }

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
            // App bản đồ (VietMap…) xin nói tạm: dừng, nói xong thì 2 giây sau đọc tiếp
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> pauseForOther("app khác xin phát")
            android.media.AudioManager.AUDIOFOCUS_GAIN -> resumeAfterOther()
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
        ).setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener({ change ->
                when (change) {
                    android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (!exclusive) pauseForOther("app khác xin phát")
                    android.media.AudioManager.AUDIOFOCUS_GAIN -> resumeAfterOther()
                }
            }, main)
            .build()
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
        } else if (s == State.PLAYING) requestFocus() else if (!otherPaused) abandonFocus() // đang nhường VietMap: giữ chỗ để biết lúc nó nói xong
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

        private val GROUPED = Regex("(?<![\\d.,])(\\d{1,3}([.,])\\d{3}(?:\\2\\d{3})*)(?:([.,])(\\d+))?(?![\\d])")

        /**
         * Số có dấu phân cách hàng nghìn (1.000.000, 1,200, 2.500,5) đọc liền một số, không ngắt ở dấu chấm/phẩy.
         * Số thập phân kiểu Việt (1,5; 3,75) giữ nguyên để đọc "một phẩy năm".
         */
        fun speakableNumbers(text: String): String = GROUPED.replace(text) { m ->
            val sep = m.groupValues[2]
            val dec = m.groupValues[3]
            val digits = m.groupValues[1].replace(sep, "")
            when {
                dec.isEmpty() -> digits
                dec != sep -> digits + "," + m.groupValues[4]  // 2.500,5 → 2500,5
                else -> m.value                                // không rõ dạng, để nguyên
            }
        }

        private val DATE_DMY = Regex("(?i)(?<![\\d/.\\-])(ngày\\s+)?(\\d{1,2})([/.\\-])(\\d{1,2})\\3(\\d{4})(?![\\d/.\\-]\\d)")
        private val DATE_DM = Regex("(?i)(?<![\\d/])(ngày\\s+|hôm\\s+|sáng\\s+|trưa\\s+|chiều\\s+|tối\\s+|đêm\\s+|từ\\s+|đến\\s+|tới\\s+|\\(|-\\s?|–\\s?)(\\d{1,2})/(\\d{1,2})(?![\\d/])")
        private val DATE_MY = Regex("(?i)(?<![\\d/])(tháng\\s+)?(\\d{1,2})/(\\d{4})(?![\\d/])")
        private val TIME_HM = Regex("(?i)(?<![\\d:,.])(\\d{1,2})(?::|h|g)(\\d{2})(?:'|p)?(?![\\d:])")
        private val TIME_H = Regex("(?i)(?<![\\d:,.\\p{L}])(\\d{1,2})h(?![\\p{L}\\d])")
        private val RANGE_UNIT = Regex("(\\d+(?:,\\d+)?)\\s*[-–]\\s*(\\d+(?:,\\d+)?)(\\s*(?:%|giờ|phút|giây|km|m\\b|kg|tấn|triệu|tỷ|nghìn|ngàn|năm|tháng|ngày|tuổi|người|độ|°C|USD|đồng))")
        private val UNITS = listOf(
            Regex("(?i)(\\d)\\s*km/h\\b") to "$1 km một giờ",
            Regex("(?i)(\\d)\\s*kWh\\b") to "$1 ki lô oát giờ",
            Regex("(\\d)\\s*Nm\\b") to "$1 Niu tơn mét",
            Regex("(?i)(\\d)\\s*(hp|mã lực)\\b") to "$1 mã lực",
            Regex("(?i)(\\d)\\s*cc\\b") to "$1 phân khối",
            Regex("(\\d)\\s*°C") to "$1 độ C",
            Regex("\\$\\s?(\\d[\\d.,]*)") to "$1 đô la",
            Regex("(\\d)\\s*USD\\b") to "$1 đô la Mỹ",
            Regex("(\\d)\\s*(VNĐ|VND|đ)(?![\\p{L}])") to "$1 đồng",
        )

        private fun validDM(d: String, m: String) = d.toInt() in 1..31 && m.toInt() in 1..12

        /**
         * Đọc đúng nghĩa: ngày tháng (12/12/2026 → ngày 12 tháng 12 năm 2026), giờ (12:30, 12h30 → 12 giờ 30 phút),
         * khoảng (8h-10h, 5-7% → "đến"), đơn vị (km/h, kWh, cc, USD, $), số có dấu hàng nghìn.
         */
        fun speakable(text: String): String {
            var t = text
            for ((re, rep) in UNITS) t = re.replace(t, rep)
            t = DATE_DMY.replace(t) { m ->
                val (_, d, _, mo, y) = m.destructured
                if (validDM(d, mo)) "ngày ${d.toInt()} tháng ${mo.toInt()} năm $y" else m.value
            }
            t = DATE_MY.replace(t) { m ->
                val mo = m.groupValues[2]
                if (mo.toInt() in 1..12) "tháng ${mo.toInt()} năm ${m.groupValues[3]}" else m.value
            }
            t = DATE_DM.replace(t) { m ->
                val pre = m.groupValues[1]; val d = m.groupValues[2]; val mo = m.groupValues[3]
                if (!validDM(d, mo)) m.value
                else {
                    val keep = if (pre.trim().lowercase() == "ngày") "" else if (pre.startsWith("-") || pre.startsWith("–")) "đến " else pre
                    "${keep}ngày ${d.toInt()} tháng ${mo.toInt()}"
                }
            }
            t = TIME_HM.replace(t) { m ->
                val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt()
                if (h > 23 || mi > 59) m.value else if (mi == 0) "$h giờ" else "$h giờ $mi phút"
            }
            t = TIME_H.replace(t) { m -> if (m.groupValues[1].toInt() <= 24) "${m.groupValues[1].toInt()} giờ" else m.value }
            t = Regex("(giờ(?: \\d+ phút)?)\\s*[-–]\\s*(\\d)").replace(t, "$1 đến $2")
            t = speakableNumbers(t)
            t = RANGE_UNIT.replace(t) { m -> "${m.groupValues[1]} đến ${m.groupValues[2]}${m.groupValues[3]}" }
            return t
        }

        fun splitSentences(text: String): List<String> {
            val clean = speakable(text.replace(Regex("\\s+"), " ").trim())
            if (clean.isEmpty()) return emptyList()
            val out = mutableListOf<String>()
            val sb = StringBuilder()
            for ((i, ch) in clean.withIndex()) {
                sb.append(ch)
                // dấu chấm/hai chấm giữa hai chữ số (3.5, 10:30) không phải hết câu
                val inNumber = (ch == '.' || ch == ':' || ch == ',') && i > 0 && clean[i - 1].isDigit() && clean.getOrNull(i + 1)?.isDigit() == true
                if (inNumber) continue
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
