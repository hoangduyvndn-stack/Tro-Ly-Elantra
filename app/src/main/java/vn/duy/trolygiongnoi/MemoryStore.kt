package vn.duy.trolygiongnoi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Bộ nhớ dài hạn, lưu hoàn toàn trong điện thoại:
 *  - nhật ký mọi lượt trò chuyện (memory/log.jsonl)
 *  - ghi nhớ về chủ nhà (memory/facts.json), do AI tự rút ra hoặc chủ nhà dặn "hãy nhớ…"
 * Mỗi câu hỏi sẽ lấy vài ghi nhớ và đoạn hội thoại cũ liên quan nhất nạp vào cho AI.
 */
class MemoryStore(context: Context) {

    data class Fact(val text: String, val time: Long, val source: String)
    data class Turn(val user: String, val ai: String, val time: Long)

    private val dir = File(context.filesDir, "memory").apply { mkdirs() }
    private val logFile = File(dir, "log.jsonl")
    private val factsFile = File(dir, "facts.json")

    @Volatile var facts: List<Fact> = loadFacts(); private set
    /** Các lượt chưa được rút ghi nhớ */
    private val pending = mutableListOf<Turn>()

    // ---------------- Nhật ký ----------------

    @Synchronized
    fun logTurn(user: String, ai: String) {
        val t = Turn(user, ai, System.currentTimeMillis())
        logFile.appendText(JSONObject().put("u", user).put("a", ai).put("t", t.time).toString() + "\n")
        pending += t
    }

    @Synchronized
    fun takePending(min: Int): List<Turn>? {
        if (pending.size < min) return null
        val out = pending.toList()
        pending.clear()
        return out
    }

    @Synchronized
    fun returnPending(turns: List<Turn>) { pending.addAll(0, turns) }

    fun logSizeBytes() = if (logFile.exists()) logFile.length() else 0L

    fun turnCount(): Int = if (logFile.exists()) logFile.bufferedReader().use { r -> var n = 0; while (r.readLine() != null) n++; n } else 0

    // ---------------- Ghi nhớ ----------------

    @Synchronized
    fun addFact(text: String, source: String): Boolean {
        val clean = text.trim().trim('-', '•', '*', ' ', '.').replace(Regex("\\s+"), " ")
        if (clean.length < 6 || clean.length > 300) return false
        val key = words(clean)
        // Bỏ qua nếu gần trùng một ghi nhớ đã có; nếu trùng thì thay bằng bản mới hơn
        val dup = facts.indexOfFirst { similarity(words(it.text), key) >= 0.7 }
        val f = Fact(clean, System.currentTimeMillis(), source)
        facts = if (dup >= 0) facts.toMutableList().also { it[dup] = f } else facts + f
        saveFacts()
        return true
    }

    @Synchronized
    fun removeFact(index: Int) {
        if (index !in facts.indices) return
        facts = facts.toMutableList().also { it.removeAt(index) }
        saveFacts()
    }

    @Synchronized
    fun clearAll() {
        facts = emptyList()
        saveFacts()
        logFile.delete()
        pending.clear()
    }

    // ---------------- Tìm lại ----------------

    /** Ghi nhớ liên quan nhất tới câu hỏi (kèm vài ghi nhớ mới nhất). */
    fun relevantFacts(query: String, limit: Int = 8): List<Fact> {
        if (facts.isEmpty()) return emptyList()
        val q = words(query)
        val now = System.currentTimeMillis()
        val scored = facts.map { f ->
            val overlap = words(f.text).count { it in q }.toDouble()
            val ageDays = (now - f.time) / 86_400_000.0
            f to (overlap * 2 + 1.0 / (1 + ageDays / 30) + if (f.source == "dan") 0.5 else 0.0)
        }.sortedByDescending { it.second }
        return scored.take(limit).map { it.first }
    }

    /** Vài lượt trò chuyện cũ có nội dung gần với câu hỏi. Đọc ngược từ cuối nhật ký. */
    fun relevantTurns(query: String, limit: Int = 3, scanLast: Int = 3000): List<Turn> {
        if (!logFile.exists()) return emptyList()
        val q = words(query)
        if (q.size < 2) return emptyList()
        val lines = tailLines(scanLast)
        val recentCutoff = System.currentTimeMillis() - 30 * 60_000 // bỏ qua 30 phút gần nhất (đã có trong hội thoại)
        return lines.mapNotNull { line ->
            runCatching {
                val o = JSONObject(line)
                Turn(o.getString("u"), o.getString("a"), o.getLong("t"))
            }.getOrNull()
        }.filter { it.time < recentCutoff }
            .map { t -> t to words(t.user + " " + t.ai).count { it in q } }
            .filter { it.second >= 2 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    /** Đọc phần cuối nhật ký (tối đa ~3 MB) để tìm nhanh dù nhật ký rất lớn. */
    private fun tailLines(max: Int): List<String> {
        val len = logFile.length()
        val start = (len - 3L * 1024 * 1024).coerceAtLeast(0)
        val bytes = java.io.RandomAccessFile(logFile, "r").use { f ->
            f.seek(start); ByteArray((len - start).toInt()).also { f.readFully(it) }
        }
        val lines = String(bytes, Charsets.UTF_8).split('\n').filter { it.isNotBlank() }
        return (if (start > 0) lines.drop(1) else lines).takeLast(max)
    }

    fun promptBlock(query: String): String {
        val fs = relevantFacts(query)
        val ts = relevantTurns(query)
        if (fs.isEmpty() && ts.isEmpty()) return ""
        return buildString {
            if (fs.isNotEmpty()) {
                appendLine("Những điều bạn đã ghi nhớ về người lái (dùng khi phù hợp, đừng nhắc lại máy móc):")
                fs.forEach { appendLine("- ${AppConfig.stripName(it.text)}") }
            }
            if (ts.isNotEmpty()) {
                appendLine("Một vài lần trò chuyện trước có liên quan:")
                ts.forEach { appendLine("- Người lái: ${it.user.take(200)} / Bạn: ${it.ai.take(200)}") }
            }
        }.trim()
    }

    // ---------------- Lưu file ----------------

    private fun loadFacts(): List<Fact> = runCatching {
        if (!factsFile.exists()) return emptyList()
        val a = JSONArray(factsFile.readText())
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Fact(o.getString("x"), o.optLong("t"), o.optString("s", "ai"))
        }
    }.getOrDefault(emptyList())

    private fun saveFacts() {
        val a = JSONArray()
        facts.forEach { a.put(JSONObject().put("x", it.text).put("t", it.time).put("s", it.source)) }
        val tmp = File(dir, "facts.json.tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(factsFile)
    }

    companion object {
        private val STOP = setOf(
            "anh", "em", "la", "co", "khong", "cua", "va", "thi", "ma", "nhe", "nha", "a", "da", "vang", "duoc",
            "cho", "voi", "nhung", "cac", "mot", "nay", "do", "kia", "gi", "sao", "the", "nao", "roi", "se", "dang",
            "toi", "minh", "ban", "chu", "nha", "hay", "di", "len", "ra", "vao", "o", "tai", "trong", "ngoai", "hom",
        )

        fun words(s: String): Set<String> =
            Assistant.fold(s.lowercase()).split(Regex("[^a-z0-9]+"))
                .filter { it.length >= 2 && it !in STOP }.toSet()

        private fun similarity(a: Set<String>, b: Set<String>): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            return a.intersect(b).size.toDouble() / minOf(a.size, b.size)
        }
    }
}
