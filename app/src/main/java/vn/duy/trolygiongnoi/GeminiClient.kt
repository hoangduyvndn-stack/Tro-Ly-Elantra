package vn.duy.trolygiongnoi

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Gemini trên mạng (mặc định 3.5 Flash-Lite, gói miễn phí, không grounding) cho phần quản gia / trò chuyện.
 * Không có chữ đầu tiên trong [firstTokenMs] (lỗi, quá tải, mất mạng) thì báo thất bại để app chuyển sang Gemma trên máy,
 * và tạm bỏ qua Gemini vài phút để các câu sau không phải chờ lại.
 */
class GeminiClient {
    class Failed(msg: String) : Exception(msg)

    private val history = ArrayList<Pair<String, String>>() // (role, text)
    @Volatile private var skipUntil = 0L
    @Volatile private var noThinkingConfig = false
    @Volatile var lastError: String? = null; private set

    val key get() = AppConfig.raw("gemini_key").trim()
    val model get() = AppConfig.raw("gemini_mo_hinh").trim().ifBlank { DEFAULT_MODEL }
    val enabled get() = key.isNotBlank() && AppConfig.bool("gemini_bat")
    /** Còn đang tạm bỏ qua vì vừa lỗi. */
    val coolingDown get() = System.currentTimeMillis() < skipUntil
    val usable get() = enabled && !coolingDown

    fun reset() = synchronized(history) { history.clear() }

    /**
     * Hỏi Gemini, gọi [onDelta] cho từng đoạn chữ. Ném [Failed] nếu không có chữ đầu tiên kịp thời hoặc lỗi trước khi có chữ.
     * Trả về toàn bộ câu trả lời.
     */
    suspend fun ask(system: String, prompt: String, fresh: Boolean, onDelta: suspend (String) -> Unit): String = coroutineScope {
        if (fresh) reset()
        val wait = AppConfig.int("gemini_cho_ms", 2500).toLong().coerceIn(1000, 15000)
        val ch = Channel<Result<String>>(Channel.UNLIMITED)
        var conn: HttpURLConnection? = null
        val reader = launch(Dispatchers.IO) {
            try {
                val c = open(system, prompt).also { conn = it }
                val code = c.responseCode
                if (code !in 200..299) {
                    val err = c.errorStream?.bufferedReader()?.readText().orEmpty()
                    if (code == 400 && !noThinkingConfig && err.contains("thinking", true)) noThinkingConfig = true
                    throw Failed("HTTP $code ${err.take(200)}")
                }
                c.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!line.startsWith("data:")) continue
                        val o = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: continue
                        val parts = o.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                        for (i in 0 until parts.length()) {
                            val p = parts.getJSONObject(i)
                            if (p.optBoolean("thought")) continue
                            val t = p.optString("text")
                            if (t.isNotEmpty()) ch.send(Result.success(t))
                        }
                    }
                }
                ch.close()
            } catch (t: Throwable) {
                ch.send(Result.failure(t)); ch.close()
            }
        }
        val first = withTimeoutOrNull(wait) { ch.receiveCatching() }
        val firstText = first?.getOrNull()?.getOrNull()
        if (firstText == null) {
            reader.cancel(); runCatching { conn?.disconnect() }
            val why = first?.getOrNull()?.exceptionOrNull()?.message ?: if (first == null) "quá ${wait} ms chưa có trả lời" else "trả lời rỗng"
            fail(why)
        }
        val full = StringBuilder(firstText)
        onDelta(firstText)
        for (r in ch) {
            val t = r.getOrNull() ?: break // lỗi giữa chừng: giữ phần đã có
            full.append(t); onDelta(t)
        }
        val answer = full.toString()
        synchronized(history) {
            history += "user" to prompt
            history += "model" to answer
            while (history.size > MAX_TURNS * 2) { history.removeAt(0); history.removeAt(0) }
        }
        lastError = null
        answer
    }

    /**
     * Một câu hỏi riêng, không lẫn vào hội thoại (đoán câu nghe nhầm, phân tích câu hỏi, lời chào, rút ghi nhớ).
     * Quá [timeoutMs] chưa xong thì ném [Failed] để app chuyển sang Gemma.
     */
    suspend fun oneShot(system: String, prompt: String, maxTokens: Int = 200, timeoutMs: Long = 3000): String {
        if (!usable) throw Failed(if (enabled) "đang tạm bỏ qua" else "chưa bật")
        val r = withTimeoutOrNull(timeoutMs) {
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                runCatching {
                    val c = open(system, prompt, stream = false, maxTokens = maxTokens, withHistory = false, timeoutMs = timeoutMs)
                    try {
                        val code = c.responseCode
                        if (code !in 200..299) throw Failed("HTTP $code ${c.errorStream?.bufferedReader()?.readText().orEmpty().take(200)}")
                        val o = JSONObject(c.inputStream.bufferedReader().readText())
                        val parts = o.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                        buildString {
                            if (parts != null) for (i in 0 until parts.length()) {
                                val p = parts.getJSONObject(i)
                                if (!p.optBoolean("thought")) append(p.optString("text"))
                            }
                        }
                    } finally { runCatching { c.disconnect() } }
                }
            }
        } ?: fail("quá $timeoutMs ms chưa có trả lời")
        val text = r.getOrElse { fail(it.message ?: "lỗi mạng") }
        if (text.isBlank()) fail("trả lời rỗng")
        lastError = null
        return text
    }

    private fun fail(why: String): Nothing {
        lastError = why
        skipUntil = System.currentTimeMillis() + AppConfig.int("gemini_tam_bo_phut", 5).coerceIn(0, 60) * 60_000L
        Log.w("Gemini", why)
        throw Failed(why)
    }

    private fun open(
        system: String, prompt: String, stream: Boolean = true, maxTokens: Int = 600, withHistory: Boolean = true, timeoutMs: Long = 20000,
    ): HttpURLConnection {
        val contents = JSONArray()
        if (withHistory) synchronized(history) {
            for ((role, text) in history) contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text))))
        }
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", prompt))))
        val gen = JSONObject().put("maxOutputTokens", maxTokens)
        if (!noThinkingConfig) gen.put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", gen)
        val u = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:" +
            if (stream) "streamGenerateContent?alt=sse" else "generateContent")
        val c = u.openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = minOf(4000L, timeoutMs).toInt(); c.readTimeout = timeoutMs.toInt()
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", key)
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        return c
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val MAX_TURNS = 8
    }
}
