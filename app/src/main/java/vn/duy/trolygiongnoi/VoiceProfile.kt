package vn.duy.trolygiongnoi

import android.content.Context
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * "Dấu vân giọng" của chủ nhà, học từ các câu thu âm trong mục Huấn luyện giọng nói.
 *
 * Phương pháp:
 *  - Mỗi câu thu âm được mô hình CAM++ (3D-Speaker, huấn luyện trên tiếng Trung + Anh, dùng tốt cho giọng bất kỳ)
 *    biến thành một véc-tơ 192 chiều đặc trưng cho giọng người nói (speaker embedding).
 *  - Dấu vân giọng = trung bình các véc-tơ (đã chuẩn hoá độ dài).
 *  - Khi nghe "Elantra ơi", lấy đoạn âm thanh vừa nói, tính véc-tơ, so độ giống cosine với dấu vân giọng.
 *  - Ngưỡng chấp nhận tự hiệu chỉnh: kiểm tra chéo bỏ-một (leave-one-out) trên chính các câu của chủ nhà,
 *    ngưỡng = trung bình − 3 độ lệch chuẩn, kẹp trong khoảng [0,30; 0,65].
 *  - Ngưỡng nghe từ khoá cũng được chọn theo các câu "Elantra ơi" của chủ nhà (chặt nhất mà vẫn nghe ra ≥ 80%).
 *  - Ngoài ra lưu bảng "nghe nhầm → câu đúng" của bộ nhận giọng Google để tự sửa câu lệnh.
 */
class VoiceProfile(private val context: Context) {

    private val dir = File(context.filesDir, "voice").apply { mkdirs() }
    private val file = File(dir, "profile.json")
    val modelFile = File(context.getExternalFilesDir(null) ?: context.filesDir, MODEL_NAME)

    var centroid: FloatArray? = null; private set
    var threshold = 0.45f; private set
    var genuineMean = 0f; private set
    var kwsThreshold = 0.20f; private set
    var kwsBoost = 1.5f; private set
    var sampleCount = 0; private set
    var trainedAt = 0L; private set
    var corrections: Map<String, String> = emptyMap(); private set
    /** Cách bộ nghe tiếng Việt viết ra tên "Elantra" khi anh gọi (học từ lúc huấn luyện). */
    var wakeAliases: Set<String> = emptySet(); private set
    var wakeHitRate = -1f; private set

    @Volatile private var extractor: SpeakerEmbeddingExtractor? = null

    init { load() }

    val enrolled get() = centroid != null
    fun hasModel() = modelFile.exists() && modelFile.length() > 10_000_000

    @Synchronized
    fun extractor(): SpeakerEmbeddingExtractor? {
        if (extractor == null && hasModel()) {
            extractor = runCatching {
                SpeakerEmbeddingExtractor(null, SpeakerEmbeddingExtractorConfig(modelFile.absolutePath, 2, false, "cpu"))
            }.getOrNull()
        }
        return extractor
    }

    /** Véc-tơ giọng (đã chuẩn hoá) cho một đoạn âm 16 kHz. */
    fun embed(samples: FloatArray): FloatArray? {
        val ex = extractor() ?: return null
        val s = ex.createStream()
        return try {
            s.acceptWaveform(samples, SAMPLE_RATE)
            s.inputFinished()
            if (!ex.isReady(s)) null else normalize(ex.compute(s))
        } finally { s.release() }
    }

    fun score(samples: FloatArray): Float? {
        val c = centroid ?: return null
        val e = embed(samples) ?: return null
        return dot(c, e)
    }

    /** Giọng này có phải của chủ nhà không. Chưa huấn luyện thì luôn chấp nhận. */
    fun verify(samples: FloatArray): Pair<Boolean, Float?> {
        if (!enrolled || !AppConfig.bool("chi_giong_chu")) return true to null
        val sc = score(samples) ?: return true to null
        val strict = AppConfig.int("do_nghiem_giong", 5).coerceIn(1, 10)
        // độ nghiêm 5 = đúng ngưỡng đã hiệu chỉnh; mỗi nấc +/- 0,03
        val t = (threshold + (strict - 5) * 0.03f).coerceIn(0.2f, 0.8f)
        return (sc >= t) to sc
    }

    /** Như verify nhưng luôn đòi đúng giọng chủ xe (dùng khi nhận lệnh lúc đang đọc báo, không có tiếng gọi tên). */
    fun verifyStrict(samples: FloatArray): Pair<Boolean, Float?> {
        if (!enrolled) return false to null
        val sc = score(samples) ?: return false to null
        val strict = AppConfig.int("do_nghiem_giong", 5).coerceIn(1, 10)
        val t = (threshold + (strict - 5) * 0.03f).coerceIn(0.2f, 0.8f)
        return (sc >= t) to sc
    }

    /** Lưu kết quả huấn luyện. */
    fun saveTraining(embeddings: List<FloatArray>, kwsThr: Float, boost: Float) {
        require(embeddings.size >= 3)
        val c = normalize(mean(embeddings))
        // kiểm tra chéo bỏ-một
        val scores = embeddings.indices.map { i ->
            val others = embeddings.filterIndexed { j, _ -> j != i }
            dot(normalize(mean(others)), embeddings[i])
        }
        val m = scores.average().toFloat()
        val sd = sqrt(scores.map { (it - m) * (it - m) }.average()).toFloat()
        threshold = minOf(m - 3 * sd, scores.min() - 0.03f).coerceIn(0.30f, 0.65f)
        genuineMean = m
        centroid = c
        kwsThreshold = kwsThr
        kwsBoost = boost
        sampleCount = embeddings.size
        trainedAt = System.currentTimeMillis()
        save()
    }

    fun saveWakeLearning(aliases: Set<String>, hitRate: Float) {
        wakeAliases = aliases
        wakeHitRate = hitRate
        save()
    }

    fun saveCorrections(map: Map<String, String>) {
        corrections = map
        save()
    }

    fun clear() {
        centroid = null; sampleCount = 0; trainedAt = 0; corrections = emptyMap(); wakeAliases = emptySet(); wakeHitRate = -1f
        kwsThreshold = 0.20f; kwsBoost = 1.5f
        file.delete()
    }

    /** Sửa câu nhận được theo bảng nghe nhầm đã học. */
    fun correct(text: String): String {
        if (corrections.isEmpty()) return text
        val f = Assistant.fold(text.lowercase()).trim()
        corrections[f]?.let { return it }
        var out = text
        for ((heard, right) in corrections) {
            if (heard.length >= 6 && f.contains(heard)) {
                // thay phần nghe nhầm bằng câu đúng (giữ phần còn lại)
                val idx = f.indexOf(heard)
                if (idx >= 0 && out.length == f.length) out = out.substring(0, idx) + right + out.substring(idx + heard.length)
                else out = right
            }
        }
        return out
    }

    private fun load() = runCatching {
        if (!file.exists()) return@runCatching
        val o = JSONObject(file.readText())
        centroid = o.optJSONArray("c")?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
        threshold = o.optDouble("thr", 0.45).toFloat()
        genuineMean = o.optDouble("mean", 0.0).toFloat()
        kwsThreshold = o.optDouble("kws", 0.20).toFloat()
        kwsBoost = o.optDouble("boost", 1.5).toFloat()
        sampleCount = o.optInt("n")
        trainedAt = o.optLong("t")
        wakeAliases = o.optJSONArray("alias")?.let { a -> List(a.length()) { a.getString(it) }.toSet() } ?: emptySet()
        wakeHitRate = o.optDouble("hit", -1.0).toFloat()
        corrections = o.optJSONObject("fix")?.let { j -> j.keys().asSequence().associateWith { j.getString(it) } } ?: emptyMap()
    }

    private fun save() {
        val o = JSONObject()
        centroid?.let { c -> o.put("c", JSONArray().apply { c.forEach { put(it.toDouble()) } }) }
        o.put("thr", threshold.toDouble()).put("mean", genuineMean.toDouble())
            .put("kws", kwsThreshold.toDouble()).put("boost", kwsBoost.toDouble())
            .put("n", sampleCount).put("t", trainedAt)
            .put("alias", JSONArray(wakeAliases.toList())).put("hit", wakeHitRate.toDouble())
            .put("fix", JSONObject(corrections))
        file.writeText(o.toString())
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val MODEL_NAME = "3dspeaker_campplus_sv_zh_en_16k.onnx"
        const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"

        fun normalize(v: FloatArray): FloatArray {
            val n = sqrt(v.fold(0f) { a, x -> a + x * x }).takeIf { it > 0 } ?: 1f
            return FloatArray(v.size) { v[it] / n }
        }
        fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }
        fun mean(list: List<FloatArray>): FloatArray {
            val out = FloatArray(list[0].size)
            list.forEach { v -> for (i in v.indices) out[i] += v[i] / list.size }
            return out
        }
    }
}
