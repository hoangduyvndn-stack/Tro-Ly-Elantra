package vn.duy.trolygiongnoi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.Normalizer

/**
 * Bộ não điều phối: hiểu câu lệnh, lệnh về tin tức xử lý trực tiếp (nhanh, không đọc nhầm),
 * câu hỏi khác gửi cho Gemma.
 */
class Assistant(
    private val app: App,
    private val scope: CoroutineScope,
    private val onText: (String) -> Unit,     // hiển thị câu trả lời (toàn bộ đến hiện tại)
) {
    private val speaker get() = app.speaker
    private var job: Job? = null
    private var lastArticle = -1

    fun handle(utterance: String) {
        cancel()
        val q = utterance.trim().lowercase()
        val n = fold(q)

        when {
            Regex("(mo|phat|bat|nghe|cho).*(nhac|bai hat)").containsMatchIn(n) -> reply(AppConfig.text("nhac_chua_co"))
            n.contains("cap nhat tin") || n.contains("lam moi tin") || n.contains("tai lai tin") -> refreshNews()
            n.matches(Regex(".*tom tat.*")) && articleNumber(q) != null -> summarize(articleNumber(q)!! - 1)
            (n.contains("tin tiep") || n.contains("bai tiep") || n.contains("tin sau")) -> readArticle(lastArticle + 1)
            Regex("(doc|nghe|mo).*(tin|bai)").containsMatchIn(n) && articleNumber(q) != null -> readArticle(articleNumber(q)!! - 1)
            Regex("(doc|nghe|co|xem|ban).*(tin tuc|tin moi|ban tin|tieu de|thoi su|bao)").containsMatchIn(n) ||
                n == "tin tuc" -> readHeadlines()
            else -> askLlm(utterance, withNews = Regex("\\b(tin|bao|thoi su)\\b").containsMatchIn(n))
        }
    }

    fun cancel() {
        job?.cancel()
        app.llm.cancel()
        speaker.cancel()
    }

    // ---------------- Tin tức ----------------

    private fun readHeadlines() {
        val list = app.news.articles.take(AppConfig.int("so_tieu_de", 10).coerceIn(1, 40))
        if (list.isEmpty()) {
            reply(
                if (app.news.status.value is NewsRepository.Status.Loading) AppConfig.text("dang_tai_tin")
                else AppConfig.text("chua_co_tin")
            )
            return
        }
        val withSource = AppConfig.bool("doc_ten_bao")
        val sb = StringBuilder(AppConfig.text("tin_mo_dau", "n" to list.size)).append(' ')
        list.forEachIndexed { i, a ->
            sb.append("Tin số ${i + 1}").append(if (withSource) ", ${a.source}: " else ": ")
                .append(a.title.trimEnd('.')).append(". ")
        }
        sb.append(AppConfig.text("tin_ket"))
        lastArticle = -1
        reply(sb.toString())
    }

    private fun readArticle(index: Int) {
        val list = app.news.articles
        if (index !in list.indices) {
            reply(if (list.isEmpty()) AppConfig.text("chua_co_tin")
                else AppConfig.fill("Dạ không có tin số ${index + 1}, hiện {xung} có ${list.size} tin thôi ạ."))
            return
        }
        lastArticle = index
        val a = list[index]
        val body = a.body.ifBlank { a.summary }.ifBlank { "Bài này không lấy được nội dung." }
        reply("${AppConfig.text("tin_mo_bai", "i" to index + 1, "nguon" to a.source)} ${a.title.trimEnd('.')}. $body")
    }

    private fun summarize(index: Int) {
        val list = app.news.articles
        if (index !in list.indices) { reply(AppConfig.fill("Dạ không có tin số ${index + 1} ạ.")); return }
        lastArticle = index
        val a = list[index]
        val prompt = "Hãy kể lại thật tự nhiên, ngắn gọn trong khoảng 3 câu nội dung bài báo sau, như đang kể cho chủ nhà nghe trên xe:\nTiêu đề: ${a.title}\nNội dung: ${a.body.take(3500)}"
        askLlm(prompt, withNews = false, fresh = true, display = "Tóm tắt tin số ${index + 1}")
    }

    private fun refreshNews() {
        reply(AppConfig.text("dang_tai_tin"))
        job = scope.launch {
            app.news.refresh()
            val st = app.news.status.value
            if (st is NewsRepository.Status.Ready) reply(AppConfig.fill("Dạ xong rồi, {xung} vừa lấy được ${st.count} tin mới ạ."))
            else if (st is NewsRepository.Status.Error) reply(st.message)
        }
    }

    // ---------------- Gemma ----------------

    private fun askLlm(question: String, withNews: Boolean, fresh: Boolean = false, display: String? = null) {
        val st = app.llm.state.value
        if (st !is LlmManager.State.Ready) {
            reply(
                when (st) {
                    is LlmManager.State.Loading -> AppConfig.text("ai_dang_khoi_dong")
                    is LlmManager.State.Downloading -> AppConfig.fill("Dạ bộ não AI của {xung} đang tải về, xong là {xung} trò chuyện với {goi} được liền ạ.")
                    else -> AppConfig.text("chua_co_ai")
                }
            )
            return
        }
        var prompt = question
        if (withNews && app.news.articles.isNotEmpty()) {
            val titles = app.news.articles.take(25).mapIndexed { i, a -> "${i + 1}. [${a.source}] ${a.title}" }
                .joinToString("\n")
            prompt = "Danh sách tin mới nhất trong máy:\n$titles\n\nChủ nhà nói: $question"
        }
        prompt = AppConfig.contextLine() + "\n" + prompt
        speaker.begin(streaming = true)
        onText(display ?: "…")
        job = scope.launch {
            val full = StringBuilder()
            var spoken = 0
            try {
                app.llm.ask(prompt, fresh).collect { delta ->
                    full.append(delta)
                    val clean = sanitize(full.toString())
                    onText(clean)
                    // Đọc từng câu hoàn chỉnh ngay khi có, không đợi hết câu trả lời
                    val cut = lastSentenceEnd(clean)
                    if (cut > spoken) {
                        speaker.append(clean.substring(spoken, cut))
                        spoken = cut
                    }
                }
                val clean = sanitize(full.toString())
                if (clean.length > spoken) speaker.append(clean.substring(spoken))
                if (clean.isBlank()) speaker.append(AppConfig.text("khong_nghe_ro"))
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                speaker.append(AppConfig.fill("Dạ {xung} bị trục trặc chút xíu: ${t.message ?: "không rõ lỗi"}"))
            } finally {
                speaker.endStream()
            }
        }
    }

    fun greet() = reply(AppConfig.text("loi_chao"))

    private fun reply(text: String) {
        onText(text)
        speaker.say(text)
    }

    companion object {

        private val NUMBER_WORDS = mapOf(
            "một" to 1, "mốt" to 1, "đầu tiên" to 1, "hai" to 2, "ba" to 3, "bốn" to 4, "tư" to 4,
            "năm" to 5, "lăm" to 5, "sáu" to 6, "bảy" to 7, "bẩy" to 7, "tám" to 8, "chín" to 9, "mười" to 10,
            "mười một" to 11, "mười hai" to 12, "mười ba" to 13, "mười bốn" to 14, "mười lăm" to 15,
        )

        /** Tìm số thứ tự bài: "tin số 3", "bài thứ ba", "tin 12". */
        fun articleNumber(q: String): Int? {
            Regex("(?:tin|bài)\\s*(?:số|thứ)?\\s*(\\d{1,2})").find(q)?.let { return it.groupValues[1].toInt() }
            val m = Regex("(?:tin|bài)\\s*(?:số|thứ)?\\s*([\\p{L} ]{2,12})").find(q) ?: return null
            val words = m.groupValues[1].trim()
            return NUMBER_WORDS.entries.sortedByDescending { it.key.length }
                .firstOrNull { words.startsWith(it.key) }?.value
        }

        /** Bỏ dấu tiếng Việt để so khớp lệnh dễ hơn. */
        fun fold(s: String): String =
            Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
                .replace('đ', 'd').replace('Đ', 'D')

        fun sanitize(s: String): String = s
            .replace(Regex("<[^>]+>"), "")
            .replace(Regex("[*#`_~|>]+"), "")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("[\\p{So}\\p{Cn}]"), "")
            .replace(Regex("[ \\t]+"), " ")
            .trimStart()

        private fun lastSentenceEnd(s: String): Int {
            val i = s.indexOfLast { it == '.' || it == '!' || it == '?' || it == '\n' || it == ':' || it == ';' }
            return if (i < 0) 0 else i + 1
        }
    }
}
