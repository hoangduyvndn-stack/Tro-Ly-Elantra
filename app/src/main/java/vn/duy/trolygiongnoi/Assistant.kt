package vn.duy.trolygiongnoi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        reply(AppConfig.fill("Dạ, {xung} đang nhớ mấy điều này về {goi}: ") + AppConfig.stripName(fs.joinToString(". ") { it.text.trimEnd('.') }) + ".")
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
                val convo = batch.joinToString("\n") { "Người lái: ${it.user}\nTrợ lý: ${it.ai.take(600)}" }
                val out = brainAsk("rút ghi nhớ", EXTRACT_SYSTEM.replace("{chu}", AppConfig.fill("{goi}")),
                    "Ghi nhớ đã có:\n$known\n\nĐoạn hội thoại mới:\n$convo", maxTokens = 200, geminiMs = 8000, localMs = 60_000)
                    ?: throw IllegalStateException("chưa có AI rảnh")
                out.lines().map { AppConfig.stripName(it.trim()) }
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

    /** Báo cho màn hình khi Elantra hiểu lại câu bị nghe nhầm (để hiện đúng câu đã hiểu). */
    var onHeard: ((String) -> Unit)? = null

    /**
     * Nhận câu nói. Nếu không khớp việc nào (có thể do nói nhanh, nghe nhầm), thử các cách nghe khác của bộ nhận giọng,
     * rồi nhờ E2B đoán lại câu đúng theo các việc anh hay dùng.
     */
    fun handle(utterance: String, alternatives: List<String> = emptyList()) {
        awaitingReply = false
        // Giữ lại đoạn đang đọc dở (cho lệnh "đọc nhầm rồi")
        heardDuring = speaker.recentSpeech(10_000)
        remaining = if (speaker.state == Speaker.State.PAUSED || speaker.state == Speaker.State.PLAYING) speaker.upcoming(400) else emptyList()
        cancel()
        // Vừa hỏi "… phải không anh?" về nơi đến: anh trả lời phải / không
        app.traffic.recentConfirm()?.let { c ->
            when (yesNo(utterance)) {
                true -> { app.traffic.acceptConfirm(); AiLog.add("Hỏi", utterance, "hiểu là: đúng nơi đến"); trafficSay { checkRoute(c.dest, c.from, c.ask, c.search) }; return }
                false -> {
                    app.traffic.rejectConfirm(); app.traffic.markMissing(c.dest, c.ask)
                    AiLog.add("Hỏi", utterance, "hiểu là: không đúng nơi đến")
                    askBack(AppConfig.fill("Dạ, {goi} nói thêm tên đường hoặc phường của ${c.dest} giúp {xung} nha.")); return
                }
                null -> app.traffic.rejectConfirm() // anh nói chuyện khác
            }
        }
        val webOn = AppConfig.bool("tra_cuu_mang")
        var route = routeName(utterance, newsMode, webOn, app.manual.loaded)
        // "Sai rồi": câu trước em hiểu sai → hỏi ý đúng, câu anh nói tiếp sẽ được nhớ thay cho câu cũ
        if (route == "wrong") { askWhatMeant(utterance); return }
        // "Kiểm tra lại (thông tin)" ngay sau một câu hỏi đường: hỏi lại đúng câu đó
        if (route == "retry") {
            val last = lastTraffic?.takeIf { System.currentTimeMillis() - it.at < 5 * 60_000 }
            AiLog.add("Hỏi", utterance, "hiểu là: " + if (last != null) "kiểm tra lại đường tới ${last.dest}" else "kiểm tra lại (chưa có câu trước)")
            if (last != null) { trafficSay { checkRoute(last.dest, last.from, last.ask, last.search) }; return }
            askBack(AppConfig.fill("Dạ, {goi} muốn {xung} kiểm tra lại chuyện gì ạ?")); return
        }
        wrongFrom?.let { (old, at) ->
            wrongFrom = null
            if (System.currentTimeMillis() - at < 90_000 && route != "stop" && route != "restart") learnMeaning(old, utterance)
        }
        lastHeardCmd = utterance to System.currentTimeMillis()
        // "Đường Nguyễn Tất Thành có kẹt không": hỏi một con đường (không phải nơi đến) → xem đường đó trên tuyến đang chạy
        if (route in setOf("llm", "traffic", "traffic_route", "traffic_when", "traffic_where") && destOf(utterance) == null && roadOf(utterance) != null &&
            Regex("\\b(ket|tac|un tac|dong xe|thong thoang|giao thong|the nao|ra sao)\\b").containsMatchIn(fold(utterance.lowercase()))) route = "traffic_road"
        // Vừa hỏi đường tới một nơi (trong 30 phút): "đoạn đường đó", "chỗ đó"... là nơi vừa hỏi
        recentDest()?.let { _ ->
            val n0 = fold(utterance.lowercase())
            if (destOf(utterance) == null && route in setOf("llm", "traffic", "traffic_when", "traffic_where")) {
                val jamWord = Regex("\\b(ket|tac|un tac|dong xe|thong thoang)\\b").containsMatchIn(n0)
                route = when {
                    DIST_Q.containsMatchIn(n0) -> "route_info"
                    jamWord && Regex("\\b(duong nao|doan nao|o dau|cho nao|ten duong|khuc nao)\\b").containsMatchIn(n0) -> "traffic_where"
                    jamWord && (TRAFFIC_WHEN.containsMatchIn(n0) || TRAFFIC_NEAREST.containsMatchIn(n0)) -> "traffic_when"
                    jamWord -> "traffic_route"
                    ROUTE_BEST.containsMatchIn(n0) -> "route_best"
                    else -> route
                }
            }
        }
        // Vừa hỏi lại "nói thêm tên đường hoặc phường": câu này là phần bổ sung cho nơi đến đó
        app.traffic.recentMissing()?.let { _ ->
            if (isClarification(utterance, route)) route = "place_clarify"
            else if (route != "llm") app.traffic.clearMissing() // anh đã hỏi chuyện khác: thôi chờ vị trí
        }
        pendingDest?.let { (ask, at) ->
            pendingDest = null
            if (System.currentTimeMillis() - at < 60_000 && route in setOf("llm", "where", "traffic") && utterance.split(Regex("\\s+")).size <= 10 &&
                !isQuestion(fold(utterance.lowercase()))) { pendingAsk = ask; route = "dest_answer" }
        }
        AiLog.add("Hỏi", utterance, "hiểu là: ${ROUTE_LABEL[route] ?: route}")
        domainOf(route)?.let { setMode(it, "lệnh rõ ràng") }
        if (route != "llm") { dispatch(route, utterance); return }
        // 1) Bộ nhận giọng thường trả về vài cách nghe: cách nào khớp một lệnh rõ ràng thì dùng
        alternatives.asSequence().drop(1).map { it.trim() }.filter { it.isNotBlank() && it != utterance }
            .map { it to routeName(it, newsMode, webOn) }.firstOrNull { it.second != "llm" }
            ?.let { (alt, r) ->
                AiLog.add("Bộ nghe", "chọn cách nghe khác khớp lệnh", "\"$utterance\" → \"$alt\"")
                onHeard?.invoke(alt); domainOf(r)?.let { setMode(it, "lệnh rõ ràng") }; dispatch(r, alt); return
            }
        // 2) Câu chưa rõ: nhờ Gemini (không có thì Gemma E4B) hiểu theo ngữ cảnh: đọc tin, đường đi hay trò chuyện
        if (!needsIntent(utterance)) { dispatch(route, utterance); return }
        onText("…")
        job = scope.launch {
            val intent = classify(utterance, alternatives)
            if (intent == null) { dispatch(route, utterance); return@launch }
            val (kind, text) = intent
            when (kind) {
                Mode.NEWS -> {
                    setMode(Mode.NEWS, "AI hiểu ý")
                    val r = routeName(text, newsMode = true, webOn = webOn)
                    if (text.isNotBlank() && domainOf(r) == Mode.NEWS) {
                        if (text != utterance) { AiLog.add("Hiểu ý", "đọc tin", "\"$utterance\" → \"$text\""); onHeard?.invoke(text) }
                        dispatch(r, text)
                    } else askBack(AppConfig.fill("Dạ, {goi} muốn nghe tin gì ạ? Tin mới nhất, tin theo chủ đề như game, phim, xe, hay tin số mấy?"))
                }
                Mode.TRAFFIC -> {
                    setMode(Mode.TRAFFIC, "AI hiểu ý")
                    val q = text.ifBlank { utterance }
                    if (q != utterance) { AiLog.add("Hiểu ý", "giao thông, đường đi", "\"$utterance\" → \"$q\""); onHeard?.invoke(q) }
                    val r = routeName(q, newsMode = false, webOn = webOn)
                    val nq = fold(q.lowercase())
                    val ask = if (ROUTE_BEST.containsMatchIn(nq)) Traffic.Ask.BEST else if (DIST_Q.containsMatchIn(nq)) Traffic.Ask.DISTANCE else Traffic.Ask.TRAFFIC
                    when {
                        domainOf(r) == Mode.TRAFFIC -> dispatch(r, q)
                        !app.traffic.hasKey -> reply(AppConfig.fill("Dạ, {goi} chưa nhập khoá Vietmap trong Cấu hình, mục Tra cứu mạng, nên {xung} chưa kiểm tra đường được ạ."))
                        destOf(q) != null || recentDest() != null -> trafficRoute(q, ask)
                        else -> askDest(ask)
                    }
                }
                Mode.CHAT -> { setMode(Mode.CHAT, "AI hiểu ý"); dispatch("llm", utterance) }
                null -> askBack(AppConfig.fill("Dạ, {xung} chưa rõ ý {goi}. {goi} muốn nghe tin tức, hỏi đường đi, hay trò chuyện ạ?"))
            }
        }
    }

    // ---------------- Chế độ của cuộc trò chuyện ----------------

    /** Đọc tin, giao thông và tìm đường, hay trò chuyện. Chọn theo câu đầu, xoá khi khởi động lại. */
    enum class Mode { NEWS, TRAFFIC, CHAT }
    @Volatile var mode: Mode? = null; private set

    /** Chọn chế độ từ mục Elantra trên xe (sau khi làm mới). Giao thông: câu anh nói tiếp là nơi muốn đến. */
    fun startMode(m: Mode) {
        setMode(m, "chọn trên màn hình xe")
        if (m == Mode.TRAFFIC) { pendingAsk = Traffic.Ask.TRAFFIC; pendingDest = Traffic.Ask.TRAFFIC to System.currentTimeMillis() }
    }

    private fun setMode(m: Mode, why: String) {
        if (mode == m) return
        AiLog.add("Chế độ", "${MODE_LABEL[m]} ($why)", if (mode == null) "bắt đầu cuộc trò chuyện" else "trước đó: ${MODE_LABEL[mode]}")
        mode = m
    }

    /** Câu chưa khớp lệnh nào: có cần nhờ AI phân loại không (đang trò chuyện mà câu không dính tới tin hay đường thì khỏi, cho nhanh). */
    private fun needsIntent(utterance: String): Boolean {
        if (!AppConfig.bool("doan_nghe_nham") || !brainReady) return false
        if (utterance.trim().split(Regex("\\s+")).size > 30) return false
        if (mode == Mode.CHAT) return INTENT_HINT.containsMatchIn(fold(utterance.lowercase()))
        return true
    }

    /** Gemini (không có thì E4B) xếp câu vào đọc tin / đường đi / trò chuyện, và viết lại câu cho rõ. null = AI không trả lời được. */
    private suspend fun classify(utterance: String, alternatives: List<String>): Pair<Mode?, String>? {
        val others = alternatives.drop(1).filter { it.isNotBlank() && it != utterance }.take(3)
        val prompt = buildString {
            append("Chế độ hiện tại của cuộc trò chuyện: ").append(mode?.let { MODE_LABEL[it] } ?: "chưa chọn (câu đầu tiên)").append("\n")
            if (mode == Mode.NEWS && currentList.isNotEmpty())
                append("Các tin vừa đọc:\n").append(currentList.take(8).mapIndexed { i, a -> "${i + 1}. ${a.title.take(90)}" }.joinToString("\n")).append("\n")
            if (mode == Mode.TRAFFIC) recentDest()?.let { append("Nơi vừa hỏi đường: ").append(it).append("\n") }
            append("Câu người lái vừa nói (nhận dạng giọng nói, giọng miền Trung, có thể bị nghe nhầm): \"").append(utterance).append("\"\n")
            if (others.isNotEmpty()) append("Các cách nghe khác: ").append(others.joinToString(" | ") { "\"$it\"" }).append("\n")
            append(INTENT_RULES)
        }
        val wait = AppConfig.int("gemini_cho_ms", 2500).toLong().coerceIn(1000, 15000)
        val out = brainAsk("hiểu ý câu nói", INTENT_SYSTEM, prompt, 80, wait, 15_000) ?: return null
        return parseIntent(out)
    }

    private fun dispatch(route: String, utterance: String) {
        val q = utterance.trim().lowercase()
        val n = fold(q)
        val nn = newsNeutral(n)
        val num = articleNumber(q)
        when (route) {
            "stop" -> newsMode = false // đã dừng đọc ở cancel()
            "restart" -> restart()
            "remember" -> rememberFact(REMEMBER.find(q)!!.groupValues.last())
            "forget" -> forgetFact(FORGET.find(n)!!.groupValues[1])
            "instruction" -> rememberInstruction(utterance)
            "recall" -> recallFacts()
            "music" -> reply(AppConfig.text("nhac_chua_co"))
            "navigate" -> navigate(utterance)
            "where" -> whereAmI(speed = false)
            "speed" -> whereAmI(speed = true)
            "list_apps" -> listApps()
            "open_app" -> openApp(OPEN_APP.find(q)!!.groupValues.last())
            "weather" -> { newsMode = false; webAnswer(utterance, Web.WEATHER) }
            "manual" -> { newsMode = false; manualAnswer(utterance) }
            "traffic" -> {
                newsMode = false
                // Có Vietmap thì chỉ một cách kiểm tra đường: theo tuyến. Chưa biết đi đâu thì hỏi lại (không đọc tin giao thông chung chung)
                if (!app.traffic.hasKey) webAnswer(utterance, Web.TRAFFIC)
                else if (recentDest() != null || destOf(utterance) != null) trafficRoute(utterance, Traffic.Ask.TRAFFIC)
                else askDest(Traffic.Ask.TRAFFIC)
            }
            "traffic_route" -> { newsMode = false; trafficRoute(utterance, Traffic.Ask.TRAFFIC) }
            "route_info" -> { newsMode = false; trafficRoute(utterance, Traffic.Ask.DISTANCE) }
            "route_best" -> { newsMode = false; trafficRoute(utterance, Traffic.Ask.BEST) }
            "place_clarify" -> { newsMode = false; clarifyPlace(utterance) }
            "dest_answer" -> {
                newsMode = false
                val d = utterance.trim().trimEnd('.', '?', '!').replace(Regex("(?i)^(dạ|ờ|ừ|à|vâng|đi|tới|đến|về|ra|vào|anh|tôi|muốn|đi tới|đi đến|đi về)\\s+"), "")
                    .replace(Regex("(?i)^(đi tới|đi đến|đi về|tới|đến|về|ra|vào)\\s+"), "").trim()
                val ask = pendingAsk
                trafficSay { checkRoute(d, null, ask) }
            }
            "traffic_road" -> {
                newsMode = false
                val road = roadOf(utterance)!!
                when {
                    !app.traffic.hasKey -> webAnswer(utterance, Web.TRAFFIC)
                    recentDest() != null -> trafficSay { app.traffic.roadJam(road) }
                    else -> askDest(Traffic.Ask.TRAFFIC)
                }
            }
            "traffic_when" -> { newsMode = false; if (app.traffic.hasKey) trafficSay { app.traffic.whenJam() } else webAnswer(utterance, Web.TRAFFIC) }
            "traffic_where" -> { newsMode = false; if (app.traffic.hasKey) trafficSay { app.traffic.whereJam() } else webAnswer(utterance, Web.TRAFFIC) }
            "refresh" -> refreshNews()
            "more" -> moreNews()
            "summarize" -> readFromList(num!! - 1, summary = true)
            "full" -> readFull(num)
            "misread" -> reportMisread(utterance)
            "next" -> readFromList(lastArticle + 1)
            "number" -> readFromList(num!! - 1)
            "pick" -> pickArticle(utterance)
            "topic" -> topicNews(utterance)
            "headlines" -> readHeadlines()
            "live" -> { newsMode = false; webAnswer(utterance, Web.LIVE) }
            else -> {
                newsMode = false
                // Chốt chặn: câu về đường đi / kẹt xe / quãng đường không được để AI tự trả lời khi chưa có dữ liệu bản đồ Vietmap
                if (app.traffic.hasKey && ROUTEISH.containsMatchIn(n)) {
                    AiLog.add("Elantra", "câu hỏi về đường đi: dùng dữ liệu Vietmap, không để AI tự trả lời", "")
                    if (recentDest() != null || destOf(utterance) != null)
                        trafficRoute(utterance, if (ROUTE_BEST.containsMatchIn(n)) Traffic.Ask.BEST else Traffic.Ask.TRAFFIC)
                    else askDest(if (ROUTE_BEST.containsMatchIn(n)) Traffic.Ask.BEST else if (DIST_Q.containsMatchIn(n)) Traffic.Ask.DISTANCE else Traffic.Ask.TRAFFIC)
                    return
                }
                askLlm(utterance, withNews = Regex("\\b(tin|bao|thoi su)\\b").containsMatchIn(nn))
            }
        }
    }

    /** "Khởi động lại": quên hết ngữ cảnh đang có (tin vừa đọc, chủ đề, nơi đến, câu đang hỏi lại, hội thoại AI), như vừa mở app. */
    private fun restart() {
        resetContext()
        reply(AppConfig.fill("Dạ, đã khởi động lại."))
    }

    /** Xoá ngữ cảnh như "khởi động lại" nhưng không nói gì (nút lùi trên vô lăng). */
    fun resetContext() {
        mode = null
        currentList = emptyList(); shortTitles = emptyMap(); newsMode = false; lastArticle = -1
        shown.clear(); topicLabel = null; topicPool = emptyList(); remaining = emptyList(); heardDuring = ""; pendingDest = null; awaitingReply = false
        app.traffic.reset()
        app.gemini.reset()
        app.llmFast.resetConversation(); app.llmSmart.resetConversation()
        AiStatus.ok(app)
        AiLog.add("Elantra", "khởi động lại: xoá ngữ cảnh hội thoại", "")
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

    /** AI chính (Gemini, không có thì E4B) tách nhanh địa danh và từ khoá tìm kiếm từ câu hỏi. */
    private suspend fun extractQuery(utterance: String): Pair<String?, String> {
        runCatching {
            val out = brainAsk("phân tích câu hỏi", FAST_SYSTEM_PLAIN,
                "Câu hỏi của người lái: \"$utterance\"\nTrả về đúng 2 dòng:\nNOI: <địa danh, tên đường hoặc khu vực được nhắc tới; nếu không có ghi KHONG>\nTIM: <truy vấn tìm kiếm ngắn gọn bằng tiếng Việt>",
                maxTokens = 60, geminiMs = 2500, localMs = 8000) ?: throw IllegalStateException()
            val place = Regex("(?im)^\\s*NOI:\\s*(.+)$").find(out)?.groupValues?.get(1)?.trim()
                ?.takeUnless { fold(it.lowercase()).startsWith("khong") || it.isBlank() }
            val query = Regex("(?im)^\\s*TIM:\\s*(.+)$").find(out)?.groupValues?.get(1)?.trim()
            if (!query.isNullOrBlank()) return place to query
        }
        val place = Regex("(?:ở|tại|khu vực|vùng|đường|quận|huyện|tỉnh|thành phố)\\s+([\\p{L}0-9 .]+)").find(utterance.lowercase())
            ?.groupValues?.get(1)?.replace(Regex("\\b(thế nào|ra sao|hôm nay|bây giờ|không|có|như thế nào).*$"), "")?.trim()
        return place?.ifBlank { null } to utterance
    }

    // ---------------- Kẹt xe theo tuyến (Google Routes API) ----------------

    /** Nơi vừa hỏi đường (trong 30 phút), cho câu hỏi tiếp kiểu "đoạn đường đó". */
    private fun recentDest(): String? = app.traffic.lastTrip?.takeIf { System.currentTimeMillis() - it.at < 30 * 60_000 }?.dest

    /**
     * Câu hỏi về đường đi: luôn tính từ chỗ anh đang đứng tới nơi anh muốn đến (anh là người lái xe).
     * Chỉ khi nói "từ A đến B" mới tính giữa A và B.
     */
    private fun trafficRoute(utterance: String, ask: Traffic.Ask) {
        if (!app.traffic.hasKey) {
            if (ask == Traffic.Ask.TRAFFIC) webAnswer(utterance, Web.TRAFFIC) else askLlm(utterance, withNews = false)
            return
        }
        val from = originOf(utterance)
        val dest = destOf(utterance) ?: recentDest()
        trafficSay {
            val d = dest ?: extractQuery(utterance).first
            if (d.isNullOrBlank()) { pendingDest = ask to System.currentTimeMillis(); AppConfig.fill("Dạ, {goi} muốn đi tới đâu ạ?") }
            else checkRoute(d, from, ask)
        }
    }

    /** "Chung cư Ori Garden ở phường Hải Vân": tìm lại nơi vừa không thấy, kèm khu vực anh nói thêm. */
    private fun clarifyPlace(utterance: String) {
        val (dest, ask) = app.traffic.recentMissing() ?: run { askLlm(utterance, withNews = false); return }
        val search = clarifiedQuery(dest, utterance)
        AiLog.add("Elantra", "tìm lại “$dest” với thông tin anh nói thêm", "tìm: $search")
        app.traffic.clearMissing() // chỉ ghép một lần, không quanh quẩn mãi một nơi
        trafficSay { checkRoute(dest, null, ask, search).also { app.traffic.clearMissing() } }
    }

    private fun trafficSay(block: suspend () -> String) {
        speaker.begin(streaming = true)
        onText(AppConfig.fill("Dạ, {xung} kiểm tra đường liền…"))
        job = scope.launch {
            val text = runCatching { block() }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                AppConfig.fill("Dạ, {xung} chưa kiểm tra được đường lúc này ạ.")
            }
            AiLog.add("Trả lời", text)
            // Không tìm ra nơi đến / chưa biết đi đâu: chờ anh nói thêm
            if (app.traffic.recentMissing() != null || app.traffic.recentConfirm() != null || text.endsWith("đi tới đâu ạ?")) awaitingReply = true
            onText(text); speaker.append(text); speaker.endStream()
        }
    }

    private fun webAnswer(utterance: String, kind: Web) {
        val intro = when (kind) {
            Web.WEATHER -> null
            Web.TRAFFIC -> AppConfig.fill("Dạ, {xung} xem tình hình giao thông liền.")
            Web.LIVE -> null
        }
        askLlm(utterance, withNews = false, fresh = true, intro = intro, timeLead = kind == Web.WEATHER, fetch = {
            val (place, query) = extractQuery(utterance)
            when (kind) {
                Web.WEATHER -> tools.weather(place)
                Web.TRAFFIC -> {
                    val where = place ?: tools.currentLocation()?.let { tools.placeName(it) } ?: AppConfig.raw("vi_tri_mac_dinh")
                    val n = tools.news("$where (kẹt xe OR ùn tắc OR tai nạn OR giao thông OR ngập)", window = "1d")
                    val w = tools.search("$query giao thông hôm nay", readPages = 1)
                    "Khu vực: $where\nTin giao thông trong 24 giờ qua:\n${n.ifBlank { "(không thấy tin nào)" }}\n\nKết quả tìm kiếm:\n$w\n" +
                        "(Ghi chú cho trợ lý: không có dữ liệu kẹt xe trực tiếp từng phút; nếu cần, gợi ý người lái nói \"chỉ đường tới…\" để mở Google Maps xem giao thông trực tiếp.)"
                }
                Web.LIVE -> {
                    val w = tools.search(query)
                    val n = tools.news(query, limit = 5)
                    "Kết quả tìm kiếm:\n$w\n\nTin mới liên quan:\n$n"
                }
            }
        })
    }

    // ---------------- Sổ tay xe ----------------

    /**
     * Hỏi về chiếc xe: catalogue + sổ tay anh đã nạp, cùng lúc tra trên mạng (nếu bật tra cứu mạng) để bổ sung và đối chiếu.
     * Thông số: catalogue trước, sổ tay sau, mạng sau cùng; lệch nhau thì nói rõ. Không có gì thì trả lời theo hiểu biết chung và nói rõ.
     */
    private fun manualAnswer(utterance: String) {
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch {
            val n = fold(utterance.lowercase())
            val webOn = AppConfig.bool("tra_cuu_mang")
            val askedWeb = WEB_ASK.containsMatchIn(n)
            // Tra mạng chạy song song với tìm trong sách; chậm quá thì bỏ (anh đang lái)
            val web = if (webOn && askedWeb) async {
                withTimeoutOrNull(15_000L) {
                    runCatching { tools.search(ManualStore.webQuery(utterance), readPages = 1) }.getOrNull()
                }
            } else null
            val waiter = if (web != null) launch { delay(WAIT_MS); speaker.append(AppConfig.fill(WAIT_PHRASE)) } else null
            val query = ManualStore.expand(utterance)
            val hits = withContext(Dispatchers.Default) { app.manual.search(query, 5) }
            val book = hits.takeIf { it.isNotEmpty() && it[0].score >= 2.0 }.orEmpty()
            AiLog.add("Sổ tay", "tìm: $query", hits.joinToString(", ") { "trang ${it.chunk.page} (%.1f)".format(it.score) }.ifBlank { "không thấy đoạn nào" })
            val webText = web?.await()?.takeIf { it.isNotBlank() }?.take(3000)
            if (web != null) AiLog.add("Tra mạng", if (webText == null) "không có kết quả (hoặc quá lâu)" else "có kết quả để đối chiếu", webText?.take(300).orEmpty())
            val wait = AppConfig.int("gemini_cho_ms", 2500).toLong().coerceIn(8000, 15000)
            val ask = "Câu hỏi của chủ xe (nhận dạng giọng nói, có thể nghe nhầm): \"$utterance\""
            var text: String? = null
            if (book.isNotEmpty() || webText != null) {
                fun prompt(bookBudget: Int, k: Int, webBudget: Int) = buildString {
                    if (book.isNotEmpty()) append("Đoạn trích sổ tay và catalogue:\n").append(ManualStore.context(book.take(k), bookBudget))
                    else append("Sổ tay và catalogue không có đoạn nào về câu này.\n\n")
                    if (webText != null) append("Kết quả tìm trên mạng:\n").append(webText.take(webBudget)).append("\n\n")
                    append(ask)
                }
                val out = brainAsk("sổ tay xe" + if (webText != null) " + mạng" else "", ManualStore.SYSTEM, prompt(6000, 5, 3000), 280, wait, 40_000,
                    localPrompt = prompt(3000, 3, 1200))?.trim()
                text = when {
                    out.isNullOrBlank() -> if (book.isEmpty()) null else AppConfig.fill("Dạ, {xung} chưa hỏi được AI, nhưng " +
                        (if (book[0].chunk.priority) "catalogue có nói về việc này" else "sổ tay nói về việc này ở trang ${book[0].chunk.page}") +
                        (if (book[0].chunk.title.isNotBlank()) ", mục ${book[0].chunk.title.lowercase()}" else "") + " ạ.")
                    out.contains(ManualStore.NOT_IN_BOOK) -> null
                    else -> out
                }
            }
            if (text == null) {
                val general = brainAsk("hỏi về xe (ngoài sổ tay)", ManualStore.GENERAL_SYSTEM, ask, 220, wait, 30_000)?.trim()
                text = general?.takeIf { it.isNotBlank() } ?: AppConfig.fill("Dạ, sổ tay của xe không nói về chuyện này ạ.")
            }
            waiter?.cancel()
            onText(text); speaker.append(ManualStore.speakablePages(text)); speaker.endStream()
        }
    }

    // ---------------- GPS & ứng dụng khác ----------------

    private val launcher by lazy { AppLauncher(app) }

    private fun whereAmI(speed: Boolean) {
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch {
            val loc = tools.gpsFix()
            AiLog.add("GPS", if (loc == null) "không lấy được vị trí" else "vị trí của anh", loc?.let { gpsDetail(it) }.orEmpty() +
                if (!tools.hasFineLocation()) ", chỉ có quyền vị trí gần đúng" else "")
            val text = if (loc == null) AppConfig.fill("Dạ, {xung} chưa lấy được vị trí. {goi} kiểm tra giúp {xung} đã bật GPS và cho app quyền vị trí chưa ạ.")
            else if (speed) {
                val kmh = if (loc.hasSpeed()) Math.round(loc.speed * 3.6) else null
                if (kmh == null) AppConfig.fill("Dạ, GPS chưa đo được tốc độ, {goi} đợi xe chạy thêm chút nha.")
                else AppConfig.fill("Dạ, xe đang chạy khoảng $kmh ki lô mét một giờ ạ.") +
                    if (kmh > 100) AppConfig.fill(" {goi} chạy chậm lại chút cho an toàn nha.") else ""
            } else {
                val addr = tools.addressOf(loc) ?: tools.placeName(loc)
                val rough = !tools.hasFineLocation() || (loc.hasAccuracy() && loc.accuracy > 150)
                AppConfig.fill(if (rough) "Dạ, {goi} đang ở khoảng gần $addr ạ." else "Dạ, {goi} đang ở $addr ạ.") +
                    if (!tools.hasFineLocation()) AppConfig.fill(" {goi} đang chỉ cho app vị trí gần đúng, muốn chính xác thì vào cài đặt app, mục Vị trí, bật Vị trí chính xác nha.")
                    else if (rough) AppConfig.fill(" Sóng GPS đang yếu nên có thể lệch vài trăm mét.") else ""
            }
            onText(text); speaker.append(text); speaker.endStream()
        }
    }

    private fun gpsDetail(l: android.location.Location) = "%.5f, %.5f (±%d m)".format(
        l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy.toInt() else -1)

    private fun secs(t0: Long) = "%.1f giây".format((System.currentTimeMillis() - t0) / 1000.0)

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


    /**
     * Việc nhỏ cho AI chính: Gemini trước (câu hỏi riêng, không lẫn hội thoại), lỗi hoặc quá [geminiMs] thì Gemma E4B
     * (hoặc mô hình quản gia đang bật). Trả null nếu không AI nào làm được kịp. Ghi nhật ký AI nào làm, mất bao lâu.
     */
    private suspend fun brainAsk(what: String, system: String, prompt: String, maxTokens: Int, geminiMs: Long, localMs: Long, localPrompt: String = prompt): String? {
        val local = app.butler
        val localName = AiStatus.nameOf(app, local)
        if (app.gemini.usable) {
            val t0 = System.currentTimeMillis()
            try {
                val out = app.gemini.oneShot(system, prompt, maxTokens, geminiMs)
                AiLog.add("Gemini", what, "${secs(t0)}: ${out.replace('\n', ' ').take(140)}")
                AiStatus.ok(app)
                return out
            } catch (e: GeminiClient.Failed) {
                AiLog.add("Gemini", "$what: không được, chuyển sang $localName", e.message.orEmpty())
                AiStatus.fellBack(localName)
            }
        }
        if (local.state.value !is LlmManager.State.Ready) return null
        val t1 = System.currentTimeMillis()
        return try {
            withTimeoutOrNull(localMs) { local.oneShot(system, localPrompt, maxTokens = maxTokens) }
                .also { AiLog.add(localName, if (it == null) "$what: quá lâu, bỏ qua" else what, "${secs(t1)}: ${it?.replace('\n', ' ')?.take(140).orEmpty()}") }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            AiLog.add(localName, "$what bị lỗi", t.message.orEmpty()); null
        }
    }

    /**
     * Việc nhỏ về tin (chọn tin, rút gọn tiêu đề, tìm bài anh muốn): Gemini trước, không có thì Gemma E4B.
     * [local] = false: không có Gemini thì bỏ qua luôn (việc phụ, không đáng chờ E4B mấy giây khi đang lái).
     */
    private suspend fun fastAsk(what: String, prompt: String, maxTokens: Int, local: Boolean = true): String {
        val wait = AppConfig.int("gemini_cho_ms", 2500).toLong().coerceIn(1000, 15000)
        if (!local && !app.gemini.usable) throw IllegalStateException("không có Gemini")
        return brainAsk(what, FAST_SYSTEM, prompt, maxTokens, wait, if (local) 20_000 else 1) ?: throw IllegalStateException("không có AI")
    }
    /** Có AI hiểu ngữ cảnh (Gemini hoặc E4B) để nhờ không. */
    private val brainReady get() = app.gemini.usable || app.butler.state.value is LlmManager.State.Ready
    private val fastReady get() = brainReady

    private fun headlineCount() = AppConfig.int("so_tieu_de", 5).coerceIn(1, 30)
    /** Tin mới nhất chưa nghe quá nửa bài. */
    private fun pool() = app.news.articles.filter { !ReadTracker.isRead(it.link) }.take(POOL)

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

    /** Tin đã đọc cho anh trong lượt này (để "tìm tin khác" không lặp lại). */
    private val shown = mutableSetOf<String>()
    /** Chủ đề đang nghe (null = tin chung) và toàn bộ tin hợp chủ đề đó, đã lọc. */
    private var topicLabel: String? = null
    private var topicPool: List<Article> = emptyList()

    private fun unseen(list: List<Article>) = list.filter { it.link !in shown }

    /** "Hãy đọc tin tức": 5 tin mới, xáo ngẫu nhiên, ưu tiên hợp gu (E2B chọn), không lặp tin đã đọc. */
    private fun readHeadlines(more: Boolean = false) {
        if (noNewsReply()) return
        topicLabel = null
        val count = headlineCount()
        var fresh = unseen(pool())
        if (fresh.size < count) { shown.clear(); fresh = pool() } // đã nghe hết: quay vòng lại
        // Lấy ngẫu nhiên trong các tin mới nhất để mỗi lần nghe một khác
        val candidates = fresh.take(maxOf(count * 4, 20)).shuffled()
        val intro = if (more) AppConfig.fill("Dạ, thêm ${minOf(count, candidates.size)} tin khác nè {goi}.")
            else AppConfig.text("tin_mo_dau", "n" to minOf(count, candidates.size))
        if (!app.gemini.usable || !AppConfig.bool("chon_tin_theo_so_thich")) {
            speakList(candidates.take(count), intro, header = "Tin mới")
            return
        }
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch {
            val picked = runCatching {
                val prompt = "Sở thích của người lái:\n${interests()}\n\nDanh sách tin:\n${numbered(candidates)}\n\n" +
                    "Chọn đúng $count tin hay và hợp sở thích nhất, đa dạng chủ đề và nguồn, tránh trùng nội dung. " +
                    "Chỉ trả về các số thứ tự, cách nhau bằng dấu phẩy."
                parseNumbers(fastAsk("chọn lọc tin theo sở thích", prompt, 60, local = false), candidates.size)
            }.getOrDefault(emptyList())
            val chosen = (picked.map { candidates[it - 1] } + candidates).distinct().take(count)
            speakListSuspend(chosen, intro, header = "Tin mới")
        }
    }

    /** "Tìm tin khác": thêm 5 tin chưa nghe, cùng chủ đề nếu đang nghe theo chủ đề. */
    private fun moreNews() {
        if (noNewsReply()) return
        val label = topicLabel
        if (label == null) { readHeadlines(more = true); return }
        val next = unseen(topicPool).take(headlineCount())
        if (next.isEmpty()) {
            reply(AppConfig.fill("Dạ, tin về $label {xung} đọc hết rồi ạ. {goi} muốn nghe tin chung, hay nói cập nhật tin để {xung} lấy tin mới?"))
            return
        }
        speakList(next, AppConfig.fill("Dạ, thêm ${next.size} tin $label nữa nè."), header = "Tin $label (còn ${unseen(topicPool).size - next.size} tin chưa đọc)")
    }

    /**
     * "Đọc tin game giảm giá": tách câu thành các thẻ [game] + [giảm giá], lấy bài khớp ĐỦ mọi thẻ (thẻ đã gắn sẵn lúc tải tin),
     * mới nhất trước, bỏ bài đã nghe quá nửa. Câu không tách được thẻ nào thì E2B hiểu giúp, cuối cùng mới để E2B lọc từng tin.
     */
    private fun topicNews(utterance: String) {
        if (noNewsReply()) return
        val all = app.news.articles
        var q = NewsTags.parseQuery(utterance)
        speaker.begin(streaming = true)
        onText("Đang lọc tin trong ${all.size} tin…")
        job = scope.launch {
            // Câu chung chung ("đọc cho tôi một số tin tức mới nhất") không có chủ đề nào: đọc tin mới
            if (q.isEmpty) { AiLog.add("Lọc tin", "không có chủ đề cụ thể, đọc tin mới", ""); speaker.endStream(); readHeadlines(); return@launch }
            val m = NewsTags.match(q, all)
            var matched = m.list
            var byAi = false
            // E2B đọc từng tiêu đề chỉ khi không tách được thẻ nào; đã có thẻ mà không có tin thì nói thật là chưa có
            if (matched.isEmpty() && q.isEmpty && fastReady) { matched = runCatching { aiFilter(utterance, all.take(60)) }.getOrDefault(emptyList()); byAi = matched.isNotEmpty() }
            val label = (if (m.exact) q else m.used).label.ifBlank { topicName(utterance).removePrefix("về ") }
            val unread = matched.count { !ReadTracker.isRead(it.link) }
            val fresh = matched // bài đã đọc vẫn còn nhưng xếp sau cùng
            AiLog.add("Lọc tin", "thẻ: ${q.label.ifBlank { "(không rõ)" }}, khớp ${matched.size} tin",
                (if (byAi) "E2B lọc từng tin" else if (m.exact) "khớp đủ mọi thẻ" else "không có tin khớp đủ, nới thành: ${m.used.label}") +
                    "; chưa nghe: $unread; " + fresh.take(5).joinToString(" | ") { "${it.title.take(40)} [${(it.cats + it.tags).joinToString(", ")}]" })
            if (matched.isEmpty()) {
                speaker.append(AppConfig.fill("Dạ, hiện chưa có tin nào về $label. {goi} nói cập nhật tin để {xung} lấy thêm nha."))
                onText(AppConfig.fill("Chưa có tin nào về $label."))
                speaker.endStream()
                return@launch
            }
            val allRead = unread == 0
            topicLabel = label
            topicPool = fresh
            val first = fresh.take(headlineCount())
            val intro = if (allRead) AppConfig.fill("Dạ, ${matched.size} tin về $label {goi} nghe hết rồi, {xung} đọc lại ${first.size} tin gần nhất nha.")
                else if (m.exact || byAi) AppConfig.fill("Dạ, có $unread tin $label chưa nghe, {xung} đọc ${first.size} tin mới nhất nha.")
                else AppConfig.fill("Dạ, chưa có tin nào về ${q.label}. {xung} đọc ${first.size} tin $label mới nhất thay nha.")
            speakListSuspend(first, intro, header = "Tin $label: ${fresh.size} tin, mới nhất trước")
        }
    }

    /** Cách cuối: E2B đọc từng tiêu đề trong các tin mới nhất để tìm đúng ý anh. */
    private suspend fun aiFilter(utterance: String, list: List<Article>): List<Article> =
        list.chunked(20).flatMap { chunk ->
            val prompt = "Người lái muốn: \"$utterance\"\nDanh sách tin:\n${numbered(chunk)}\n\n" +
                "Liệt kê TẤT CẢ số thứ tự các tin đúng chủ đề người lái muốn (đúng nội dung, không chỉ trùng chữ). " +
                "Chỉ trả về các số cách nhau bằng dấu phẩy. Không có tin nào thì trả về 0."
            parseNumbers(fastAsk("lọc tin theo chủ đề", prompt, 80), chunk.size).map { chunk[it - 1] }
        }.sortedByDescending { it.time }

    /** Tên chủ đề ngắn để nói và hiện lên màn hình ("công nghệ", "xe hơi", "GTA"...). */
    private fun topicName(utterance: String): String {
        val q = utterance.trim().trimEnd('.', '?', '!')
        val m = Regex("(?i)(?:chủ đề|về|liên quan(?: đến| tới)?|tin)\\s+(.+)$").find(q)?.groupValues?.get(1)?.trim().orEmpty()
        val cleaned = m.replace(Regex("(?i)^(chủ đề|về|tức|mới nhất|mới)\\s+"), "").replace(Regex("(?i)\\s+(đi|nha|nhé|giúp anh|cho anh)$"), "").trim()
        return if (cleaned.isBlank()) "theo chủ đề" else "về $cleaned"
    }


    /** "Tôi chọn bài về GTA": E2B tìm bài khớp trong danh sách vừa đọc (rồi tới toàn bộ tin). */
    private fun pickArticle(utterance: String) {
        if (noNewsReply()) return
        if (!fastReady) { askLlm(utterance, withNews = true); return }
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch {
            val idx = runCatching {
                val list = currentList.ifEmpty { pool() }
                val prompt = "Danh sách tin:\n${numbered(list)}\n\nNgười lái nói: \"$utterance\"\n" +
                    "Người lái muốn nghe tin số mấy? Chỉ trả về đúng một số. Nếu không khớp tin nào thì trả về 0."
                val n = parseNumbers(fastAsk("chọn bài anh muốn nghe", prompt, 8), list.size).firstOrNull()
                if (n != null) list[n - 1] else null
            }.getOrNull()
            if (idx == null) {
                awaitingReply = true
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
        if (long.isEmpty() || !app.gemini.usable) return
        runCatching {
            val prompt = "Rút gọn mỗi tiêu đề sau còn dưới $MAX_TITLE_WORDS từ, giữ ý chính, viết tự nhiên để đọc to. " +
                "Mỗi dòng đúng dạng: số. tiêu đề rút gọn\n" + numbered(long, withSource = false)
            val out = fastAsk("rút gọn tiêu đề dài", prompt, 50 * long.size, local = false)
            val map = shortTitles.toMutableMap()
            Regex("(?m)^\\s*(\\d{1,2})[.):-]\\s*(.+)$").findAll(out).forEach { m ->
                val i = m.groupValues[1].toInt() - 1
                val t = m.groupValues[2].trim()
                if (i in long.indices && t.length > 5) map[long[i].link] = t
            }
            shortTitles = map
        }
    }

    private fun speakList(list: List<Article>, intro: String, header: String = "Tin") {
        speaker.begin(streaming = true)
        onText("…")
        job = scope.launch { speakListSuspend(list, intro, header) }
    }

    private suspend fun speakListSuspend(list: List<Article>, intro: String, header: String = "Tin") {
        shorten(list)
        currentList = list
        list.forEach { shown += it.link }
        speakListNow(list, intro, header)
        // Trong lúc đọc tiêu đề, E2B tóm tắt sẵn các bài này (chạy nền, anh chọn bài là có ngay)
        digestJob?.cancel()
        digestJob = app.scope.launch { runCatching { app.tagger.digest(list) } }
    }
    private var digestJob: Job? = null

    private fun speakListNow(list: List<Article>, intro: String, header: String) {
        AiLog.add("Trả lời", "đọc ${list.size} tin: " + list.joinToString(" | ") { "${it.source}: ${it.title.take(40)}" })
        lastArticle = -1
        newsMode = true
        val withSource = AppConfig.bool("doc_ten_bao")
        val spoken = StringBuilder(intro).append(' ')
        val screen = StringBuilder(header).append('\n')
        list.forEachIndexed { i, a ->
            val title = (shortTitles[a.link] ?: a.title).trimEnd('.')
            spoken.append("Tin số ${i + 1}").append(if (withSource) ", ${a.source}: " else ": ").append(title).append(". ")
            screen.append("\n${i + 1}. ").append(title).append("  (${a.source})")
        }
        val end = AppConfig.text("tin_ket")
        spoken.append(end)
        screen.append("\n\nNói “tin số mấy” để nghe kỹ, hoặc “tìm tin khác”.")
        onText(screen.toString())
        speaker.markNews()
        speaker.append(spoken.toString())
        speaker.endStream()
    }

    private fun readFromList(index: Int, summary: Boolean = false) {
        val list = currentList.ifEmpty { app.news.articles }
        if (index !in list.indices) {
            reply(if (list.isEmpty()) AppConfig.text("chua_co_tin")
                else AppConfig.fill("Dạ không có tin số ${index + 1}, danh sách có ${list.size} tin thôi ạ."))
            return
        }
        lastArticle = index
        speakArticle(list[index], index + 1, continueStream = false, forceSummary = summary)
    }

    private fun speakArticle(a0: Article, number: Int?, continueStream: Boolean, full: Boolean = false, forceSummary: Boolean = false) {
        newsMode = true
        val a = app.news.articles.firstOrNull { it.link == a0.link } ?: a0 // bản mới nhất (có thể đã có tóm tắt)
        val content = (if (forceSummary) Reading.summary(a) else Reading.textFor(a, full)).ifBlank { "Bài này không lấy được nội dung." }
        val isSummary = !full && (forceSummary || Reading.summaryFirst()) && content.length < Reading.fullText(a).length - 80
        val intro = if (number != null) AppConfig.text("tin_mo_bai", "i" to number, "nguon" to a.source)
            else AppConfig.fill("Dạ, theo ${a.source}.")
        val hint = if (isSummary && summaryHints++ < 2) " " + AppConfig.fill("Muốn nghe cả bài thì {goi} nói: đọc hết bài.") else ""
        val text = if (full) AppConfig.fill("Dạ, {xung} đọc toàn bộ bài. ") + content else "$intro ${a.title.trimEnd('.')}. $content$hint"
        AiLog.add("Đọc bài", (if (full) "toàn bộ: " else if (isSummary) "tóm tắt: " else "cả bài (bài ngắn): ") + a.title.take(60),
            (if (isSummary) (if (a.digest.isNotBlank()) "tóm tắt của AI" else "3 câu đầu bài") else "${content.length} ký tự") +
                " · dự kiến ${ReadTracker.estimateSec(content)} giây")
        ReadTracker.arm(a, content)
        speaker.markNews()
        if (continueStream) { onText(text); speaker.append(text); speaker.endStream() } else reply(text, log = false)
    }
    private var summaryHints = 0

    /** "Đọc hết bài" / "đọc toàn bộ bài số 2": đọc nguyên bài, không tóm tắt. */
    private fun readFull(num: Int?) {
        val list = currentList.ifEmpty { app.news.articles }
        val a = if (num != null) list.getOrNull(num - 1) else ReadTracker.current
        if (a == null) { askBack(AppConfig.fill("Dạ, {goi} muốn nghe hết bài nào ạ? {goi} nói số thứ tự giúp {xung} nha.")); return }
        if (num != null) lastArticle = num - 1
        speakArticle(a, num, continueStream = false, full = true)
    }

    /** "Đọc nhầm rồi": ghi lại đoạn vừa đọc vào lịch sử để chỉnh bộ lọc, rồi đọc tiếp phần còn lại. */
    private fun reportMisread(utterance: String) {
        val a = ReadTracker.current
        AiLog.add("Báo đọc nhầm", "anh báo đọc nhầm: \"$utterance\"",
            "bài: ${a?.title?.take(60) ?: "(không rõ)"} ${a?.link.orEmpty()}; đoạn vừa đọc: ${heardDuring.take(600)}")
        val rest = remaining
        val ack = AppConfig.fill("Dạ, {xung} ghi lại đoạn đó để sửa bộ lọc rồi.")
        if (rest.isEmpty()) { reply(ack); return }
        onText(ack)
        speaker.begin(streaming = true)
        speaker.append(ack + " " + AppConfig.fill("{xung} đọc tiếp nha."))
        rest.forEach { speaker.append(it) }
        speaker.endStream()
    }
    /** Đoạn đang đọc lúc anh vừa nói, và các câu chưa đọc tới. */
    private var heardDuring = ""
    private var remaining: List<String> = emptyList()


    private fun refreshNews() {
        reply(AppConfig.text("dang_tai_tin"))
        shown.clear(); topicLabel = null; topicPool = emptyList()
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
        timeLead: Boolean = false,
        fetch: (suspend () -> String)? = null,
    ) {
        // Trò chuyện / quản gia: thử Gemini trên mạng trước, không kịp thì Gemma trên máy
        val cloud = model === app.butler && app.gemini.usable
        val st = model.state.value
        if (!cloud && st !is LlmManager.State.Ready) {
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
            prompt = "Danh sách tin mới nhất trong máy:\n$titles\n\nNgười lái nói: $question"
        }
        val memBlock = if (AppConfig.bool("nho_dai_han") && display == null) memory.promptBlock(question) else ""
        if (mode == Mode.CHAT && display == null && !withNews)
            prompt = "(Lúc này người lái muốn trò chuyện: trả lời như một người bạn thân thiện, biết hỏi thăm, không tự nhắc tin tức hay đường đi.)\n" + prompt
        prompt = AppConfig.contextLine() + "\n" + (if (memBlock.isNotEmpty()) memBlock + "\n\n" else "") + prompt
        speaker.begin(streaming = true)
        if (intro != null) speaker.append(intro)
        onText(display ?: intro ?: "…")
        job = scope.launch {
            val full = StringBuilder()
            var spoken = 0
            // Tra mạng mà quá 5 giây chưa có chữ nào thì báo anh chờ
            val waiter = if (fetch != null) launch { delay(WAIT_MS); if (full.isEmpty()) speaker.append(AppConfig.fill(WAIT_PHRASE)) } else null
            try {
                if (fetch != null) {
                    val data = runCatching { fetch() }.getOrDefault("").trim().take(MAX_WEB_CHARS)
                    prompt = if (data.isBlank())
                        "(Lúc này không tra được trên mạng. Hãy trả lời ngay bằng hiểu biết sẵn có của bạn, ngắn gọn, đúng trọng tâm. " +
                            "Chỉ khi thông tin có thể đã thay đổi theo ngày (giá cả, thời tiết, tin tức) thì nói thêm đúng một câu ngắn là chưa kiểm tra được trên mạng.)\n$prompt"
                    else "Thông tin vừa tra cứu trên mạng lúc ${tools.stamp()}:\n$data\n\n" +
                        "Dựa vào thông tin trên để trả lời. Không nói tên nguồn hay trang web đã tham khảo, không nói năm. " +
                        (if (timeLead) "Mở đầu thật ngắn bằng giờ và ngày, đúng dạng: Lúc 13 giờ 49, ngày 24 tháng 12, rồi vào thẳng nội dung. " else "") +
                        "Ưu tiên thông tin vừa tra; nếu chưa đủ thì bổ sung bằng hiểu biết của bạn. Trả lời gọn, vào thẳng ý chính.\n$prompt"
                }
                fun tidy(x: String) = if (display == null) AppConfig.stripName(sanitize(x)) else sanitize(x)
                fun consume(delta: String) {
                    waiter?.cancel()
                    full.append(delta)
                    val clean = tidy(full.toString())
                    onText(clean)
                    // Đọc từng câu hoàn chỉnh ngay khi có, không đợi hết câu trả lời
                    val cut = lastSentenceEnd(clean)
                    if (cut > spoken) {
                        speaker.append(clean.substring(spoken, cut))
                        spoken = cut
                    }
                }
                suspend fun run(p: String, f: Boolean) = model.ask(p, f).collect { consume(it) }
                var answered = false
                val t0 = System.currentTimeMillis()
                if (cloud) {
                    try {
                        var firstMs = -1L
                        app.gemini.ask(AppConfig.systemPrompt(), prompt, fresh) { if (firstMs < 0) firstMs = System.currentTimeMillis() - t0; consume(it) }
                        answered = sanitize(full.toString()).isNotBlank()
                        AiStatus.ok(app)
                        AiLog.add("Gemini", "trả lời", "chữ đầu ${"%.1f".format(firstMs / 1000.0)} giây, xong ${secs(t0)}")
                    } catch (e: GeminiClient.Failed) {
                        AiLog.add("Gemini", "không kết nối được, chuyển sang ${AiStatus.nameOf(app, model)}", e.message.orEmpty())
                        AiStatus.fellBack(AiStatus.nameOf(app, model))
                        // Gemini không kịp: nói một câu đệm rồi để Gemma trả lời
                        if (full.isEmpty()) {
                            if (model.state.value !is LlmManager.State.Ready) {
                                speaker.append(AppConfig.fill("Dạ, mạng đang chậm mà bộ não trên máy của {xung} chưa sẵn sàng, {goi} hỏi lại sau chút nha."))
                                return@launch
                            }
                            speaker.append(AppConfig.pickVariant("gemini_dem", listOf(
                                AppConfig.fill("Để {xung} nghĩ chút nha {goi}."),
                                AppConfig.fill("Dạ, {goi} chờ {xung} xíu."),
                                AppConfig.fill("Dạ, để {xung} xem nha."),
                            )))
                        } else answered = true
                    }
                }
                if (!answered) {
                    val name = AiStatus.nameOf(app, model)
                    if (!cloud) {
                        if (model !== app.butler) AiStatus.delegated(app, name)
                        else if (app.gemini.enabled && app.gemini.coolingDown) AiStatus.fellBack(name) else AiStatus.ok(app)
                    }
                    val t1 = System.currentTimeMillis()
                    runCatching { run(prompt, fresh) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    AiLog.add(name, if (display != null) "tóm tắt bài báo" else "trả lời",
                        "xong ${secs(t1)}" + if (cloud) ", Gemini đang tạm bỏ qua" else "")
                }
                // Trả lời rỗng (thường do hội thoại/dữ liệu quá dài): thử lại một lần với hội thoại mới, câu hỏi gọn
                if (sanitize(full.toString()).isBlank() && model.state.value is LlmManager.State.Ready) {
                    full.clear()
                    run(AppConfig.contextLine() + "\n" + question + "\n(Trả lời ngắn gọn bằng hiểu biết của bạn.)", true)
                }
                val clean = tidy(full.toString())
                AiLog.add("Trả lời", clean.ifBlank { "(trống)" })
                if (clean.length > spoken) speaker.append(clean.substring(spoken))
                if (clean.isBlank()) { awaitingReply = true; speaker.append(AppConfig.text("khong_nghe_ro")) }
                else if (display == null && AppConfig.bool("nho_dai_han")) {
                    memory.logTurn(question, clean)
                    maybeExtract()
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                speaker.append(AppConfig.fill("Dạ {xung} bị trục trặc chút xíu: ${t.message ?: "không rõ lỗi"}"))
            } finally {
                waiter?.cancel()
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
        val local = app.butler
        val st = local.state.value
        val localSoon = st is LlmManager.State.Ready || st is LlmManager.State.Loading
        if (!app.gemini.usable && !localSoon) { reply(AppConfig.text(key)); return }
        onText("…")
        job = scope.launch {
            val line = runCatching {
                if (!app.gemini.usable) withTimeoutOrNull(9_000) { local.state.first { it is LlmManager.State.Ready } } ?: return@runCatching null
                val fresh = app.news.articles.count { !ReadTracker.isRead(it.link) }
                val cats = app.news.articles.take(40).flatMap { it.cats }.groupingBy { it }.eachCount().entries
                    .sortedByDescending { it.value }.take(3).joinToString(", ") { it.key }
                val prompt = AppConfig.contextLine() + "\nBuổi hiện tại: ${AppConfig.buoi()}.\n" +
                    (if (car) "Người lái vừa lên xe, điện thoại vừa kết nối Bluetooth xe." else "Người lái vừa mở ứng dụng.") +
                    (if (fresh > 0) "\nTrong máy có $fresh tin chưa nghe" + (if (cats.isNotBlank()) ", nhiều nhất về: $cats." else ".") else "") +
                    "\nHãy nói một lời chào thật ngắn."
                brainAsk("nghĩ lời chào", AppConfig.fill(GREET_SYSTEM), prompt, maxTokens = 80, geminiMs = 3500, localMs = 8000)
            }.getOrNull()
            val clean = line?.let { AppConfig.stripName(sanitize(it).replace(Regex("^[\"“]|[\"”]$"), "").trim()) }
                ?.takeIf { it.length in 4..240 && greetingOk(it, AppConfig.buoi()) }
            if (line != null && clean == null) AiLog.add("Lời chào", "bỏ câu AI nghĩ (sai buổi hoặc lạc đề)", line.take(160))
            reply(clean ?: AppConfig.text(key))
        }
    }
    fun say(text: String) { cancel(); reply(text) }

    /** Elantra đang chờ anh trả lời (hỏi lại nơi đến, chưa nghe rõ…): màn hình phát tiếng báo rồi tự nghe. */
    @Volatile var awaitingReply = false

    /** Vừa hỏi "anh muốn đi tới đâu": câu trả lời tiếp theo (trong 1 phút) là nơi đến. */
    @Volatile private var pendingDest: Pair<Traffic.Ask, Long>? = null
    private var pendingAsk = Traffic.Ask.TRAFFIC

    private fun askDest(ask: Traffic.Ask) {
        pendingDest = ask to System.currentTimeMillis()
        askBack(AppConfig.fill("Dạ, {goi} muốn đi tới đâu để {xung} kiểm tra đường ạ?"))
    }

    /** Hỏi lại anh một câu cần trả lời. */
    private fun askBack(text: String) { reply(text); awaitingReply = true }

    /** Câu hỏi đường gần nhất (để "kiểm tra lại" hỏi lại đúng câu đó). */
    private class LastTraffic(val dest: String, val from: String?, val ask: Traffic.Ask, val search: String, val at: Long)
    private var lastTraffic: LastTraffic? = null
    private suspend fun checkRoute(dest: String, from: String?, ask: Traffic.Ask, search: String = dest): String {
        lastTraffic = LastTraffic(dest, from, ask, search, System.currentTimeMillis())
        return app.traffic.checkRoute(dest, from, ask, search)
    }

    // ---------------- "Sai rồi": học ý đúng của anh ----------------
    private var lastHeardCmd: Pair<String, Long>? = null
    private var wrongFrom: Pair<String, Long>? = null

    private fun askWhatMeant(utterance: String) {
        val last = lastHeardCmd?.takeIf { System.currentTimeMillis() - it.second < 5 * 60_000 }
        AiLog.add("Hỏi", utterance, "hiểu là: anh báo em hiểu sai" + (last?.let { " câu “${it.first}”" } ?: ""))
        if (last == null) { askBack(AppConfig.fill("Dạ, {goi} muốn {xung} làm gì ạ?")); return }
        wrongFrom = last.first to System.currentTimeMillis()
        askBack(AppConfig.fill("Dạ, {xung} xin lỗi. {goi} nói lại ý {goi} muốn giúp {xung}, {xung} sẽ nhớ cho lần sau ạ."))
    }

    /** Câu [old] lần sau hiểu như câu [meant] (lưu vào bảng sửa của bộ nghe, áp dụng ở mọi chỗ nghe). */
    private fun learnMeaning(old: String, meant: String) {
        val o = fold(old.lowercase()).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        val m = meant.lowercase().trim()
        if (o.isBlank() || o.split(' ').size > 14 || fold(m) == o) return
        app.voice.saveCorrections(app.voice.corrections + (o to m))
        AiLog.add("Elantra", "đã nhớ: “$old” nghĩa là “$meant”", "sửa trong Huấn luyện giọng > Xoá dữ liệu nếu nhớ sai")
    }

    private fun reply(text: String, log: Boolean = true) {
        if (log) AiLog.add("Trả lời", text)
        onText(text)
        speaker.say(text)
    }

    companion object {
        private const val POOL = 40
        private val MODE_LABEL = mapOf(Mode.NEWS to "đọc tin tức", Mode.TRAFFIC to "giao thông, tìm đường", Mode.CHAT to "trò chuyện")
        private val NEWS_ROUTES = setOf("headlines", "more", "topic", "refresh", "number", "next", "pick", "summarize", "full", "misread")
        private val TRAFFIC_ROUTES = setOf("traffic", "traffic_road", "traffic_route", "route_info", "route_best", "place_clarify", "dest_answer",
            "traffic_when", "traffic_where", "navigate")

        /** Lệnh thuộc chế độ nào. null = lệnh chung (dừng, khởi động lại, ghi nhớ, mở app…), không đổi chế độ; "llm" chưa rõ. */
        fun domainOf(route: String): Mode? = when (route) {
            in NEWS_ROUTES -> Mode.NEWS
            in TRAFFIC_ROUTES -> Mode.TRAFFIC
            "weather", "live", "manual" -> Mode.CHAT
            else -> null
        }

        /** Đang trò chuyện mà câu có dính tới tin hay đường đi thì mới nhờ AI phân loại lại. */
        private val INTENT_HINT = Regex("\\b(tin|bai|bao|chu de|tieu de|duong|ket|tac|bao xa|bao lau|km|toi|den|di ve|giao thong|lo trinh)\\b")

        private const val INTENT_SYSTEM = "Bạn là bộ hiểu ý câu nói cho trợ lý giọng nói trên xe hơi. Chỉ trả lời đúng một dòng theo mẫu, không giải thích."

        private const val INTENT_RULES = "Xếp câu vào đúng một loại:\n" +
            "TIN = muốn nghe, tìm, chọn tin tức, bài báo (đọc tin mới nhất, tin chủ đề game/phim/xe/công nghệ, tin giảm giá, bài số mấy, đọc hết bài, tìm tin khác, cập nhật tin).\n" +
            "DUONG = hỏi đường đi tới một nơi: bao xa, mất bao lâu, có kẹt xe không, giao thông thế nào, tuyến nào nhanh.\n" +
            "CHUYEN = trò chuyện, hỏi han, thắc mắc chuyện khác (kiến thức, thời tiết, giá cả, xe Elantra, chuyện thường ngày).\n" +
            "HOI = không đoán được người lái muốn gì.\n" +
            "Nếu câu ngắn, mơ hồ (\"cái thứ hai\", \"còn Hội An thì sao\", \"tiếp đi\") thì hiểu theo chế độ hiện tại. Từ bị nghe nhầm thì sửa lại cho đúng.\n" +
            "Trả về đúng một dòng:\n" +
            "TIN: <câu lệnh tin rõ ràng, ví dụ: đọc tin mới nhất / đọc tin về game / đọc tin số 2 / đọc hết bài>\n" +
            "DUONG: <câu hỏi rõ ràng có tên nơi đến, ví dụ: đường đến Hội An có kẹt xe không / từ đây đến sân bay bao xa>\n" +
            "CHUYEN\n" +
            "HOI"

        /** Đọc trả lời của bộ hiểu ý: (chế độ, câu viết lại). Chế độ null = cần hỏi lại. Trả null nếu trả lời không đúng mẫu. */
        internal fun parseIntent(out: String): Pair<Mode?, String>? {
            val line = out.lineSequence().map { it.trim().trim('*', '`', '"', ' ') }.firstOrNull { it.isNotBlank() } ?: return null
            val m = Regex("^(TIN|DUONG|DƯỜNG|ĐƯỜNG|CHUYEN|CHUYỆN|HOI|HỎI)\\b\\s*[:：-]?\\s*(.*)$", RegexOption.IGNORE_CASE).find(line) ?: return null
            val text = m.groupValues[2].trim().trim('"', '“', '”', '.', ' ')
            return when (fold(m.groupValues[1].lowercase())) {
                "tin" -> Mode.NEWS to text
                "duong" -> Mode.TRAFFIC to text
                "chuyen" -> Mode.CHAT to ""
                else -> null to ""
            }
        }

        private val ROUTE_LABEL = mapOf(
            "llm" to "trò chuyện / câu hỏi chung", "headlines" to "đọc tin mới", "more" to "tìm tin khác", "topic" to "tin theo chủ đề",
            "refresh" to "cập nhật lại tin", "number" to "đọc bài theo số", "next" to "đọc bài tiếp", "pick" to "chọn bài theo mô tả",
            "route_best" to "hỏi tuyến đường hợp lý nhất", "place_clarify" to "nói thêm vị trí nơi đến", "dest_answer" to "trả lời nơi muốn đến",
            "summarize" to "tóm tắt bài", "full" to "đọc toàn bộ bài", "misread" to "báo đọc nhầm", "wrong" to "báo hiểu sai", "retry" to "kiểm tra lại", "stop" to "dừng đọc", "restart" to "khởi động lại", "weather" to "thời tiết", "traffic" to "giao thông (tin trên mạng)",
            "traffic_route" to "kiểm tra kẹt xe theo tuyến", "traffic_when" to "hỏi đoạn kẹt gần nhất", "traffic_where" to "hỏi đoạn nào đang kẹt", "traffic_road" to "hỏi một con đường trên tuyến đang chạy", "route_info" to "hỏi quãng đường, thời gian đi",
            "where" to "hỏi vị trí", "speed" to "hỏi tốc độ", "navigate" to "chỉ đường", "open_app" to "mở ứng dụng", "list_apps" to "danh sách ứng dụng",
            "remember" to "ghi nhớ", "forget" to "quên ghi nhớ", "instruction" to "lời dặn", "recall" to "nhắc lại ghi nhớ", "music" to "nhạc", "live" to "tra cứu mạng",
        )
        /** Các việc anh hay dùng, để E2B đoán câu bị nghe nhầm cho đúng ngữ cảnh. */
        private const val DOMAIN_TASKS = "đọc tin tức (đọc tin mới, tìm tin khác, tin về chủ đề công nghệ/xe hơi/game/phim, tin game giảm giá, đọc bài số mấy, " +
            "tóm tắt bài, đọc hết bài, đọc nhầm rồi, cập nhật lại tin), dừng đọc, kiểm tra kẹt xe, đường tới nơi nào bao xa, thời tiết, giao thông, chỉ đường tới nơi nào, anh đang ở đâu, xe chạy bao nhiêu, " +
            "mở ứng dụng, giá xăng/giá vàng, hỏi về xe Elantra (áp suất lốp, bảo dưỡng, đèn báo), ghi nhớ lời dặn, trò chuyện thường ngày"

        /** Lấy câu đã sửa từ trả lời của E2B; null nếu GIU, rỗng, hoặc không khác câu gốc. */
        internal fun cleanFix(out: String, utterance: String): String? {
            val line = Regex("(?i)SUA:\\s*(.+)").find(out)?.groupValues?.get(1)?.trim()?.trim('"', '“', '”', '.', ' ')
                ?: return null
            if (line.length < 3 || line.length > utterance.length * 2 + 20) return null
            val a = fold(line.lowercase()).replace(Regex("[^a-z0-9 ]"), "").trim()
            val b = fold(utterance.lowercase()).replace(Regex("[^a-z0-9 ]"), "").trim()
            return line.takeIf { a != b }
        }
        private const val MAX_WEB_CHARS = 3500
        private val WHERE = Regex("^(?:.*\\b)?(anh|toi|minh|xe|chung ta) (dang )?o (dau|khu vuc nao|cho nao)( (vay|the|roi|day|em|a))*$|vi tri (hien tai|cua anh|cua xe|bay gio)|^(day|cho nay) la (dau|cho nao)")
        // Chỉ tốc độ xe lúc này (không bắt nhầm "từ Đà Nẵng đến Huế bao nhiêu km")
        private val SPEED = Regex("(xe|minh|anh|toi|em|chung ta) (dang )?chay (bao nhieu|nhanh khong|nhanh qua|may)|toc do (hien tai|bay gio|cua xe|xe dang|luc nay)|dang chay (bao nhieu|may)")
        private val LIST_APPS = Regex("danh sach (cac )?(ung dung|app)|(may|dien thoai)( anh| em)? (co|cai|da cai) (nhung|cac|gi|bao nhieu) (ung dung|app)|(ung dung|app) (nao )?(trong may|da cai|tren may|tren dien thoai)")
        internal val OPEN_APP = Regex("^(?:hãy |em |giúp anh |mở giúp anh )?(?:mở|bật|khởi động)\\s+(?:ứng dụng |app )?(.{2,30})$")
        internal val WEATHER = Regex("thoi tiet|troi (co |dang |se )?(mua|nang|lanh|nong|am|dep|ret)|co mua (khong|ko)|\\bmua khong\\b|du bao (thoi tiet|mua|bao)|nhiet do (ngoai troi|hom nay|ngay mai|bay gio|hien tai|o |tai )|(hom nay|ngay mai|bay gio|ngoai troi)\\b.*\\bbao nhieu do\\b")
        internal val TRAFFIC = Regex("giao thong|ket xe|ket duong|tac duong|un tac|tac nghen|tai nan|ngap (nuoc|duong)|duong .*(the nao|ra sao|thong thoang|dong khong|co ket)|cao toc .*(the nao|ra sao)")
        internal val LIVE = Regex("gia (xang|dau|vang|usd|do la|bac|bitcoin|ca phe|tieu)|ty gia|ket qua (tran|xo so|bong da)|lich thi dau|ai thang|ti so|ty so|(hom nay|bay gio|hien nay|luc nay).*(gia|bao nhieu|ket qua|dien ra|xay ra|mo cua|dong cua)|tra (cuu|tren mang|google)|tim (tren mang|giup)|kiem tra (lai )?(thong tin )?(tren )?(mang|google|internet)")
        private const val WAIT_MS = 5000L
        /** Lời Duy chọn khi phải chờ tra mạng. */
        private const val WAIT_PHRASE = "Mình đang kiếm thông tin, {goi} chờ chút nhé."

        /** Anh dặn rõ là tìm trên mạng: không trả lời bằng sổ tay. */
        internal val WEB_ASK = Regex("\\b(tra (cuu )?(tren )?(mang|google|internet)|tim (kiem )?(thong tin )?(tren )?(mang|google|internet)|kiem tra (lai )?(thong tin )?(tren )?(mang|google|internet)|len mang|search)\\b")
        private val NAVIGATE = Regex("chi duong|dan duong|mo ban do|mo google map|dan duong")
        private const val MAX_TITLE_WORDS = 20
        private val SINGLE_PICK = Regex("\\b(chon|doc|nghe|mo) (bai|tin)\\b(?! cac)|\\bbai (ve|noi ve)")
        private const val GREET_SYSTEM = "Bạn là {ten}, một chiếc xe có lý trí và tiếng nói, xưng \"{xung}\" gọi \"{goi}\". " +
            "Giọng thân mật nhưng chuyên nghiệp, điềm tĩnh, như một chiếc xe thông minh báo đã sẵn sàng. " +
            "Chỉ nói đúng một lời chào ngắn (1 đến 2 câu, dưới 22 từ). Chào đúng buổi được cho, không nhắc buổi khác. " +
            "Có thể nhắc một thông tin hữu ích có thật được cung cấp (số tin mới, chủ đề tin). " +
            "Không hỏi chuyện ăn uống hay đời tư, không gọi tên riêng, không hỏi dồn, không dùng câu mẫu, không markdown, không emoji."
        private const val CHECK_SYSTEM = "Bạn là bộ kiểm tra câu lệnh giọng nói tiếng Việt cho trợ lý trên xe hơi. " +
            "Chỉ sửa khi chắc chắn có chữ bị nghe nhầm hoặc sai chính tả. Trả lời đúng một dòng theo định dạng được yêu cầu, không giải thích."
        private const val FAST_SYSTEM_PLAIN = "Bạn phân tích câu hỏi cho trợ lý trên xe hơi. Chỉ trả lời đúng định dạng được yêu cầu, không giải thích."
        private const val FAST_SYSTEM = "Bạn là bộ lọc tin tức chạy nhanh. Chỉ trả lời đúng định dạng được yêu cầu, không giải thích, không thêm chữ nào khác."

        private val STOP = Regex(
            "^((hay|em|thoi|ok|oke|okay|duoc roi|du roi|anh bao|anh noi|lam on)\\s+)*" +
                "(stop|dung|ngung|ngat|tat|thoi|huy|im|im lang|khong doc nua|dung doc|ngung doc|thoi khong doc|dung noi|thoi du roi|du roi)" +
                "(\\s+(lai|di|nha|nhe|nua|doc|noi|ngay|lien|luon|giup anh|cho anh|em|a|nhanh|e ?lan ?tra|elantra))*$" +
                "|(e ?lan ?tra|elantra) (tat|stop|dung|ngung|thoi|im|huy)|(stop|tat|dung|ngung) (e ?lan ?tra|elantra)"
        )

        private val NOT_NEWS = Regex("\\bbao (nhieu|gio|lau|xa|ve|hiem|duong|tri|dam|cao|nang|tuoi)\\b|\\bthong tin\\b|\\btin (nhan|tuong|cay|hoc)\\b|\\bniem tin\\b|\\bbai (hat|tap|do|giang)\\b|\\bbao (cao|thuc)\\b")
        internal fun newsNeutral(n: String) = n.replace(NOT_NEWS, " _ ").replace(Regex("\\s+"), " ").trim()

        private val RESTART = Regex("^((hay|em|elantra|oi|a)\\s+)*(khoi dong lai|reset|lam moi lai|bat dau lai tu dau)( lai)?( (app|ung dung|tu dau|di|nha|nhe|giup anh|cho anh))*$")
        /** "Sai rồi", "em hiểu sai rồi", "không phải ý anh": câu trước bị hiểu sai. */
        private val WRONG = Regex("^((em|elantra|oi|a|ay|khong)\\s+)*(sai roi|hieu sai( roi)?|hieu nham( roi)?|hieu lon( roi)?|khong phai y (anh|toi)|khong phai (cai|viec) do|lam sai roi|sai bet)( em| a| nha| roi)*$")

        /** Trả lời phải/không cho câu hỏi lại. null = không phải câu trả lời phải/không. */
        fun yesNo(utterance: String): Boolean? {
            val n = fold(utterance.lowercase()).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
            if (n.isBlank() || n.split(' ').size > 7) return null
            if (Regex("\\b(khong|ko|sai|chua dung|nham|khong phai|hong phai)\\b").containsMatchIn(n)) return false
            if (Regex("^(da |vang |u |uh |oke |ok )*(phai|dung|dung roi|phai roi|chinh no|chuan|chuan roi|dung vay|dung do|u|uh|vang|da|ok|oke|duoc|dung cho do|cho do)( roi| do| em| a| nha| day)*$").containsMatchIn(n)) return true
            return null
        }

        private val RETRY = Regex("^((em|elantra|oi|a|ay|hay)\\s+)*(kiem tra|thu|hoi|xem|tim|tinh) lai( thong tin| lan nua| duong| tuyen| giup anh| giup| cho anh| di)*( em| nha| a| coi| xem)*$")

        private val MISREAD = Regex("^((em|elantra|oi|a|ay)\\s+)*(doc|noi) (nham|sai|lon|thua)( roi| doan (nay|do)| cho (nay|do)| (cai|cau) (nay|do)| (em|a|kia))*$|^nham roi|(doan|cau|cho) (nay|do|vua roi) (doc|noi) (nham|sai|thua)")
        private val FULL = Regex("(doc|nghe|ke) (het|toan bo|day du|nguyen|tron|tron ven|het ca) (ca )?(bai|noi dung)|(doc|nghe) (ca|het ca) bai|doc (chi tiet|ky) (bai|hon|tin)|doc (het|toan bo)$")
        private val REFRESH = Regex("(cap nhat|lam moi|tai lai|lay lai|tai them|lay them|load lai)( lai)?( giup anh| cho anh)?( cac| nhung)? (tin|bao)")
        private val MORE = Regex("(tin|bai)( tuc)? khac|tim (them|tin khac|bai khac)|doi (tin|bai)|con (tin|bai) (nao|gi)|(them|nua) (vai |may |5 |nam )?(tin|bai)|(tin|bai) (nua|tiep theo khac)|(5|nam|vai|may) (tin|bai) (khac|nua|tiep)")
        private val MUSIC = Regex("\\b(mo|phat|bat|cho anh nghe|cho nghe|nghe) (nhac|bai hat|ca khuc|playlist)\\b")
        /** Câu có hai địa điểm "từ … đến …": là hỏi quãng đường/đường đi, không phải hỏi vị trí hay tốc độ hiện tại. */
        /** "Tuyến đường nào hợp lý nhất", "nên đi đường nào", "có đường nào khác không". */
        internal val ROUTE_BEST = Regex("(tuyen|duong|lo trinh|huong) (duong )?(nao|gi)\\b.*(hop ly|nhanh|tot|ngan|it ket|on|nen|toi uu)|nen (di|chay) (duong|tuyen|huong|loi) nao|(duong|tuyen|lo trinh) (khac|thay the|tranh|nhanh nhat|tot nhat|hop ly nhat|toi uu)|co (duong|tuyen|loi) nao khac|di (duong|loi|tuyen) nao")
        /** Có ý hỏi về đường đi, quãng đường, kẹt xe (không được để AI tự bịa). */
        internal val ROUTEISH = Regex("\\b(tuyen duong|lo trinh|duong di|di duong|duong nao|bao xa|cay so|\\d+ ?km|ket xe|tac duong|un tac|mat bao lau|bao lau (thi|moi) toi|may phut (nua|thi|moi))\\b")

        /**
         * Câu nói tiếp có phải chỉ là mẩu vị trí bổ sung ("ở phường Hải Vân", "đường Nguyễn Tất Thành") không.
         * Câu có nơi đến mới hoặc có ý hỏi riêng ("đường đi đến Hội An có kẹt xe không") là câu hỏi mới.
         */
        internal fun isClarification(utterance: String, route: String): Boolean {
            if (route !in setOf("llm", "where", "traffic", "traffic_route", "route_info")) return false
            val n = fold(utterance.lowercase())
            if (utterance.trim().split(Regex("\\s+")).size > 12) return false
            if (destOf(utterance) != null) return false
            if (isQuestion(n) || ROUTEISH.containsMatchIn(n) || Regex("\\b(ket|tac|un tac|thoi tiet|tin|bao|doc|mo|nghe)\\b").containsMatchIn(n)) return false
            return Regex("\\b(phuong|quan|huyen|xa|duong|so nha|thanh pho|tinh|o|tai|gan|canh|khu|kiet|hem)\\b").containsMatchIn(n) ||
                utterance.trim().split(Regex("\\s+")).size <= 6
        }

        /** Ghép nơi đến cũ với phần anh nói thêm: "ori garden" + "ở phường Hải Vân". */
        internal fun clarifiedQuery(dest: String, utterance: String): String {
            val cleaned = utterance.trim().trimEnd('.', '?', '!')
                .replace(Regex("(?i)^(dạ|ờ|ừ|à|vâng|là|nó)\\s+"), "")
                .replace(Regex("(?i)(?<!\\p{L})(nằm ở|ở|tại|thuộc|gần|cạnh|bên)(?!\\p{L})"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val key = fold(dest.lowercase()).split(Regex("[^a-z0-9]+")).filter { it.length >= 2 && it !in setOf("chung", "cu", "khu", "toa", "nha") }
            val f = fold(cleaned.lowercase())
            return if (key.isNotEmpty() && key.all { f.contains(it) }) cleaned else "$dest $cleaned"
        }

        private val TRAFFIC_WHEN = Regex("(khi nao|bao gio|luc nao|bao xa|bao lau|con bao (xa|lau)|may (km|ki lo met|phut)).*\\b(gap|toi|den|vao|het)\\b.*\\b(ket|tac|un)\\b|(gap|toi|den) (doan )?(ket|tac|un)( xe| duong)? (khi nao|bao gio|luc nao|chua)")
        private val TRAFFIC_NEAREST = Regex("(ket|tac|un tac|doan ket|cho ket)( xe)?( nao)? (gan nhat|dau tien|sap toi|phia truoc|truoc mat)|(gan nhat|sap toi|phia truoc).*\\b(ket|tac)\\b")
        private val TRAFFIC_WHERE = Regex("(doan|khuc|cho|noi) (duong )?nao( la| thi| dang| bi| hay)* (ket|tac|un|dong)|(ket|tac|un tac)( xe)? (o|tai|nam o) (dau|cho nao|doan nao|duong nao)|(duong|cho) nao (dang |bi )?(ket|tac)")
        private val TRAFFIC_CHECK = Regex("kiem tra (tinh trang |tinh hinh )?(doan |con )?(duong|tuyen|giao thong|chuyen di|ket xe)|(duong|tuyen|chuyen) (di )?(den|toi|ve|ra|vao) .*(ket|tac|dong|thong thoang|the nao|ra sao)")

        internal val DIST_Q = Regex("\\b((ton|mat|het|di) (bao nhieu|bao lau|may) ?(thoi gian|phut|tieng|gio)?|bao nhieu thoi gian|cach (day )?bao xa|cach bao nhieu|bao xa|bao lau|mat bao (lau|nhieu)|mat may|het bao (lau|nhieu)|may (km|ki lo met|kilomet|cay so|phut|tieng)|bao nhieu (km|ki lo met|kilomet|cay so|phut|tieng)|xa khong|con xa|cach day)\\b")

        /** Điểm đi khi anh nói "từ A đến B" (null = tính từ chỗ anh đang đứng). */
        internal fun originOf(utterance: String): String? {
            val m = Regex("(?i)(?<!\\p{L})từ\\s+(.+?)\\s+(?:đi\\s+)?(?:đến|tới|ra|vào|về)\\s+").find(utterance) ?: return null
            val o = m.groupValues[1].trim().removePrefix("chỗ ").trim()
            val f = fold(o.lowercase())
            if (o.length < 2 || Regex("^(day|dai|đay|day nay|cho nay|nha|vi tri (hien tai|cua anh)|cho anh|noi anh|anh|em|bay gio|gio)$").matches(f)) return null
            return o
        }

        /** Nơi đến trong câu: "… đoạn đi đến thành cổ Huế" → "thành cổ Huế". */
        /** "Ngoài đường Nguyễn Tất Thành có kẹt không" → "Nguyễn Tất Thành". Không nhận "đường đi/đường tới…" (đó là hỏi nơi đến). */
        internal fun roadOf(utterance: String): String? {
            val q = utterance.trim().trimEnd('.', '?', '!')
            val m = Regex("(?i)(?<!\\p{L})(đường|phố|cầu|quốc lộ|cao tốc|đại lộ)\\s+(?!(?:đi|đến|tới|về|ra|vào|nào|này|đó|kia|nay|xá|sá|phố|sắt|bộ|xe|cho)(?!\\p{L}))(.+?)" +
                "(?=\\s+(?:có|đang|hiện|bây giờ|lúc này|thế nào|ra sao|như thế nào|kẹt|tắc|đông|bị|thì|không|sao)(?!\\p{L})|$)").find(q) ?: return null
            val kind = m.groupValues[1].lowercase()
            val name = m.groupValues[2].trim()
            if (name.length < 2) return null
            return if (kind == "đường" || kind == "phố") name else "$kind $name"
        }

        internal fun destOf(utterance: String): String? {
            val q = utterance.trim().trimEnd('.', '?', '!')
            val m = Regex("(?i)(?<!\\p{L})(?:đi đến|đi tới|đi về|đi ra|đi vào|đến|tới|về|ra|vào)\\s+(.+)$").find(q) ?: return null
            var d = m.groupValues[1].substringBefore(',').substringBefore(';').trim() // "350 Ông Ích Khiêm, tình trạng đường…"
            d = d.replace(Regex("(?i)\\s+(có|tình trạng|đường đi|thế nào|ra sao|như thế nào|hiện|bây giờ|lúc này|hôm nay|không|nhé|nha|giúp|cho anh|cho em|với|đang|bị|sao rồi|thì sao|kẹt|tắc|đông|cách|mất|bao xa|bao lâu|mấy|bao nhiêu|còn|hết|xa không|là bao|thì|tầm|khoảng)(?!\\p{L}).*$"), "").trim()
            val f = fold(d.lowercase())
            if (d.length < 2 || Regex("^(sao|the|nhu|nao|day|do|kia|dau|chua|roi)\\b").containsMatchIn(f)) return null
            return d
        }

        private val ROUTE = Regex("\\btu\\s+.+\\s+(den|toi|ra|vao|ve)\\s+")
        private val ROUTE_QUESTION = Regex("\\b(bao nhieu|bao xa|bao lau|mat may|may tieng|may km|the nao|nhu the nao|nen di)\\b")
        private val QUESTION = Regex("\\b(bao nhieu|bao gio|bao lau|bao xa|the nao|ra sao|tai sao|vi sao|sao lai|la gi|cai gi|o dau|khi nao|luc nao|co phai|duoc khong|khong a|chua a|nhu nao|lam sao|lam the nao|nen khong|hay khong)\\b|\\?$")
        internal fun isQuestion(n: String) = QUESTION.containsMatchIn(n)

        /**
         * Phân loại câu nói thành một việc cụ thể. Luật chỉ bắt các lệnh rõ ràng; câu hỏi thường ("bao nhiêu",
         * "từ … đến …", "là gì"...) đều chuyển cho AI ("llm").
         */
        fun routeName(utterance: String, newsMode: Boolean = false, webOn: Boolean = true, manualOn: Boolean = false): String {
            val q = utterance.trim().lowercase()
            val n = fold(q)
            val nn = newsNeutral(n)
            val num = articleNumber(q)
            val newsish = Regex("\\b(tin|bai|bao|chu de|tieu de)\\b").containsMatchIn(nn)
            val remember = REMEMBER.find(q)
            val forget = FORGET.find(n)
            return when {
                isStop(utterance) -> "stop"
                RESTART.containsMatchIn(n) -> "restart"
                MISREAD.containsMatchIn(n) && !isQuestion(n) -> "misread"
                WRONG.containsMatchIn(n) -> "wrong"
                RETRY.containsMatchIn(n) -> "retry"
                remember != null && remember.groupValues.last().length > 4 -> "remember"
                forget != null && forget.groupValues[1].length > 2 && !isQuestion(n) -> "forget"
                isInstruction(n) -> "instruction"
                Regex("(em|ban|elantra)?.*(nho|biet) (gi|nhung gi|duoc gi) ve (anh|toi|minh)").containsMatchIn(n) -> "recall"
                MUSIC.containsMatchIn(n) && !isQuestion(n) -> "music"
                NAVIGATE.containsMatchIn(n) && !ROUTE_QUESTION.containsMatchIn(n) -> "navigate"
                webOn && DIST_Q.containsMatchIn(n) && destOf(utterance) != null && !Regex("\\b(tin tuc|tin moi|ban tin|doc bao|bai bao)\\b").containsMatchIn(nn) &&
                    !Regex("\\b(ket|tac|un tac)\\b").containsMatchIn(n) -> "route_info"
                webOn && ROUTE_BEST.containsMatchIn(n) -> "route_best"
                webOn && (TRAFFIC_WHEN.containsMatchIn(n) || TRAFFIC_NEAREST.containsMatchIn(n)) -> "traffic_when"
                webOn && TRAFFIC_WHERE.containsMatchIn(n) -> "traffic_where"
                webOn && (TRAFFIC.containsMatchIn(n) || TRAFFIC_CHECK.containsMatchIn(n)) && destOf(utterance) != null &&
                    !Regex("\\b(tin tuc|tin moi|ban tin|doc bao|bai bao)\\b").containsMatchIn(nn) -> "traffic_route"
                WHERE.containsMatchIn(n) && !ROUTE.containsMatchIn(n) -> "where"
                SPEED.containsMatchIn(n) && !ROUTE.containsMatchIn(n) -> "speed"
                LIST_APPS.containsMatchIn(n) -> "list_apps"
                OPEN_APP.find(q) != null && !newsish && !isQuestion(n) -> "open_app"
                manualOn && !Regex("(?<!thong )\\b(tin|tin tuc|doc|bai bao|chu de|tieu de)\\b").containsMatchIn(n) && ManualStore.isOwnCarQuestion(n) -> "manual"
                webOn && WEATHER.containsMatchIn(n) -> "weather"
                webOn && TRAFFIC.containsMatchIn(n) && !ROUTE_QUESTION.containsMatchIn(n.replace(Regex("the nao|ra sao|nhu the nao"), "")) -> "traffic"
                REFRESH.containsMatchIn(nn) -> "refresh"
                MORE.containsMatchIn(nn) && !TOPICS.any { it.first.containsMatchIn(nn) } && !Regex("\\b(ve|chu de)\\b").containsMatchIn(nn) -> "more"
                FULL.containsMatchIn(n) && !REFRESH.containsMatchIn(nn) -> "full"
                n.contains("tom tat") && num != null -> "summarize"
                (n.contains("tin tiep") || n.contains("bai tiep") || n.contains("tin sau") || n.contains("bai sau")) -> "next"
                num != null && (newsish || (newsMode && n.split(' ').size <= 5)) -> "number"
                (Regex("(doi|chuyen|sang) .*(chu de|tin|bai|ve)|(tin|bai)( [a-z]+){0,4} (ve|lien quan)|chu de").containsMatchIn(nn) ||
                    TOPICS.any { it.first.containsMatchIn(nn) } ||
                    NewsTags.CONCEPTS.any { (name, re) -> name != "AI" && name != "cập nhật" && re.containsMatchIn(nn) }) && newsish ->
                    if (newsMode && SINGLE_PICK.containsMatchIn(n)) "pick" else "topic"
                Regex("(doc|nghe|co|xem|ban|ke).*(tin tuc|tin moi|ban tin|tieu de|thoi su|bao)").containsMatchIn(nn) || n == "tin tuc" -> "headlines"
                newsMode && newsish -> "pick"
                webOn && LIVE.containsMatchIn(n) -> "live"
                else -> "llm"
            }
        }

        /** Lời dặn lâu dài: "từ nay…", "khi đọc báo đừng…", "lần sau nhớ…", "anh không thích…". */
        internal fun isInstruction(n: String): Boolean {
            if (n.split(' ').size < 4 || isQuestion(n)) return false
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
            Bạn là bộ phận ghi nhớ của trợ lý trên xe. Đọc đoạn hội thoại và rút ra những thông tin lâu dài, đáng nhớ về người lái (gọi là {chu}, không ghi tên riêng):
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
            Triple(Regex("\\b(xe hoi|o to|oto|xe|vinfast|toyota|hyundai)\\b"),
                listOf("xe", "o to", "oto", "vinfast", "toyota", "hyundai", "kia", "mazda", "ford", "honda", "mitsubishi", "mercedes", "bmw", "audi", "porsche", "tesla", "byd", "suv", "sedan", "ban tai", "dong co", "mo to", "lexus", "nissan", "suzuki", "peugeot"),
                listOf("autopro")),
            Triple(Regex("\\b(game|tro choi|choi game)\\b"),
                listOf("game", "gta", "steam", "playstation", "ps5", "xbox", "nintendo", "switch", "esports", "dlc", "mod", "fps", "rpg", "minecraft", "valorant", "lien minh"),
                listOf("vietgame")),
            Triple(Regex("\\b(phim|dien anh|rap chieu|chieu rap|movie)\\b"),
                listOf("phim", "dien anh", "rap", "trailer", "marvel", "dc", "avengers", "oscar", "dao dien", "dien vien", "phong ve", "khoi chieu"),
                listOf("moveek")),
            Triple(Regex("\\b(cong nghe|phan cung|may tinh|pc|dien thoai|laptop|chip|cpu|gpu|card do hoa)\\b"),
                listOf("cpu", "gpu", "chip", "intel", "amd", "nvidia", "rtx", "radeon", "ryzen", "laptop", "pc", "may tinh", "dien thoai", "iphone", "samsung", "apple", "android", "windows", "ai", "ram", "ssd", "man hinh", "cong nghe"),
                listOf("genk")),
        )
        /** Lời chào phải đúng buổi và không lạc sang chuyện ăn uống. */
        internal fun greetingOk(text: String, buoi: String): Boolean {
            val t = text.lowercase()
            val wrongTime = Regex("(?<!\\p{L})(sáng|trưa|chiều|tối|đêm)(?!\\p{L})").findAll(t).map { it.value }
                .any { it != buoi && !(buoi == "tối" && it == "đêm") }
            val food = Regex("(?<!\\p{L})(ăn|món|bữa|nhậu|cà phê|uống gì)(?!\\p{L})").containsMatchIn(t)
            return !wrongTime && !food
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
