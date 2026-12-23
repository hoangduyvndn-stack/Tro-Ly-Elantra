package vn.duy.trolygiongnoi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Đang đọc báo mà anh hỏi về nội dung bài ("giá xe đó bao nhiêu"): dừng lại, trả lời ngắn
 * theo đúng phần bài vừa đọc, rồi đọc tiếp từ câu bị ngắt.
 */
object ArticleAsk {
    private const val OFF_TOPIC = "KHONG_LIEN_QUAN"

    private val CUE = Regex("\\b(bao nhieu|may|gi|chi|nao|ai|khi nao|bao gio|o dau|dau|tai sao|vi sao|sao|nhu the nao|the nao|la sao|nghia la|co phai|bao lau|luc nao|nhieu khong|re khong|dat khong)\\b")

    private val REPLAY = Regex("\\b(doc lai|nhac lai|lap lai|noi lai|nghe lai|chua nghe ro|nghe khong ro|khong nghe ro|nghe chua ro|vua roi noi gi|doan vua roi)\\b")
    private val FROM_START = Regex("\\b(tu dau|ca bai|het bai)\\b")

    /** "Đọc lại đoạn vừa rồi", "anh chưa nghe rõ": lùi lại vài câu (không phải đọc lại từ đầu). */
    fun isReplay(text: String): Boolean {
        val n = Assistant.fold(text.lowercase())
        return REPLAY.containsMatchIn(n) && !FROM_START.containsMatchIn(n) && n.split(' ').size <= 12
    }

    /** Xử lý câu nói xen khi đang đọc báo. Trả về false nếu không phải câu hỏi/nghe lại. */
    fun handle(app: App, text: String): Boolean = when {
        isReplay(text) -> { AiLog.add("Hỏi giữa bài", "nghe lại đoạn vừa đọc", text); app.speaker.rewind(3); true }
        isQuestion(text) -> { ask(app, text); true }
        else -> false
    }

    /** Câu nghe như một câu hỏi (không phải lệnh điều khiển tin/đường đã có). */
    fun isQuestion(text: String): Boolean {
        val n = Assistant.fold(VoiceProfile.dialect(text).lowercase()).replace(Regex("[^a-z0-9 ]"), " ").trim()
        val words = n.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size !in 3..18) return false
        if (Assistant.isStop(text)) return false
        return CUE.containsMatchIn(n) || text.trim().endsWith("?")
    }

    fun ask(app: App, question: String) {
        val sp = app.speaker
        val article = sp.readSoFar()
        if (article.isBlank() || !sp.hold()) return
        AiLog.add("Hỏi giữa bài", question, "")
        app.scope.launch {
            val ans = runCatching { answer(app, question, article) }.getOrNull()?.trim().orEmpty()
            withContext(Dispatchers.Main) {
                if (ans.isBlank() || ans.contains(OFF_TOPIC)) {
                    AiLog.add("Hỏi giữa bài", "không phải câu hỏi về bài, đọc tiếp", ans.take(80))
                    sp.resumeHeld()
                } else {
                    AiLog.add("Hỏi giữa bài", "trả lời rồi đọc tiếp", ans.take(160))
                    sp.interject(ans)
                }
            }
        }
    }

    private suspend fun answer(app: App, q: String, article: String): String? {
        val system = "Bạn là ${AppConfig.raw("ten").ifBlank { "Elantra" }}, đang đọc báo cho tài xế nghe. " +
            "Tài xế vừa hỏi một câu. Chỉ dựa vào phần bài báo bên dưới, trả lời 1 câu thật ngắn, bắt đầu bằng \"Dạ,\" " +
            "và nhắc lại chủ thể cho rõ (vd: \"Dạ, giá xe Elantra N Line là 740 triệu.\"). Không thêm thông tin ngoài bài. " +
            "Nếu bài không có thông tin đó thì nói \"Dạ, bài chưa nhắc tới chuyện đó.\". " +
            "Nếu câu đó không phải hỏi về bài (nói chuyện với người khác, câu vu vơ) thì chỉ trả lời đúng một chữ: $OFF_TOPIC"
        val prompt = "Bài báo đang đọc:\n$article\n\nCâu hỏi của tài xế: $q"
        if (app.gemini.usable) {
            try { return app.gemini.oneShot(system, prompt, 120, AppConfig.int("gemini_cho_ms", 2500).toLong().coerceIn(1500, 8000)) }
            catch (e: GeminiClient.Failed) { AiLog.add("Gemini", "hỏi giữa bài: không được", e.message.orEmpty()) }
        }
        val local = app.butler
        if (local.state.value !is LlmManager.State.Ready) return null
        return withTimeoutOrNull(9000) { local.oneShot(system, prompt, maxTokens = 120) }
    }
}
