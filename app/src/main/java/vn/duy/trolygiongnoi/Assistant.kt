package vn.duy.trolygiongnoi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private var extractJob: Job? = null
    private val memory get() = app.memory

    // ---------------- Bộ nhớ ----------------

    private fun rememberFact(text: String) {
        val clean = text.trim().trimEnd('.', '!', '?')
        val fact = AppConfig.fill("{goi} {chu} dặn: ") + clean
        memory.addFact(fact, "dan")
        reply(AppConfig.fill("Dạ, {xung} nhớ rồi ạ: ") + clean + ".")
    }

    /** "Khi đọc báo đừng đọc tên người viết": ghi nhớ lời dặn, chỉnh luôn cấu hình nếu khớp, rồi xác nhận. */
    private fun rememberInstruction(text: String) {
        val clean = text.trim().trimEnd('.', '!', '?')
        memory.addFact(AppConfig.fill("{goi} {chu} dặn: ") + clean, "dan")
        val n = fold(clean.lowercase())
        val neg = Regex("\\b(dung|khong|khoi|bo|thoi)\\b").containsMatchIn(n)
        val changes = mutableMapOf<String, String>()
        if (n.contains("ten bao") || n.contains("ten trang") || n.contains("nguon")) changes["doc_ten_bao"] = (!neg).toString()
        Regex("(\\d{1,2}) (tin|tieu de|bai)").find(n)?.let { changes["so_tieu_de"] = it.groupValues[1] }
        if (Regex("chao (khi|luc) mo").containsMatchIn(n)) changes["chao_khi_mo"] = (!neg).toString()
        if (changes.isNotEmpty()) AppConfig.save(changes)
        val already = Regex("tac gia|nguoi viet|thoi gian|ngay gio|gio dang|ngay dang").containsMatchIn(n)
        reply(AppConfig.fill("Dạ, {xung} nhớ rồi ạ.") +
            (if (already) AppConfig.fill(" Từ giờ {xung} bỏ tên người viết với giờ đăng khi đọc báo.") else "") +
            (if (changes.isNotEmpty() && !already) AppConfig.fill(" {xung} chỉnh luôn trong cấu hình rồi.") else ""))
    }

    /** "Quên chuyện ... đi": xoá các ghi nhớ khớp nhất. */
    private fun forgetFact(what: String) {
        val words = what.split(' ').filter { it.length >= 2 && it !in setOf("di", "nhe", "nha", "la", "ve", "rang", "cai", "do") }
        val fs = memory.facts
        val idx = fs.indices.filter { i ->
            val f = fold(fs[i].text.lowercase())
            words.isNotEmpty() && words.count { f.contains(it) } >= maxOf(1, (words.size + 1) / 2)
        }
        if (idx.isEmpty()) { reply(AppConfig.fill("Dạ {xung} không thấy ghi nhớ nào như vậy ạ.")); return }
        idx.sortedDescending().forEach { memory.removeFact(it) }
        reply(AppConfig.fill("Dạ, {xung} quên ${idx.size} điều đó rồi ạ."))
    }

    private fun recallFacts() {
        val fs = memory.facts.takeLast(10)
        if (fs.isEmpty()) {
            reply(AppConfig.fill("Dạ, {xung} chưa ghi nhớ được gì nhiều về {goi}. {goi} cứ trò chuyện với {xung} thêm, hoặc nói: hãy nhớ rằng…, là {xung} nhớ liền ạ."))
            return
        }
        reply(AppConfig.fill("Dạ, {xung} đang nhớ mấy điều này về {goi}: ") + fs.joinToString(". ") { it.text.trimEnd('.') } + ".")
    }

    /** Sau vài lượt trò chuyện, nhờ Gemma rút ra điều đáng nhớ (chạy khi đã đọc xong, không chen ngang). */
    private fun maybeExtract() {
        if (!AppConfig.bool("nho_dai_han")) return
        val batch = memory.takePending(AppConfig.int("rut_ghi_nho", 3).coerceIn(1, 20)) ?: return
        extractJob = scope.launch {
            var done = false
            try {
                // đợi đọc xong câu trả lời
                var waited = 0
                while (speaker.state != Speaker.State.IDLE && waited < 240) { delay(500); waited++ }
                delay(1500)
                val known = memory.facts.takeLast(20).joinToString("\n") { "- ${it.text}" }.ifBlank { "(chưa có)" }
                val convo = batch.joinToString("\n") { "Chủ nhà: ${it.user}\nTrợ lý: ${it.ai.take(600)}" }
                val out = fastOrButler().oneShot(
                    EXTRACT_SYSTEM.replace("{chu}", AppConfig.fill("{goi} {chu}")),
                    "Ghi nhớ đã có:\n$known\n\nĐoạn hội thoại mới:\n$convo",
                )
                out.lines().map { it.trim() }
                    .filter { it.startsWith("-") || it.startsWith("•") || it.startsWith("*") }
                    .map { it.trimStart('-', '•', '*', ' ') }
                    .filter { !fold(it.lowercase()).startsWith("khong") }
                    .take(5)
                    .forEach { memory.addFact(it, "ai") }
                done = true
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
            } finally {
                if (!done) memory.returnPending(batch)
            }
        }
    }

    fun handle(utterance: String) {
        cancel()
        val q = utterance.trim().lowercase()
        val n = fold(q)
        // Bản dùng riêng để nhận lệnh tin tức: bỏ các cụm dễ nhầm như bao nhiêu, bao giờ, thông tin, tin nhắn, bài hát...
        val nn = newsNeutral(n)
        val num = articleNumber(q)
        val newsish = Regex("\\b(tin|bai|bao|chu de|tieu de)\\b").containsMatchIn(nn)

        val remember = REMEMBER.find(q)
        val forget = FORGET.find(n)
        when {
            isStop(utterance) -> { newsMode = false; return } // đã dừng đọc ở cancel()
            remember != null && remember.groupValues.last().length > 4 -> rememberFact(remember.groupValues.last())
            forget != null && forget.groupValues[1].length > 2 -> forgetFact(forget.groupValues[1])
            isInstruction(n) -> rememberInstruction(utterance)
            Regex("(em|ban|elantra)?.*(nho|biet) (gi|nhung gi|duoc gi) ve (anh|toi|minh)").containsMatchIn(n) -> recallFacts()
            Regex("(mo|phat|bat|nghe|cho).*(nhac|bai hat)").containsMatchIn(n) -> reply(AppConfig.text("nhac_chua_co"))
            NAVIGATE.containsMatchIn(n) -> navigate(utterance)
            WHERE.containsMatchIn(n) -> whereAmI(speed = false)
            SPEED.containsMatchIn(n) -> whereAmI(speed = true)
            LIST_APPS.containsMatchIn(n) -> listApps()
            OPEN_APP.find(q) != null && !newsish -> openApp(OPEN_APP.find(q)!!.groupValues.last())
            AppConfig.bool("tra_cuu_mang") && WEATHER.containsMatchIn(n) -> { newsMode = false; webAnswer(utterance, Web.WEATHER) }
            AppConfig.bool("tra_cuu_mang") && TRAFFIC.containsMatchIn(n) -> { newsMode = false; webAnswer(utterance, Web.TRAFFIC) }
            n.contains("cap nhat tin") || n.contains("lam moi tin") || n.contains("tai lai tin") -> refreshNews()
            n.contains("tom tat") && num != null -> summarize(num - 1)
            n.contains("tin tiep") || n.contains("bai tiep") || n.contains("tin sau") || n.contains("bai sau") ->
                readFromList(lastArticle + 1)
            num != null && (newsish || (newsMode && n.split(' ').size <= 5)) -> readFromList(num - 1)
            (Regex("(doi|chuyen|sang) .*(chu de|tin|bai|ve)|(tin|bai)( [a-z]+){0,4} (ve|lien quan)|chu de").containsMatchIn(nn) ||
                TOPICS.any { it.first.containsMatchIn(nn) }) && newsish ->
                if (newsMode && SINGLE_PICK.containsMatchIn(n)) pickArticle(utterance) else topicNews(utterance)
            Regex("(doc|nghe|co|xem|ban|ke).*(tin tuc|tin moi|ban tin|tieu de|thoi su|bao)").containsMatchIn(nn) ||
                n == "tin tuc" -> readHeadlines()
            newsMode && newsish -> pickArticle(utterance)
            AppConfig.bool("tra_cuu_mang") && LIVE.containsMatchIn(n) -> { newsMode = false; webAnswer(utterance, Web.LIVE) }
            else -> {
                newsMode = false
                askLlm(utterance, withNews = Regex("\\b(tin|bao|thoi su)\\b").containsMatchIn(nn))
            }
        }
    }

    fun cancel() {
        extractJob?.cancel()
        job?.cancel()
        app.llmFast.cancel()
        app.llmSmart.cancel()
        speaker.cancel()
    }

    // ---------------- Tra cứu mạng (cho Gemma E4B) ----------------

    private enum class Web { WEATHER, TRAFFIC, LIVE }
    private val tools by lazy { WebTools(app) }

    /** E2B tách nhanh địa danh và từ khoá tìm kiếm từ câu hỏi. */
    private suspend fun extractQuery(utterance: String): Pair<String?, String> {
        if (fastReady) runCatching {
            val out = app.fast.oneShot(
                FAST_SYSTEM,
                "Câu hỏi của chủ nhà: \"$utterance\"\nTrả về đúng 2 dòng:\nNOI: <địa danh, tên đường hoặc khu vực được nhắc tới; nếu không có ghi KHONG>\nTIM: <truy vấn tìm kiếm ngắn gọn bằng tiếng Việt>",
                maxTokens = 60,
            )
            val place = Regex("(?im)^\\s*NOI:\\s*(.+)$").find(out)?.groupValues?.get(1)?.trim()
                ?.takeUnless { fold(it.lowercase()).startsWith("khong") || it.isBlank() }
            val query = Regex("(?im)^\\s*TIM:\\s*(.+)$").find(out)?.groupValues?.get(1)?.trim()
            if (!query.isNullOrBlank()) return place to query
        }
        val place = Regex("(?:ở|tại|khu vực|vùng|đường|quận|huyện|tỉnh|thành phố)\\s+([\\p{L}0-9 .]+)").find(utterance.lowercase())
            ?.groupValues?.get(1)?.replace(Regex("\\b(thế nào|ra sao|hôm nay|bây giờ|không|có|như thế nào).*$"), "")?.trim()
        return place?.ifBlank { null } to utterance
    }

    private fun webAnswer(utterance: String, kind: Web) {
        val intro = when (kind) {
            Web.WEATHER -> AppConfig.fill("Dạ, {xung} xem thời tiết liền.")
            Web.TRAFFIC -> AppConfig.fill("Dạ, {xung} xem tình hình giao thông liền.")
            Web.LIVE -> AppConfig.fill("Dạ, để {xung} tra trên mạng.")
        }
        askLlm(utterance, withNews = false, intro = intro, fetch = {
            val (place, query) = extractQuery(utterance)
            when (kind) {
                Web.WEATHER -> tools.weather(place)
                Web.TRAFFIC -> {
                    val where = place ?: tools.currentLocation()?.let { tools.placeName(it) } ?: AppConfig.raw("vi_tri_mac_dinh")
                    val n = tools.news("$where (kẹt xe OR ùn tắc OR tai nạn OR giao thông OR ngập)", window = "1d")
                    val w = tools.search("$query giao thông hôm nay", readPages = 1)
                    "Khu vực: $where\nTin giao thông trong 24 giờ qua:\n${n.ifBlank { "(không thấy tin nào)" }}\n\nKết quả tìm kiếm:\n$w\n" +
                        "(Ghi chú cho trợ lý: không có dữ liệu kẹt xe trực tiếp từng phút; nếu cần, gợi ý chủ nhà nói \"chỉ đường tới…\" để mở Google Maps xem giao thông trực tiếp.)"
                }
                Web.LIVE -> {
                    val w = tools.search(query)
                    val n = tools.news(query, limit = 5)
                    "Kết quả tìm kiếm:\n$w\n\nTin mới liên quan:\n$n"
                }
            }
        })
    }

    // ---------------- GPS & ứng dụng khác ----------------

    private val launcher by lazy { AppLauncher(app) }

    private fun whereAmI(speed: Boolean) {
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch {
            val loc = tools.gpsFix()
            val text = if (loc == null) AppConfig.fill("Dạ, {xung} chưa lấy được vị trí. {goi} kiểm tra giúp {xung} đã bật GPS và cho app quyền vị trí chưa ạ.")
            else if (speed) {
                val kmh = if (loc.hasSpeed()) Math.round(loc.speed * 3.6) else null
                if (kmh == null) AppConfig.fill("Dạ, GPS chưa đo được tốc độ, {goi} đợi xe chạy thêm chút nha.")
                else AppConfig.fill("Dạ, xe đang chạy khoảng $kmh ki lô mét một giờ ạ.") +
                    if (kmh > 100) AppConfig.fill(" {goi} chạy chậm lại chút cho an toàn nha.") else ""
            } else AppConfig.fill("Dạ, {goi} đang ở khu vực ${tools.placeName(loc)} ạ.")
            onText(text); speaker.append(text); speaker.endStream()
        }
    }

    private fun listApps() {
        val apps = launcher.installed()
        reply(AppConfig.fill("Dạ, máy có ${apps.size} ứng dụng, ví dụ: ") +
            apps.take(15).joinToString(", ") { it.label } + AppConfig.fill(". {goi} muốn mở app nào thì nói: mở, rồi tên app ạ."))
    }

    private fun openApp(name: String) {
        val clean = name.trim().trimEnd('.', '!', '?').removePrefix("ứng dụng ").removePrefix("app ").trim()
        val app0 = launcher.find(clean)
        if (app0 == null) { askLlm("Mở $clean", withNews = false); return }
        val ok = launcher.launch(app0)
        reply(if (ok) AppConfig.fill("Dạ, {xung} mở ${app0.label} cho {goi} rồi ạ.") else AppConfig.fill("Dạ, {xung} chưa mở được ${app0.label} ạ."))
    }

    /** "Chỉ đường tới Vũng Tàu" / "mở bản đồ": mở Google Maps (có lớp giao thông trực tiếp). */
    private fun navigate(utterance: String) {
        val dest = Regex("(?:tới|đến|về|đi)\\s+(.+)$").find(utterance.lowercase())?.groupValues?.get(1)?.trim()
        val uri = if (!dest.isNullOrBlank()) android.net.Uri.parse("google.navigation:q=${android.net.Uri.encode(dest)}")
            else android.net.Uri.parse("geo:0,0?q=")
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
            .setPackage("com.google.android.apps.maps")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { app.startActivity(intent) }.isSuccess
        reply(
            if (!ok) AppConfig.fill("Dạ, máy chưa có Google Maps nên {xung} chưa mở bản đồ được ạ.")
            else if (dest.isNullOrBlank()) AppConfig.fill("Dạ, {xung} mở bản đồ cho {goi} rồi ạ.")
            else AppConfig.fill("Dạ, {xung} mở chỉ đường tới $dest, trên bản đồ có màu giao thông trực tiếp cho {goi} xem ạ.")
        )
    }

    // ---------------- Tin tức (Gemma E2B: nhanh, ít vòng vo) ----------------

    /** Danh sách tin vừa đọc cho anh nghe (để chọn "bài đầu tiên", "bài về GTA"…) */
    private var currentList: List<Article> = emptyList()
    private var shortTitles: Map<String, String> = emptyMap()
    private var newsMode = false

    private val fastReady get() = app.fast.state.value is LlmManager.State.Ready
    private fun headlineCount() = AppConfig.int("so_tieu_de", 10).coerceIn(1, 30)
    private fun pool() = app.news.articles.take(POOL)

    private fun noNewsReply(): Boolean {
        if (app.news.articles.isNotEmpty()) return false
        reply(
            if (app.news.status.value is NewsRepository.Status.Loading) AppConfig.text("dang_tai_tin")
            else AppConfig.text("chua_co_tin")
        )
        return true
    }

    private fun interests(): String {
        val cfg = AppConfig.text("so_thich_tin").trim()
        val facts = memory.relevantFacts("tin tức báo chủ đề quan tâm thích theo dõi thị trường công nghệ xe", 8)
            .joinToString("\n") { "- ${it.text}" }
        return listOf(cfg, facts).filter { it.isNotBlank() }.joinToString("\n").ifBlank { "(chưa rõ, chọn tin quan trọng và đa dạng)" }
    }

    /** "Hãy đọc tin tức": E2B chọn các tiêu đề hợp sở thích nhất từ mọi trang. */
    private fun readHeadlines() {
        if (noNewsReply()) return
        val count = headlineCount()
        val pool = pool()
        if (!fastReady || !AppConfig.bool("chon_tin_theo_so_thich")) {
            speakList(pool.take(count), AppConfig.text("tin_mo_dau", "n" to minOf(count, pool.size)))
            return
        }
        speaker.begin(streaming = true)
        speaker.append(AppConfig.fill("Dạ, {xung} lọc tin cho {goi} liền."))
        onText("…")
        job = scope.launch {
            val picked = runCatching {
                val prompt = "Sở thích của chủ nhà:\n${interests()}\n\nDanh sách tin mới:\n${numbered(pool)}\n\n" +
                    "Chọn đúng $count tin phù hợp nhất với sở thích trên, ưu tiên tin mới và quan trọng, tránh trùng nội dung. " +
                    "Chỉ trả về các số thứ tự, cách nhau bằng dấu phẩy, xếp từ phù hợp nhất."
                parseNumbers(app.fast.oneShot(FAST_SYSTEM, prompt, maxTokens = 80), pool.size)
            }.getOrDefault(emptyList())
            val chosen = (picked.map { pool[it - 1] } + pool).distinct().take(count)
            speakListSuspend(chosen, AppConfig.text("tin_mo_dau", "n" to chosen.size))
        }
    }

    /** "Đổi sang các bài về thị trường xe hơi" */
    private fun topicNews(utterance: String) {
        if (noNewsReply()) return
        val pool = pool()
        val byWords = topicMatches(utterance, pool)
        if (!fastReady) {
            if (byWords.isEmpty()) reply(AppConfig.fill("Dạ, hiện {xung} chưa thấy tin nào về chủ đề đó ạ."))
            else speakList(byWords.take(headlineCount()), AppConfig.fill("Dạ, có ${minOf(byWords.size, headlineCount())} tin về chủ đề đó."))
            return
        }
        speaker.begin(streaming = true)
        speaker.append(AppConfig.fill("Dạ, để {xung} tìm."))
        onText("…")
        job = scope.launch {
            val picked = runCatching {
                val prompt = "Danh sách tin:\n${numbered(pool)}\n\nChủ nhà nói: \"$utterance\"\n" +
                    "Chọn tối đa ${headlineCount()} tin đúng chủ đề chủ nhà muốn. Chỉ trả về các số thứ tự cách nhau bằng dấu phẩy. Nếu không có tin nào phù hợp thì trả về 0."
                parseNumbers(app.fast.oneShot(FAST_SYSTEM, prompt, maxTokens = 80), pool.size)
            }.getOrDefault(emptyList())
            // Gộp với kết quả dò theo từ khoá (phòng khi E2B chọn sót hoặc trả lời sai định dạng)
            val chosen = (picked.map { pool[it - 1] } + byWords).distinct().take(headlineCount())
            if (chosen.isEmpty()) {
                speaker.append(AppConfig.fill("Dạ, hiện {xung} chưa thấy tin nào về chủ đề đó. {goi} muốn nghe các tin mới nhất không ạ?"))
                speaker.endStream()
                return@launch
            }
            speakListSuspend(chosen, AppConfig.fill("Dạ, có ${chosen.size} tin hợp ý {goi} đây."))
        }
    }

    /** Dò tin theo chủ đề bằng từ khoá (không cần AI): từ anh nói + từ đồng nghĩa + báo chuyên về chủ đề đó. */
    internal fun topicMatches(utterance: String, pool: List<Article>): List<Article> = topicMatchesStatic(utterance, pool)

    /** "Tôi chọn bài về GTA": E2B tìm bài khớp trong danh sách vừa đọc (rồi tới toàn bộ tin). */
    private fun pickArticle(utterance: String) {
        if (noNewsReply()) return
        if (!fastReady) { askLlm(utterance, withNews = true); return }
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch {
            val idx = runCatching {
                val list = currentList.ifEmpty { pool() }
                val prompt = "Danh sách tin:\n${numbered(list)}\n\nChủ nhà nói: \"$utterance\"\n" +
                    "Chủ nhà muốn nghe tin số mấy? Chỉ trả về đúng một số. Nếu không khớp tin nào thì trả về 0."
                val n = parseNumbers(app.fast.oneShot(FAST_SYSTEM, prompt, maxTokens = 8), list.size).firstOrNull()
                if (n != null) list[n - 1] else null
            }.getOrNull()
            if (idx == null) {
                speaker.append(AppConfig.fill("Dạ, {xung} chưa tìm ra bài {goi} muốn. {goi} nói rõ hơn, hoặc chọn theo số thứ tự giúp {xung} nha."))
                speaker.endStream()
                return@launch
            }
            val pos = currentList.indexOf(idx)
            if (pos >= 0) lastArticle = pos
            speakArticle(idx, if (pos >= 0) pos + 1 else null, continueStream = true)
        }
    }

    /** Đọc danh sách tiêu đề; tiêu đề dài hơn 20 từ được E2B rút gọn. */
    private suspend fun shorten(list: List<Article>) {
        val long = list.filter { it.title.split(Regex("\\s+")).size > MAX_TITLE_WORDS && it.link !in shortTitles }
        if (long.isEmpty() || !fastReady) return
        runCatching {
            val prompt = "Rút gọn mỗi tiêu đề sau còn dưới $MAX_TITLE_WORDS từ, giữ ý chính, viết tự nhiên để đọc to. " +
                "Mỗi dòng đúng dạng: số. tiêu đề rút gọn\n" + numbered(long, withSource = false)
            val out = app.fast.oneShot(FAST_SYSTEM, prompt, maxTokens = 50 * long.size)
            val map = shortTitles.toMutableMap()
            Regex("(?m)^\\s*(\\d{1,2})[.):-]\\s*(.+)$").findAll(out).forEach { m ->
                val i = m.groupValues[1].toInt() - 1
                val t = m.groupValues[2].trim()
                if (i in long.indices && t.length > 5) map[long[i].link] = t
            }
            shortTitles = map
        }
    }

    private fun speakList(list: List<Article>, intro: String) {
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch { speakListSuspend(list, intro) }
    }

    private suspend fun speakListSuspend(list: List<Article>, intro: String) {
        shorten(list)
        currentList = list
        speakListNow(list, intro)
    }

    private fun speakListNow(list: List<Article>, intro: String) {
        lastArticle = -1
        newsMode = true
        val withSource = AppConfig.bool("doc_ten_bao")
        val sb = StringBuilder(intro).append(' ')
        list.forEachIndexed { i, a ->
            val title = shortTitles[a.link] ?: a.title
            sb.append("Tin số ${i + 1}").append(if (withSource) ", ${a.source}: " else ": ")
                .append(title.trimEnd('.')).append(". ")
        }
        sb.append(AppConfig.text("tin_ket"))
        onText(sb.toString())
        speaker.append(sb.toString())
        speaker.endStream()
    }

    private fun readFromList(index: Int) {
        val list = currentList.ifEmpty { app.news.articles }
        if (index !in list.indices) {
            reply(if (list.isEmpty()) AppConfig.text("chua_co_tin")
                else AppConfig.fill("Dạ không có tin số ${index + 1}, danh sách có ${list.size} tin thôi ạ."))
            return
        }
        lastArticle = index
        speakArticle(list[index], index + 1, continueStream = false)
    }

    private fun speakArticle(a: Article, number: Int?, continueStream: Boolean) {
        newsMode = true
        val body = a.body.ifBlank { a.summary }.ifBlank { "Bài này không lấy được nội dung." }
        val intro = if (number != null) AppConfig.text("tin_mo_bai", "i" to number, "nguon" to a.source)
            else AppConfig.fill("Dạ, theo ${a.source}.")
        val text = "$intro ${a.title.trimEnd('.')}. $body"
        if (continueStream) { onText(text); speaker.append(text); speaker.endStream() } else reply(text)
    }

    private fun summarize(index: Int) {
        val list = currentList.ifEmpty { app.news.articles }
        if (index !in list.indices) { reply(AppConfig.fill("Dạ không có tin số ${index + 1} ạ.")); return }
        lastArticle = index
        val a = list[index]
        val prompt = "Kể lại thật tự nhiên, ngắn gọn trong khoảng 3 câu nội dung bài báo sau, như đang kể cho chủ nhà nghe trên xe:\nTiêu đề: ${a.title}\nNội dung: ${a.body.take(3500)}"
        askLlm(prompt, withNews = false, fresh = true, display = "Tóm tắt tin số ${index + 1}", model = fastOrButler())
    }

    private fun fastOrButler() = if (fastReady) app.fast else app.butler

    private fun refreshNews() {
        reply(AppConfig.text("dang_tai_tin"))
        job = scope.launch {
            app.news.refresh()
            val st = app.news.status.value
            if (st is NewsRepository.Status.Ready) reply(AppConfig.fill("Dạ xong rồi, {xung} vừa lấy được ${st.count} tin mới ạ."))
            else if (st is NewsRepository.Status.Error) reply(st.message)
        }
    }

    private fun numbered(list: List<Article>, withSource: Boolean = true) =
        list.mapIndexed { i, a -> "${i + 1}. " + (if (withSource) "[${a.source}] " else "") + a.title }.joinToString("\n")

    // ---------------- Gemma ----------------

    private fun askLlm(
        question: String, withNews: Boolean, fresh: Boolean = false, display: String? = null,
        model: LlmManager = app.butler,
        intro: String? = null,
        fetch: (suspend () -> String)? = null,
    ) {
        val st = model.state.value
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
        val memBlock = if (AppConfig.bool("nho_dai_han") && display == null) memory.promptBlock(question) else ""
        prompt = AppConfig.contextLine() + "\n" + (if (memBlock.isNotEmpty()) memBlock + "\n\n" else "") + prompt
        speaker.begin(streaming = true)
        if (intro != null) speaker.append(intro)
        onText(display ?: intro ?: "…")
        job = scope.launch {
            val full = StringBuilder()
            var spoken = 0
            try {
                if (fetch != null) {
                    val data = runCatching { fetch() }.getOrDefault("").trim()
                    prompt = if (data.isBlank())
                        "(Lúc này không tra được trên mạng. Hãy trả lời ngay bằng hiểu biết sẵn có của bạn, ngắn gọn, đúng trọng tâm. " +
                            "Chỉ khi thông tin có thể đã thay đổi theo ngày (giá cả, thời tiết, tin tức) thì nói thêm đúng một câu ngắn là chưa kiểm tra được trên mạng.)\n$prompt"
                    else "Thông tin vừa tra cứu trên mạng lúc ${tools.stamp()}:\n$data\n\n" +
                        "Dựa vào thông tin trên để trả lời. Nói rõ là theo thông tin lúc mấy giờ, từ nguồn nào. " +
                        "Ưu tiên thông tin vừa tra; nếu chưa đủ thì bổ sung bằng hiểu biết của bạn. Trả lời gọn, vào thẳng ý chính.\n$prompt"
                }
                model.ask(prompt, fresh).collect { delta ->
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
                else if (display == null && AppConfig.bool("nho_dai_han")) {
                    memory.logTurn(question, clean)
                    maybeExtract()
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                speaker.append(AppConfig.fill("Dạ {xung} bị trục trặc chút xíu: ${t.message ?: "không rõ lỗi"}"))
            } finally {
                speaker.endStream()
            }
        }
    }

    /**
     * Lời chào do E2B tự nghĩ theo giờ giấc, hoàn cảnh (mở app / lên xe) và vài điều đã nhớ, mỗi lần một khác.
     * Mô hình chưa sẵn sàng hoặc nghĩ quá lâu thì dùng một câu ngắn chọn ngẫu nhiên.
     */
    fun greet(car: Boolean = false) {
        cancel()
        val key = if (car) "chao_len_xe" else "loi_chao"
        val llm = app.fast
        val st = llm.state.value
        if (st !is LlmManager.State.Ready && st !is LlmManager.State.Loading) { reply(AppConfig.text(key)); return }
        onText("…")
        job = scope.launch {
            val line = runCatching {
                withTimeoutOrNull(9_000) { llm.state.first { it is LlmManager.State.Ready } } ?: return@runCatching null
                val facts = if (AppConfig.bool("nho_dai_han")) memory.facts.takeLast(6).joinToString("; ") { it.text } else ""
                val prompt = AppConfig.contextLine() + "\n" +
                    (if (car) "Chủ nhà vừa lên xe, điện thoại vừa kết nối Bluetooth xe." else "Chủ nhà vừa mở ứng dụng.") +
                    (if (facts.isNotBlank()) "\nĐiều bạn biết về chủ nhà: $facts" else "") +
                    "\nHãy nói một lời chào thật ngắn."
                val gen = scope.async(Dispatchers.IO) { llm.oneShot(AppConfig.fill(GREET_SYSTEM), prompt, maxTokens = 80, temperature = 1.0) }
                withTimeoutOrNull(7_000) { gen.await() } ?: run { llm.cancel(); gen.cancel(); null }
            }.getOrNull()
            val clean = line?.let { sanitize(it).replace(Regex("^[\"“]|[\"”]$"), "").trim() }
                ?.takeIf { it.length in 4..240 }
            reply(clean ?: AppConfig.text(key))
        }
    }
    fun say(text: String) { cancel(); reply(text) }

    private fun reply(text: String) {
        onText(text)
        speaker.say(text)
    }

    companion object {
        private const val POOL = 40
        private val WHERE = Regex("(anh|toi|minh|xe|chung ta) (dang )?o (dau|khu vuc nao|cho nao)|vi tri (hien tai|cua anh|bay gio)|day la (dau|cho nao)")
        private val SPEED = Regex("(toc do|chay (bao nhieu|nhanh)|bao nhieu (km|ki lo met)|dang chay may)")
        private val LIST_APPS = Regex("(danh sach|nhung|co cac|co nhung) (ung dung|app)")
        internal val OPEN_APP = Regex("^(?:hãy |em )?(?:mở|bật|chạy|khởi động|vào)\\s+(?:ứng dụng |app )?(.{2,40})$")
        internal val WEATHER = Regex("thoi tiet|troi (co )?mua|co mua (khong|ko)|mua khong|nhiet do|bao nhieu do|du bao|nang nong|troi (nang|lanh|nong)")
        internal val TRAFFIC = Regex("giao thong|ket xe|ket duong|tac duong|un tac|tac nghen|tai nan|ngap (nuoc|duong)|duong .*(the nao|ra sao|thong thoang|dong khong|co ket)|cao toc .*(the nao|ra sao)")
        internal val LIVE = Regex("gia (xang|dau|vang|usd|do la|bac|bitcoin|ca phe|tieu)|ty gia|ket qua (tran|xo so|bong da)|lich thi dau|ai thang|ti so|ty so|(hom nay|bay gio|hien nay|luc nay).*(gia|bao nhieu|ket qua|dien ra|xay ra|mo cua|dong cua)|tra (cuu|tren mang|google)|tim (tren mang|giup)")
        private val NAVIGATE = Regex("chi duong|dan duong|mo ban do|mo google map|dan duong")
        private const val MAX_TITLE_WORDS = 20
        private val SINGLE_PICK = Regex("\\b(chon|doc|nghe|mo) (bai|tin)\\b(?! cac)|\\bbai (ve|noi ve)")
        private const val GREET_SYSTEM = "Bạn là {ten}, quản gia gia đình thân thiết của {goi} {chu}, xưng \"{xung}\" gọi \"{goi}\", " +
            "giọng Nam Bộ ấm áp, tự nhiên như người nhà. Chỉ nói đúng một lời chào ngắn (1 đến 2 câu, dưới 25 từ), hợp với giờ giấc và hoàn cảnh, " +
            "có thể nhắc nhẹ một chi tiết bạn biết về chủ nhà nếu hợp. Mỗi lần nói khác nhau, không dùng câu mẫu, không hỏi dồn, " +
            "không markdown, không emoji, không giải thích."
        private const val FAST_SYSTEM = "Bạn là bộ lọc tin tức chạy nhanh. Chỉ trả lời đúng định dạng được yêu cầu, không giải thích, không thêm chữ nào khác."

        private val STOP = Regex(
            "^((hay|em|thoi|ok|oke|okay|duoc roi|du roi|anh bao|anh noi|lam on)\\s+)*" +
                "(stop|dung|ngung|ngat|tat|thoi|huy|im|im lang|khong doc nua|dung doc|ngung doc|thoi khong doc|dung noi|thoi du roi|du roi)" +
                "(\\s+(lai|di|nha|nhe|nua|doc|noi|ngay|lien|luon|giup anh|cho anh|em|a|nhanh|e ?lan ?tra|elantra))*$" +
                "|(e ?lan ?tra|elantra) (tat|stop|dung|ngung|thoi|im|huy)|(stop|tat|dung|ngung) (e ?lan ?tra|elantra)"
        )

        private val NOT_NEWS = Regex("\\bbao (nhieu|gio|lau|xa|ve|hiem|duong|tri|dam|cao|nang|tuoi)\\b|\\bthong tin\\b|\\btin (nhan|tuong|cay|hoc)\\b|\\bniem tin\\b|\\bbai (hat|tap|do|giang)\\b|\\bbao (cao|thuc)\\b")
        internal fun newsNeutral(n: String) = n.replace(NOT_NEWS, " _ ").replace(Regex("\\s+"), " ").trim()

        /** Lời dặn lâu dài: "từ nay…", "khi đọc báo đừng…", "lần sau nhớ…", "anh không thích…". */
        internal fun isInstruction(n: String): Boolean {
            if (n.split(' ').size < 4) return false
            return Regex("^(tu nay|tu gio|tu bay gio|lan sau|sau nay|ve sau|moi lan|moi khi)\\b").containsMatchIn(n) ||
                Regex("^(khi|luc|neu)\\s+.+\\s+(thi\\s+)?(hay|dung|nho|nen|phai|khong duoc|dung co|dung bao gio)\\s+").containsMatchIn(n) ||
                Regex("^(anh|toi|minh)\\s+(khong thich|ghet|khong muon)\\b").containsMatchIn(n) ||
                Regex("\\b(dung bao gio|khong bao gio duoc)\\b").containsMatchIn(n)
        }

        internal val FORGET = Regex("^(?:hay |em )?(?:quen|xoa ghi nho|xoa)\\s+(?:di\\s+)?(?:(?:ghi nho|dieu|chuyen|viec|cai)\\s+)?(?:ve\\s+|la\\s+|rang\\s+)?(.+?)(?:\\s+di)?$")

        fun isStop(text: String) = STOP.containsMatchIn(fold(text.lowercase()).trim().trimEnd('.', '!'))

        /** Lấy các số hợp lệ (1..max) từ câu trả lời của mô hình. */
        fun parseNumbers(out: String, max: Int): List<Int> =
            Regex("\\d{1,3}").findAll(out).map { it.value.toInt() }.filter { it in 1..max }.distinct().toList()

        internal val REMEMBER = Regex("^(?:hãy |em |nhờ em |em hãy )?(?:ghi nhớ|nhớ giúp(?: anh| em| tôi)?|nhớ giùm(?: anh)?|nhớ rằng|nhớ là|hãy nhớ)\\s*(?:rằng|là|giúp|nhé)?[:,]?\\s*(.+)")

        private val EXTRACT_SYSTEM = """
            Bạn là bộ phận ghi nhớ của một trợ lý gia đình. Đọc đoạn hội thoại và rút ra những thông tin lâu dài, đáng nhớ về {chu}:
            sở thích, thói quen, gu nhạc, món ăn, gia đình, bạn bè, công việc, xe cộ, sức khoẻ, kế hoạch, lịch hẹn, điều không thích.
            Bỏ qua: tin tức, câu hỏi thông thường, chuyện vặt chỉ đúng lúc đó, điều đã có trong "Ghi nhớ đã có".
            Mỗi ghi nhớ một dòng, bắt đầu bằng "- ", ngắn gọn, viết ở ngôi thứ ba (ví dụ: "- {chu} thích nghe nhạc Trịnh khi lái xe đêm").
            Nếu không có gì mới đáng nhớ thì chỉ trả lời đúng một từ: KHONG
        """.trimIndent()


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
        private val TOPICS = listOf(
            Triple(Regex("xe hoi|o to|oto|\\bxe\\b|vinfast|toyota|hyundai"),
                listOf("xe", "o to", "oto", "vinfast", "toyota", "hyundai", "kia", "mazda", "ford", "honda", "mitsubishi", "mercedes", "bmw", "audi", "porsche", "tesla", "byd", "suv", "sedan", "ban tai", "dong co", "mo to", "lexus", "nissan", "suzuki", "peugeot"),
                listOf("autopro")),
            Triple(Regex("game|tro choi|choi game"),
                listOf("game", "gta", "steam", "playstation", "ps5", "xbox", "nintendo", "switch", "esports", "dlc", "mod", "fps", "rpg", "minecraft", "valorant", "lien minh"),
                listOf("vietgame")),
            Triple(Regex("phim|dien anh|rap chieu|chieu rap|movie"),
                listOf("phim", "dien anh", "rap", "trailer", "marvel", "dc", "avengers", "oscar", "dao dien", "dien vien", "phong ve", "khoi chieu"),
                listOf("moveek")),
            Triple(Regex("cong nghe|phan cung|may tinh|\\bpc\\b|dien thoai|laptop|chip|cpu|gpu|card do hoa"),
                listOf("cpu", "gpu", "chip", "intel", "amd", "nvidia", "rtx", "radeon", "ryzen", "laptop", "pc", "may tinh", "dien thoai", "iphone", "samsung", "apple", "android", "windows", "ai", "ram", "ssd", "man hinh", "cong nghe"),
                listOf("genk")),
        )
        private val TOPIC_STOP = setOf("doc", "cac", "nhung", "tin", "tuc", "moi", "nhat", "ve", "chu", "de", "bai", "bao", "cho", "anh", "em",
            "nghe", "hay", "di", "nhe", "nha", "lien", "quan", "doi", "sang", "chuyen", "toi", "minh", "muon", "xem", "gan", "day", "hom", "nay", "mot", "so", "vai")

        fun topicMatchesStatic(utterance: String, pool: List<Article>): List<Article> {
            val n = fold(utterance.lowercase())
            val words = mutableSetOf<String>()
            val sources = mutableSetOf<String>()
            for ((re, syn, src) in TOPICS) if (re.containsMatchIn(n)) { words += syn; sources += src }
            // các từ còn lại sau "về"/"chủ đề" (vd. "tin về GTA 6")
            val tail = Regex("(?:ve|chu de|lien quan)\\s+(.+)$").find(n)?.groupValues?.get(1).orEmpty()
            tail.split(' ').filter { it.length >= 2 && it !in TOPIC_STOP }.forEach { words += it }
            if (words.isEmpty() && sources.isEmpty()) return emptyList()
            fun hasWord(text: String, w: String) = Regex("(^|[^a-z0-9])" + Regex.escape(w) + "($|[^a-z0-9])").containsMatchIn(text)
            return pool.map { a ->
                val t = fold(a.title.lowercase())
                val score = words.count { hasWord(t, it) } * 2 + (if (sources.any { fold(a.link.lowercase()).contains(it) }) 1 else 0)
                a to score
            }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
        }

        fun capitalizeFirst(s: String) = s.replaceFirstChar { it.uppercaseChar() }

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
