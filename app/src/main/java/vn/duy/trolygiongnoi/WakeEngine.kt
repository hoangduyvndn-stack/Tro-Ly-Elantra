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

/**
 * Nghe từ khoá liên tục, hoàn toàn offline (sherpa-onnx, mô hình Zipformer 3,3 triệu tham số):
 *  - Gọi dậy: "Elantra ơi", "Này Elantra", "Hey Elantra", "Wake up Elantra"
 *  - Dừng:    "Stop Elantra"  ("Elantra tắt" được xử lý sau khi nhận giọng)
 * Khi nghe thấy, kiểm tra thêm dấu vân giọng để chỉ chủ nhà mới gọi được.
 */
class WakeEngine(private val context: Context, private val voice: VoiceProfile) {

    enum class Kind { WAKE, STOP }

    interface Listener {
        fun onKeyword(kind: Kind, score: Float?)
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
    /** Đang trong lúc trợ lý nói: chỉ nhận lệnh dừng (tránh tự nghe tên mình qua loa). */
    @Volatile var speakingGuard = false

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
    fun reload() { stream?.let { s -> s.release() }; stream = null }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val spotter = runCatching { ensureKws() }.getOrElse { Log.e(TAG, "kws init", it); running = false; return }
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        val buf = ShortArray(SR / 10)
        try {
            while (running) {
                if (paused) {
                    rec?.let { runCatching { it.stop() }; it.release() }; rec = null
                    Thread.sleep(150)
                    continue
                }
                if (rec == null) {
                    rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SR))
                    if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); rec = null; Thread.sleep(1000); continue }
                    rec.startRecording()
                    stream?.release()
                    stream = spotter.createStream(keywordSpec())
                }
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val f = FloatArray(n) { buf[it] / 32768f }
                for (x in f) { ring[ringPos] = x; ringPos = (ringPos + 1) % ring.size }
                val s = stream ?: continue
                s.acceptWaveform(f, SR)
                while (spotter.isReady(s)) spotter.decode(s)
                val kw = spotter.getResult(s).keyword
                if (kw.isNotBlank()) {
                    spotter.reset(s)
                    val now = System.currentTimeMillis()
                    if (now - lastFire < 1500) continue
                    lastFire = now
                    val kind = if (kw.contains("STOP")) Kind.STOP else Kind.WAKE
                    if (kind == Kind.WAKE && speakingGuard) continue
                    val (ok, score) = voice.verify(lastSeconds(1.6f))
                    main.post { if (ok) listener?.onKeyword(kind, score) else listener?.onRejected(score) }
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
        private const val TAG = "Wake"
        const val SR = 16000
    }
}
