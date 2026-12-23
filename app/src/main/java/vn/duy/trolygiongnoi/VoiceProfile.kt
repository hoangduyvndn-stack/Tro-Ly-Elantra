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
    /** Từ hay bị nghe nhầm theo giọng anh (vd "tinh" → "tin"), học từ bài đọc lệnh. */
    var wordFixes: Map<String, String> = emptyMap(); private set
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

    fun saveCorrections(map: Map<String, String>, words: Map<String, String> = wordFixes) {
        corrections = map; wordFixes = words
        save()
    }

    fun clear() {
        centroid = null; sampleCount = 0; trainedAt = 0; corrections = emptyMap(); wordFixes = emptyMap(); wakeAliases = emptySet(); wakeHitRate = -1f
        kwsThreshold = 0.20f; kwsBoost = 1.5f
        file.delete()
    }

    /** Sửa câu nhận được theo bảng nghe nhầm đã học. */
    fun correct(raw: String): String {
        val text = fixWords(commonMisheard(dialect(raw)), wordFixes)
        if (corrections.isEmpty()) return text
        val f = Assistant.fold(text.lowercase()).trim()
        corrections[f]?.let { return it }
        corrections[f.replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()]?.let { return it }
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
        wordFixes = o.optJSONObject("wfix")?.let { j -> j.keys().asSequence().associateWith { j.getString(it) } } ?: emptyMap()
    }

    private fun save() {
        val o = JSONObject()
        centroid?.let { c -> o.put("c", JSONArray().apply { c.forEach { put(it.toDouble()) } }) }
        o.put("thr", threshold.toDouble()).put("mean", genuineMean.toDouble())
            .put("kws", kwsThreshold.toDouble()).put("boost", kwsBoost.toDouble())
            .put("n", sampleCount).put("t", trainedAt)
            .put("alias", JSONArray(wakeAliases.toList())).put("hit", wakeHitRate.toDouble())
            .put("fix", JSONObject(corrections)).put("wfix", JSONObject(wordFixes))
        file.writeText(o.toString())
    }

    companion object {
        const val SAMPLE_RATE = 16000

        /** Từ địa phương miền Trung → từ phổ thông, để bộ phân tích lệnh hiểu ("đường mô kẹt" = "đường đâu kẹt"). */
        val DIALECT = linkedMapOf(
            "bựa ni" to "hôm nay", "bữa ni" to "hôm nay", "bữa tê" to "hôm kia",
            "mô" to "đâu", "răng" to "sao", "rứa" to "vậy", "chừ" to "giờ", "ni" to "này", "tê" to "kia",
            "mần" to "làm", "hỉ" to "nhỉ", "nỏ" to "không", "chi" to "gì", "nhứt" to "nhất",
        )
        /** Chữ phổ thông trùng âm: "mô tô", "mô hình", "bàn chải răng"… thì giữ nguyên. */
        private val NOT_BEFORE = mapOf(
            "mô" to "(?!\\s+(tô|hình|phỏng|tả|típ|men|đun))",
            "răng" to "(?!\\s+(miệng|sứ|khôn|sữa))",
            "chi" to "(?!\\s+(phí|tiết|nhánh|tiêu|trả|cục|đoàn|hội|bộ|viện))",
        )
        private val WORD_SPLIT = Regex("(?<=[\\s,.?!])|(?=[\\s,.?!])")

        /** Lỗi nghe nhầm hay gặp (từ Lịch sử của anh): "bật tivi số 1" = "đọc tin số 1", "đọc trọng bài" = "đọc trọn bài". */
        private val MISHEARD = listOf(
            Regex("(?i)(?<!\\p{L})(bật|bặt|bắt|đọc|độc)\\s+(ti\\s?vi|tv|tí vi)\\s+(số|thứ)(?!\\p{L})") to "đọc tin $3",
            Regex("(?i)(?<!\\p{L})(đọc|nghe)\\s+(trọng|chọn|trộn)\\s+(cả\\s+)?bài(?!\\p{L})") to "$1 trọn $3bài",
        )
        fun commonMisheard(text: String): String = MISHEARD.fold(text) { t, (re, rep) -> re.replace(t, rep) }

        fun dialect(text: String): String {
            var out = text
            for ((k, v) in DIALECT) out = Regex("(?i)(?<![\\p{L}])" + Regex.escape(k) + "(?![\\p{L}])" + (NOT_BEFORE[k] ?: "")).replace(out) { m ->
                if (m.value.first().isUpperCase()) v.replaceFirstChar { it.uppercase() } else v
            }
            return out
        }

        fun fixWords(text: String, fixes: Map<String, String>): String {
            if (fixes.isEmpty()) return text
            return text.split(WORD_SPLIT).joinToString("") { w -> fixes[w.lowercase()] ?: w }
        }

        private fun charDist(a: String, b: String): Int {
            val d = Array(a.length + 1) { IntArray(b.length + 1) }
            for (i in 0..a.length) d[i][0] = i
            for (j in 0..b.length) d[0][j] = j
            for (i in 1..a.length) for (j in 1..b.length)
                d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            return d[a.length][b.length]
        }

        private fun words(s: String) = s.lowercase().split(Regex("[\\s,.?!]+")).filter { it.isNotBlank() }

        /** Ghép từng chữ câu nghe được với câu mẫu (canh lề như so chuỗi), trả về các cặp (nghe thành, đúng là) khác nhau. */
        fun substitutions(target: String, heard: String): List<Pair<String, String>> {
            val t = words(target); val h = words(heard)
            // chữ gần giống (khác 1–2 ký tự) ghép với nhau rẻ hơn; chữ khác hẳn thì coi như bị nuốt/thêm
            fun cost(a: String, b: String): Double {
                if (a == b) return 0.0
                val fa = Assistant.fold(a); val fb = Assistant.fold(b)
                if (fa == fb) return 0.5
                return if (charDist(fa, fb) <= maxOf(1, maxOf(fa.length, fb.length) / 3)) 1.0 else 2.5
            }
            val d = Array(h.size + 1) { DoubleArray(t.size + 1) }
            for (i in 0..h.size) d[i][0] = i.toDouble()
            for (j in 0..t.size) d[0][j] = j.toDouble()
            for (i in 1..h.size) for (j in 1..t.size)
                d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost(h[i - 1], t[j - 1]))
            val out = mutableListOf<Pair<String, String>>()
            var i = h.size; var j = t.size
            while (i > 0 && j > 0) {
                val c = cost(h[i - 1], t[j - 1])
                when {
                    d[i][j] == d[i - 1][j - 1] + c -> { if (c > 0 && c < 2) out += h[i - 1] to t[j - 1]; i--; j-- }
                    d[i][j] == d[i - 1][j] + 1 -> i--
                    else -> j--
                }
            }
            return out
        }

        /**
         * Học từ bài đọc lệnh: [samples] = (câu mẫu, các cách bộ nhận giọng nghe được).
         * Một từ bị nghe nhầm thành từ khác ở ít nhất 2 câu (hoặc 2 lần), và từ nghe nhầm đó không phải
         * từ đúng trong câu mẫu nào → sửa từ đó mỗi khi anh ra lệnh.
         */
        fun learnWordFixes(samples: List<Pair<String, String>>): Map<String, String> {
            val vocab = samples.flatMap { words(it.first) }.toSet()
            val seen = HashMap<Pair<String, String>, Int>()
            for ((t, h) in samples) for (p in substitutions(t, h).distinct()) seen[p] = (seen[p] ?: 0) + 1
            return seen.filter { (p, n) -> n >= 2 && p.first !in vocab && p.first.length >= 2 }
                .entries.groupBy { it.key.first }
                .mapValues { (_, e) -> e.maxBy { it.value }.key.second }
        }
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
