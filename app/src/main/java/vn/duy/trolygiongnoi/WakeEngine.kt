package vn.duy.trolygiongnoi

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Nghe tiếng gọi liên tục, hoàn toàn offline:
 *  - Cách chính (từ bản 0.10.1): bộ phát hiện tiếng nói Silero cắt từng câu ngắn → bộ nghe tiếng Việt (VietAsr)
 *    viết ra chữ → WakeMatcher tìm "Elantra" theo âm tiếng Việt ("ê lan tra", "e lăng cha"...).
 *  - Dự phòng khi chưa tải bộ nghe tiếng Việt: bộ nghe từ khoá tiếng Anh nhỏ (Zipformer 3,3 triệu tham số).
 * Nghe thấy tên thì kiểm tra dấu vân giọng để chỉ chủ nhà mới gọi được.
 * Gọi được cả khi trợ lý đang đọc (để ngắt lời), trừ lúc chính trợ lý đang đọc tên mình.
 */
class WakeEngine(private val context: Context, private val voice: VoiceProfile, private val asr: VietAsr) {

    /** WAKE = "Elantra ơi"; STOP = "Stop Elantra"/"Elantra tắt" (huỷ hẳn); HUSH = "stop"/"dừng lại" khi đang đọc (dừng nói rồi nghe anh). */
    enum class Kind { WAKE, STOP, HUSH }

    interface Listener {
        /** [command]: phần anh nói tiếp ngay sau tên, ví dụ "Elantra ơi đọc tin tức" → "đọc tin tức". */
        fun onKeyword(kind: Kind, score: Float?, command: String)
        fun onRejected(score: Float?) {}
    }

    var listener: Listener? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var paused = false
    private var thread: Thread? = null
    private var kws: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    /** Bộ đệm vòng 2,5 giây âm thanh gần nhất (để kiểm tra giọng). */
    private val ring = FloatArray(SR * 5 / 2)
    private var ringPos = 0
    private var lastFire = 0L
    /** Trợ lý đang nói. */
    @Volatile var speakingGuard = false
    /** Câu trợ lý đang đọc: nếu có tên mình thì bỏ qua tiếng gọi (tránh tự nghe tên mình qua loa). */
    @Volatile var speakingText = ""
    /** Câu gần nhất bộ nghe tiếng Việt nghe được (để xem khi thử). */
    @Volatile var lastHeard = ""; private set
    @Volatile private var needReinit = false
    private var vad: Vad? = null
    private val decoder = Executors.newSingleThreadExecutor { r -> Thread(r, "wake-asr") }
    private val pending = AtomicInteger(0)

    val usingVietnamese get() = asr.isInstalled()

    /** Trả về câu trợ lý đang đọc, hoặc null nếu đang im. */
    @Volatile var speechProbe: (() -> String?)? = null
    /** Trợ lý có đang đọc báo không (lúc đó nghe lệnh không cần gọi tên). */
    @Volatile var newsProbe: (() -> Boolean)? = null
    /** Trợ lý có đang đọc thành tiếng không. */
    @Volatile var speakingProbe: (() -> Boolean)? = null

    private fun selfSaysName(): Boolean {
        val t = speechProbe?.invoke() ?: (if (speakingGuard) speakingText else return false)
        return t.isNotBlank() && (WakeMatcher.find(t) != null || Assistant.fold(t.lowercase()).contains(Assistant.fold(AppConfig.raw("ten").lowercase())))
    }

    private fun ensureVad(): Vad {
        vad?.let { return it }
        val cfg = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "vad/silero_vad.onnx", threshold = 0.5f, minSilenceDuration = 0.35f,
                minSpeechDuration = 0.25f, windowSize = 512, maxSpeechDuration = 6f,
            ),
            sampleRate = SR, numThreads = 1, provider = "cpu",
        )
        return Vad(context.assets, cfg).also { vad = it }
    }

    /** Một câu nói vừa kết thúc: viết ra chữ rồi tìm tiếng gọi. */
    private fun onSegment(samples: FloatArray) {
        if (samples.size < SR * 3 / 10) return
        if (pending.get() >= 2) return // máy đang bận, bỏ bớt câu cũ
        pending.incrementAndGet()
        decoder.execute {
            try {
                val head = if (samples.size > SR * 5) samples.copyOf(SR * 5) else samples
                val text = voice.correct(runCatching { asr.transcribe(head) }.getOrElse { Log.e(TAG, "asr", it); "" })
                if (text.isBlank()) return@execute
                lastHeard = text
                var newsCmd = false
                // Tiếng dẫn đường (VietMap) vừa phát: không phải anh ra lệnh
                if (NavAudio.quiet(samples.size * 1000L / SR + 1500)) { Log.i(TAG, "bỏ qua câu trùng tiếng dẫn đường: $text"); return@execute }
                val hit = (if (WAKE_WORDS) WakeMatcher.find(text, voice.wakeAliases) else null)
                    ?: if (speakingProbe?.invoke() == true && text.split(' ').size <= 7 && Assistant.isStop(text) &&
                        !Assistant.fold(speechProbe?.invoke().orEmpty().lowercase()).contains(Assistant.fold(text.lowercase()))
                    ) WakeMatcher.Hit(0, 0, stop = true, command = HUSH_MARK) // đang đọc mà anh nói "dừng lại" thì dừng rồi nghe, không cần gọi tên
                    else if (newsProbe?.invoke() == true && AppConfig.bool("nghe_khi_doc_bao") && voice.enrolled)
                        newsCommand(text, speechProbe?.invoke().orEmpty())?.let { newsCmd = true; WakeMatcher.Hit(0, 0, stop = false, command = it) } ?: return@execute
                    // đang đọc báo: câu lệnh rõ ràng (đọc tin số 2, tìm tin khác…) làm luôn, không cần gọi tên; giọng phải khớp chủ xe (kiểm tra bên dưới)
                    else return@execute
                if (!hit.stop && !newsCmd && selfSaysName()) return@execute
                val now = System.currentTimeMillis()
                if (now - lastFire < 1500) return@execute
                lastFire = now
                val kind = if (hit.stop && hit.command == HUSH_MARK) Kind.HUSH else if (hit.stop) Kind.STOP else Kind.WAKE
                val clip = if (samples.size > SR * 3) samples.copyOf(SR * 3) else samples
                val (ok, score) = if (newsCmd) voice.verifyStrict(clip) else voice.verify(clip)
                val cmd = if (kind == Kind.HUSH) "" else Assistant.capitalizeFirst(hit.command)
                main.post { if (ok) listener?.onKeyword(kind, score, cmd) else if (!newsCmd) listener?.onRejected(score) }
            } finally { pending.decrementAndGet() }
        }
    }

    val isRunning get() = running

    private fun ensureKws(): KeywordSpotter {
        kws?.let { return it }
        val cfg = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SR, featureDim = 80),
            modelConfig = OnlineModelConfig().apply {
                transducer = OnlineTransducerModelConfig(
                    encoder = "kws/encoder.onnx", decoder = "kws/decoder.onnx", joiner = "kws/joiner.onnx",
                )
                tokens = "kws/tokens.txt"
                numThreads = 1
                provider = "cpu"
                modelType = "zipformer2"
            },
            maxActivePaths = 4,
            keywordsFile = "kws/keywords.txt",
            keywordsScore = 1.0f,
            keywordsThreshold = 0.25f,
            numTrailingBlanks = 1,
        )
        return KeywordSpotter(context.assets, cfg).also { kws = it }
    }

    /** Các từ khoá kèm điểm thưởng và ngưỡng riêng (đã hiệu chỉnh theo giọng chủ nhà). */
    fun keywordSpec(threshold: Float = voice.kwsThreshold, boost: Float = voice.kwsBoost): String {
        val t = "%.3f".format(java.util.Locale.US, threshold)
        val b = "%.2f".format(java.util.Locale.US, boost)
        return listOf(
            "▁E L ANT RA :$b #$t @ELANTRA",
            "▁E ▁LA N ▁TRA :$b #$t @ELANTRA",
            "▁E L ENT RA :$b #$t @ELANTRA",
            "▁A L ANT RA :$b #$t @ELANTRA",
            "▁HE Y ▁E L ANT RA :$b #$t @ELANTRA",
            "▁WA KE ▁UP ▁E L ANT RA :$b #$t @ELANTRA",
            "▁ST O P ▁E L ANT RA :${b} #${"%.3f".format(java.util.Locale.US, threshold * 0.9f)} @STOP",
        ).joinToString("/")
    }

    fun start() {
        if (running) return
        running = true
        paused = false
        thread = Thread({ loop() }, "wake-engine").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    fun pause() { paused = true }
    fun resume() { paused = false }

    /** Áp lại ngưỡng mới sau khi huấn luyện. */
    fun reload() { stream?.let { s -> s.release() }; stream = null; needReinit = true }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        val buf = ShortArray(SR / 10)
        var viet = false
        var spotter: KeywordSpotter? = null
        try {
            while (running) {
                if (paused) {
                    rec?.let { runCatching { it.stop() }; it.release() }; rec = null
                    vad?.reset()
                    Thread.sleep(150)
                    continue
                }
                if (rec == null || needReinit) {
                    needReinit = false
                    viet = asr.isInstalled() && runCatching { ensureVad() }.onFailure { Log.e(TAG, "vad", it) }.isSuccess
                    if (!viet && spotter == null && WAKE_WORDS) {
                        spotter = runCatching { ensureKws() }.getOrElse { Log.e(TAG, "kws init", it); running = false; return }
                    }
                    if (rec == null) {
                        rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SR * 4))
                        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); rec = null; Thread.sleep(1000); continue }
                        // Khử tiếng vọng từ loa (giọng trợ lý) và tiếng ồn, nếu máy hỗ trợ
                        runCatching { if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true }
                        runCatching { if (android.media.audiofx.NoiseSuppressor.isAvailable()) android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)?.enabled = true }
                        rec.startRecording()
                    }
                    stream?.release(); stream = null
                    if (!viet && spotter != null) stream = spotter.createStream(keywordSpec())
                    vad?.reset()
                }
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val f = FloatArray(n) { buf[it] / 32768f }
                for (x in f) { ring[ringPos] = x; ringPos = (ringPos + 1) % ring.size }
                if (viet) {
                    val v = vad ?: continue
                    v.acceptWaveform(f)
                    while (!v.empty()) { val seg = v.front(); v.pop(); onSegment(seg.samples) }
                    continue
                }
                if (!WAKE_WORDS) continue // không còn gọi tên: thiếu bộ nghe tiếng Việt thì thôi
                val sp = spotter ?: continue
                val s = stream ?: continue
                s.acceptWaveform(f, SR)
                while (sp.isReady(s)) sp.decode(s)
                val kw = sp.getResult(s).keyword
                if (kw.isNotBlank()) {
                    sp.reset(s)
                    val now = System.currentTimeMillis()
                    if (now - lastFire < 1500) continue
                    lastFire = now
                    val kind = if (kw.contains("STOP")) Kind.STOP else Kind.WAKE
                    if (kind == Kind.WAKE && selfSaysName()) continue
                    val (ok, score) = voice.verify(lastSeconds(1.6f))
                    main.post { if (ok) listener?.onKeyword(kind, score, "") else listener?.onRejected(score) }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "loop", t)
        } finally {
            rec?.let { runCatching { it.stop() }; it.release() }
            stream?.release(); stream = null
            running = false
        }
    }

    private fun lastSeconds(sec: Float): FloatArray {
        val n = (SR * sec).toInt().coerceAtMost(ring.size)
        return FloatArray(n) { i -> ring[(ringPos - n + i + ring.size) % ring.size] }
    }

    /** Chạy thử bộ nghe từ khoá trên một đoạn thu âm (dùng khi hiệu chỉnh). */
    fun detectOffline(samples: FloatArray, threshold: Float, boost: Float): String {
        val spotter = ensureKws()
        val s = spotter.createStream(keywordSpec(threshold, boost))
        try {
            val pad = FloatArray(SR / 2)
            s.acceptWaveform(pad, SR); s.acceptWaveform(samples, SR); s.acceptWaveform(FloatArray(SR), SR)
            s.inputFinished()
            while (spotter.isReady(s)) {
                spotter.decode(s)
                val kw = spotter.getResult(s).keyword
                if (kw.isNotBlank()) return kw
            }
            return ""
        } finally { s.release() }
    }

    companion object {
        private const val HUSH_MARK = "\u0000hush"

        /** Anh bỏ gọi "Elantra ơi" / "Stop Elantra" (bản 0.29): micro nền chỉ mở khi đang đọc báo. */
        const val WAKE_WORDS = false
        /** Đánh dấu câu hỏi về bài đang đọc (trả lời xen rồi đọc tiếp). */
        const val ASK_MARK = "\u0001"

        /**
         * Đang đọc báo mà nghe được một câu: nếu là câu lệnh rõ ràng (không phải câu trò chuyện)
         * và không phải tiếng loa đọc lại thì trả về câu lệnh, ngược lại null.
         */
        /** Lệnh được làm luôn khi đang đọc báo: điều khiển tin và hỏi đường. Câu trò chuyện, thời tiết… vẫn cần gọi tên. */
        private val NEWS_ROUTES = setOf("headlines", "more", "topic", "refresh", "number", "next", "pick", "summarize", "full",
            "misread", "stop", "restart", "traffic_route", "route_best", "route_info")

        fun newsCommand(text: String, recentSpeech: String): String? {
            val words = Assistant.fold(text.lowercase()).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
            if (words.size !in 2..14) return null
            val spoken = Assistant.fold(recentSpeech.lowercase()).split(Regex("[^a-z0-9]+")).toSet()
            if (words.count { it in spoken } >= words.size * 0.7) return null // tiếng loa của chính mình
            if (ArticleAsk.isReplay(text)) return ASK_MARK + text.trim() // "đọc lại đoạn vừa rồi"
            if (Assistant.routeName(text, newsMode = true) !in NEWS_ROUTES)
                return if (ArticleAsk.isQuestion(text)) ASK_MARK + text.trim() else null // hỏi về bài đang đọc
            return Assistant.capitalizeFirst(text.trim())
        }
        private const val TAG = "Wake"
        const val SR = 16000
    }
}
