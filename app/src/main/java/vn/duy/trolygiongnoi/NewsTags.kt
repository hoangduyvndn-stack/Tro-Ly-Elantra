package vn.duy.trolygiongnoi

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Chủ đề của tin: mỗi bài có loại lớn (game, công nghệ, xe hơi, phim) và các thẻ nhỏ
 * (tên riêng như "GTA VI", "RTX 5090"; ý chính như "giảm giá", "ra mắt").
 * Khi anh hỏi "đọc tin game giảm giá", câu hỏi được tách thành các thẻ [game] + [giảm giá]
 * và chỉ lấy bài khớp đủ mọi thẻ, mới nhất trước.
 */
object NewsTags {
    data class Cat(val name: String, val query: Regex, val words: List<String>, val sources: List<String>)

    /** Chỉ khớp nguyên chữ: "o to" không được khớp nhầm trong "cho tôi". */
    private fun W(p: String) = Regex("(?<![a-z0-9])(?:$p)(?![a-z0-9])")

    val CATS = listOf(
        Cat("xe hơi", W("xe hoi|o to|oto|\\bxe\\b|vinfast|toyota|hyundai|mo to|xe may"),
            listOf("xe", "o to", "oto", "vinfast", "toyota", "hyundai", "kia", "mazda", "ford", "honda", "mitsubishi", "mercedes", "bmw", "audi",
                "porsche", "tesla", "byd", "suv", "sedan", "ban tai", "dong co", "mo to", "lexus", "nissan", "suzuki", "peugeot", "elantra", "xe may"),
            listOf("autopro", "vnexpress xe")),
        Cat("game", W("game|tro choi|choi game"),
            listOf("game", "gta", "steam", "playstation", "ps5", "xbox", "nintendo", "switch 2", "esports", "dlc", "minecraft", "valorant",
                "lien minh", "epic games", "game thu", "nha phat trien"),
            listOf("vietgame")),
        Cat("phim", W("phim|dien anh|rap chieu|chieu rap|movie"),
            listOf("phim", "dien anh", "rap", "trailer", "marvel", "avengers", "oscar", "dao dien", "dien vien", "phong ve", "khoi chieu", "netflix", "avenger", "spider man", "batman", "dune", "pixar", "disney"),
            listOf("moveek", "vnexpress phim")),
        Cat("công nghệ", W("cong nghe|phan cung|may tinh|\\bpc\\b|dien thoai|laptop|chip|cpu|gpu|card do hoa|smartphone"),
            listOf("cpu", "gpu", "chip", "intel", "amd", "nvidia", "rtx", "radeon", "ryzen", "laptop", "pc", "may tinh", "dien thoai", "iphone",
                "samsung", "apple", "android", "windows", "ram", "ssd", "man hinh", "cong nghe", "smartphone", "xiaomi", "oppo", "pixel"),
            listOf("genk")),
    )
    val CAT_NAMES = CATS.map { it.name } + "khác"

    /** Ý chính hay gặp. Cùng danh sách này được đưa cho E2B để thẻ của AI và thẻ trong câu hỏi khớp nhau. */
    val CONCEPTS: List<Pair<String, Regex>> = listOf(
        "giảm giá" to W("giam gia|\\bsale\\b|khuyen mai|uu dai|mien phi|\\bfree\\b|gia re|re nhat|gia soc|xa kho|giam (con|chi|toi|sau|manh)|tang mien phi"),
        "ra mắt" to W("ra mat|trinh lang|cong bo|lo dien|phat hanh|mo ban|chinh thuc (ban|co mat|len ke)|ra rap|khoi chieu"),
        "đánh giá" to W("danh gia|review|trai nghiem|cam nhan|so sanh|cham diem"),
        "rò rỉ" to W("ro ri|\\bleak|tin don|lo anh|lo thong tin"),
        "cập nhật" to W("cap nhat|\\bupdate\\b|ban va|\\bpatch\\b"),
        "giá bán" to W("gia ban|gia (tu|chi|khoang|lan banh|niem yet)|trieu dong|ty dong|\\busd\\b|bao nhieu tien"),
        "trailer" to W("trailer|teaser|hau truong"),
        "phòng vé" to W("phong ve|doanh thu phim"),
        "triệu hồi" to W("trieu hoi|thu hoi|loi ky thuat"),
        "thị trường" to W("doanh so|thi truong|ban chay|thi phan"),
        "AI" to W("\\bai\\b|tri tue nhan tao|chatgpt|gemini|openai|claude"),
        "xe điện" to W("xe dien|\\bev\\b|tram sac|pin xe"),
        "esports" to W("esports|giai dau|vo dich the gioi"),
    )
    val CONCEPT_NAMES = CONCEPTS.map { it.first }

    private fun f(s: String) = Assistant.fold(s.lowercase())

    /** So khớp tên riêng không phân biệt "GTA VI" / "GTA 6", hoa thường, dấu. */
    fun canon(s: String): String {
        val toks = f(s).split(Regex("[^a-z0-9.+]+")).filter { it.isNotBlank() }
        return toks.mapIndexed { i, t -> if (i > 0) ROMAN[t] ?: t else t }.joinToString(" ")
    }
    private val ROMAN = mapOf("ii" to "2", "iii" to "3", "iv" to "4", "v" to "5", "vi" to "6", "vii" to "7", "viii" to "8", "ix" to "9", "x" to "10")

    private fun hasWord(text: String, w: String) = Regex("(^|[^a-z0-9])" + Regex.escape(w) + "($|[^a-z0-9])").containsMatchIn(text)

    /** Tên riêng trong tiêu đề: cụm chữ Latin viết hoa hoặc có số ("GTA VI", "RTX 5090", "iPhone 17", "VinFast VF 3"). */
    fun entities(title: String): List<String> {
        val toks = title.split(Regex("\\s+")).map { it.trim(',', '.', ':', ';', '"', '“', '”', '\'', '(', ')', '!', '?', '‘', '’') }
        val out = mutableListOf<String>()
        var run = mutableListOf<String>()
        var runStart = 0
        fun flush() {
            if (run.isNotEmpty()) {
                val phrase = run.joinToString(" ")
                val strong = run.size >= 2 || run.any { t -> t.any(Char::isDigit) || t.drop(1).any(Char::isUpperCase) }
                if (strong || runStart > 0) if (phrase.length >= 2 && f(phrase) !in COMMON) out += phrase
            }
            run = mutableListOf()
        }
        toks.forEachIndexed { i, t ->
            val latin = t.isNotEmpty() && t.all { it.code < 128 && (it.isLetterOrDigit() || it in ".+-") }
            val looks = latin && (t[0].isUpperCase() || t[0].isDigit() && run.isNotEmpty() || Regex("^[a-z]+[A-Z]").containsMatchIn(t))
            if (looks) { if (run.isEmpty()) runStart = i; run += t } else flush()
        }
        flush()
        return out.distinct().take(4)
    }
    private val COMMON = setOf("ai", "co", "la", "ban", "hai", "ba", "bon", "sau", "tin", "game", "phim", "xe", "top", "ve", "vi", "the", "a", "nhung", "cac")

    /** Thẻ tính bằng từ khoá (không cần AI): theo báo, từ trong tiêu đề, tên riêng. */
    fun withKeywords(a: Article): Article {
        val t = f(a.title)
        val src = f(a.link)
        val srcName = f(a.source)
        val cats = (a.cats + CATS.filter { c -> c.sources.any { src.contains(it) || srcName.contains(it) } || c.words.any { hasWord(t, it) } }.map { it.name }).distinct()
        val tags = (a.tags + CONCEPTS.filter { it.second.containsMatchIn(t) }.map { it.first } + entities(a.title))
            .distinctBy { canon(it) }.take(8)
        return if (cats == a.cats && tags == a.tags) a else a.copy(cats = cats, tags = tags)
    }

    // ---------------- Hiểu câu hỏi ----------------

    data class Query(val cats: List<String>, val concepts: List<String>, val words: List<String>, val spoken: List<String> = words,
                     /** Loại suy ra từ tên riêng (GTA → game, RAM → công nghệ): chỉ dùng khi nới điều kiện, không bắt buộc khớp. */
                     val inferred: List<String> = emptyList()) {
        val isEmpty get() = cats.isEmpty() && concepts.isEmpty() && words.isEmpty()
        /** Tên ngắn để nói: "game, giảm giá". */
        val label get() = (cats + concepts + listOfNotNull(spoken.joinToString(" ").ifBlank { null })).joinToString(", ")
    }

    private val STOP = setOf("doc", "cac", "nhung", "tin", "tuc", "moi", "nhat", "ve", "chu", "de", "bai", "bao", "cho", "anh", "em", "nghe", "hay",
        "di", "nhe", "nha", "lien", "quan", "doi", "sang", "chuyen", "toi", "minh", "muon", "xem", "gan", "day", "hom", "nay", "mot", "so", "vai",
        "loai", "dang", "co", "gi", "nao", "khong", "dem", "sang", "trua", "chieu", "qua", "mai", "tuan", "thang", "hien", "tai", "bay", "gio", "luc", "ngay", "som", "vua", "roi", "tim", "kiem", "giup", "the", "la", "cua", "va", "voi", "tim", "kiem", "loc", "danh", "sach", "noi", "dung",
        "thong", "tin", "thu", "oi", "a", "o", "trong", "tren", "nhieu", "it", "dau", "duoc", "kia", "hon")

    /** "Đọc các chủ đề về các game giảm giá" → loại [game] + ý [giảm giá]. "Tin về GTA 6" → từ [gta 6]. */
    fun parseQuery(utterance: String): Query {
        val n = f(utterance)
        val cats = CATS.filter { it.query.containsMatchIn(n) }.map { it.name }
        val concepts = CONCEPTS.filter { it.second.containsMatchIn(n) }.map { it.first }
        // Phần còn lại sau "về/chủ đề/liên quan/tin": bỏ chữ đệm và chữ đã thành thẻ
        var rest = Regex("(?:ve|chu de|lien quan(?: den| toi)?|tin|bai)\\s+(.+)$").find(n)?.groupValues?.get(1).orEmpty()
        CATS.filter { it.name in cats }.forEach { rest = it.query.replace(rest, " ") }
        CONCEPTS.filter { it.first in concepts }.forEach { rest = it.second.replace(rest, " ") }
        val words = rest.split(Regex("\\s+")).filter { it.length >= 2 && it !in STOP || it.any(Char::isDigit) }
        // giữ chữ gốc (có dấu, hoa thường) để đọc lên cho đúng
        val orig = utterance.split(Regex("\\s+")).map { it.trim(',', '.', '?', '!', '"') }.associateBy { f(it) }
        val inferred = if (cats.isNotEmpty()) cats else CATS.filter { c -> words.any { w -> c.words.any { it == w || it.split(' ').first() == w } } }.map { it.name }
        return Query(cats, concepts, words, words.map { orig[it] ?: it }, inferred)
    }

    private fun catOk(a: Article, cat: String): Boolean {
        if (cat in a.cats) return true
        val c = CATS.firstOrNull { it.name == cat } ?: return false
        val t = f(a.title)
        return c.words.any { hasWord(t, it) }
    }

    private fun conceptOk(a: Article, concept: String): Boolean {
        if (a.tags.any { canon(it) == canon(concept) }) return true
        val re = CONCEPTS.firstOrNull { it.first == concept }?.second ?: return false
        return re.containsMatchIn(f(a.title)) || re.containsMatchIn(f(a.digest))
    }

    private fun wordsOk(a: Article, words: List<String>): Boolean {
        if (words.isEmpty()) return true
        val phrase = canon(words.joinToString(" "))
        val title = canon(a.title)
        if (hasWord(title, phrase) || a.tags.any { canon(it).contains(phrase) }) return true
        // không liền nhau thì mỗi chữ đều phải có trong tiêu đề hoặc thẻ
        val hay = title + " " + a.tags.joinToString(" ") { canon(it) }
        return words.all { hasWord(hay, canon(it)) }
    }

    data class Match(val list: List<Article>, val exact: Boolean, val used: Query)

    /**
     * Lấy bài khớp ĐỦ mọi thẻ, mới nhất trước. Không có bài nào khớp đủ thì nới dần:
     * bỏ loại lớn (giữ ý/tên riêng), rồi chỉ giữ loại lớn.
     */
    fun match(q: Query, pool: List<Article>): Match {
        // Bài đã đọc vẫn tìm được nhưng xếp sau cùng
        fun run(x: Query) = pool.filter { a -> x.cats.all { catOk(a, it) } && x.concepts.all { conceptOk(a, it) } && wordsOk(a, x.words) }
            .sortedWith(compareBy<Article> { ReadTracker.isRead(it.link) }.thenByDescending { it.time })
        if (q.isEmpty) return Match(emptyList(), true, q)
        val exact = run(q)
        if (exact.isNotEmpty()) return Match(exact, true, q)
        // Nới dần nhưng không bao giờ sang loại khác: bỏ loại (giữ tên riêng/ý), rồi chỉ giữ loại anh nói hoặc suy ra từ tên riêng
        val tries = listOf(
            Query(emptyList(), q.concepts, q.words),
            Query(q.inferred, emptyList(), emptyList()),
        ).filter { !it.isEmpty && it.copy(spoken = q.spoken) != q }
        for (t in tries) { val r = run(t); if (r.isNotEmpty()) return Match(r, false, t) }
        return Match(emptyList(), true, q)
    }
}

/**
 * Nhớ bài nào anh đã nghe tới đâu, để "mới nhất" không lặp bài đã nghe.
 * Một bài tính là đã đọc khi:
 *  - đọc xong, hoặc
 *  - "đọc xong nhưng ngắt quãng": thời gian đã đọc quá 50% thời gian dự kiến rồi bị ngắt
 *    (khởi động lại, gọi Elantra cắt ngang, bấm sang bài khác).
 * Thời gian dự kiến = số chữ / tốc độ đọc thật của giọng đọc (đo dần qua từng câu, không cần AI).
 */
object ReadTracker : Speaker.Listener {
    const val READ_TAG = "đã đọc"
    private var sp: SharedPreferences? = null
    private val progress = ConcurrentHashMap<String, Float>()
    @Volatile private var link: String? = null
    @Volatile private var parts: List<String> = emptyList()
    @Volatile private var best = 0
    /** Thời gian dự kiến đọc phần đang theo dõi, và thời gian đã đọc thật (mili giây). */
    @Volatile var expectedMs = 0L; private set
    @Volatile var playedMs = 0L; private set
    private var tick = 0L
    private var tickChars = 0
    /** Tốc độ đọc đo được: số chữ mỗi giây ở tốc độ giọng 1.0. */
    @Volatile private var cps = DEFAULT_CPS
    private var rate: () -> Float = { 1f }
    /** Bài đang/vừa đọc (cho "đọc hết bài", "đọc nhầm rồi"). */
    @Volatile var current: Article? = null; private set

    fun init(ctx: Context, speaker: Speaker, speechRate: () -> Float = { 1f }) {
        val p = ctx.getSharedPreferences("read_progress", Context.MODE_PRIVATE)
        sp = p
        rate = speechRate
        cps = p.getFloat("cps", DEFAULT_CPS).takeIf { it in 5f..40f } ?: DEFAULT_CPS
        runCatching {
            val o = JSONObject(p.getString("m", "{}")!!)
            o.keys().forEach { k -> progress[k] = o.optDouble(k).toFloat() }
        }
        speaker.observers += this
    }

    /** Thời gian dự kiến (giây) để đọc [text] ở tốc độ giọng hiện tại. */
    fun estimateSec(text: String): Int = (text.length / (cps * rate().coerceIn(0.3f, 3f))).toInt()

    /** Bắt đầu theo dõi: [text] là phần nội dung bài sẽ được đọc (tóm tắt hoặc toàn bài). Bài trước bị thay = bị ngắt. */
    fun arm(a: Article, text: String) {
        stopClock()
        current = a
        link = a.link
        parts = Speaker.splitSentences(text)
        best = 0
        playedMs = 0
        expectedMs = estimateSec(text) * 1000L
    }

    /** Gọi khi một bài vừa thành "đã đọc" (Android Auto gỡ bài đó khỏi danh sách, kho tin gắn thẻ "đã đọc"). */
    val readListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    fun fraction(link: String) = progress[link] ?: 0f
    fun isRead(link: String) = fraction(link) >= 0.5f

    /** Dừng đọc (huỷ, tạm dừng, đọc xong, bị ngắt): cộng nốt thời gian câu đang đọc. */
    override fun onStateChanged(state: Speaker.State) {
        if (state != Speaker.State.PLAYING) stopClock()
    }

    private fun stopClock() {
        if (tick > 0) {
            playedMs += (System.currentTimeMillis() - tick).coerceAtMost(MAX_SENTENCE_MS)
            tick = 0
            check()
        }
    }

    override fun onSentence(index: Int, text: String) {
        link ?: return
        val now = System.currentTimeMillis()
        if (tick > 0) {
            val d = now - tick
            playedMs += d.coerceAtMost(MAX_SENTENCE_MS)
            // học tốc độ đọc thật của giọng (bỏ câu quá ngắn hay bị tạm dừng giữa chừng)
            if (tickChars >= 40 && d in 1500..MAX_SENTENCE_MS) {
                val c = tickChars / (d / 1000f) * rate().coerceIn(0.3f, 3f)
                if (c in 5f..40f) { cps = cps * 0.9f + c * 0.1f; sp?.edit()?.putFloat("cps", cps)?.apply() }
            }
            tick = 0
        }
        val ps = parts
        val i = ps.indexOf(text)
        if (i < 0 || ps.isEmpty()) { check(); return } // câu không thuộc bài (lời giới thiệu, tiêu đề)
        tick = now; tickChars = text.length
        if (i + 1 > best) best = i + 1
        check()
    }

    /** Đọc tới câu cuối, hoặc đã đọc quá nửa thời gian dự kiến: tính là đã đọc. */
    private fun check() {
        val l = link ?: return
        val ps = parts
        if (ps.isEmpty()) return
        val bySentence = best.toFloat() / ps.size
        val byTime = if (expectedMs > 0) playedMs.toFloat() / expectedMs else 0f
        val frac = maxOf(bySentence, byTime.coerceAtMost(1f))
        val before = progress[l] ?: 0f
        if (frac > before + 0.01f || (frac >= 0.5f && before < 0.5f)) {
            progress[l] = frac; save()
            if (before < 0.5f && frac >= 0.5f) readListeners.forEach { runCatching { it(l) } }
        }
    }

    private fun save() {
        val p = sp ?: return
        if (progress.size > 3000) progress.keys.take(progress.size - 2500).forEach { progress.remove(it) }
        val o = JSONObject()
        progress.forEach { (k, v) -> o.put(k, v.toDouble()) }
        p.edit().putString("m", o.toString()).apply()
    }

    private const val DEFAULT_CPS = 14f
    private const val MAX_SENTENCE_MS = 30_000L
}

/** Nội dung sẽ đọc của một bài: tóm tắt 3 câu (mặc định) hoặc toàn bài. */
object Reading {
    fun summaryFirst() = AppConfig.bool("doc_tom_tat")

    fun fullText(a: Article) = NewsRepository.cleanBody(a.body.ifBlank { a.summary })

    /** Tóm tắt của E2B nếu đã có, không thì 3 câu đầu bài (đoạn mở đầu báo thường đã tóm ý chính). */
    fun summary(a: Article): String {
        if (a.digest.isNotBlank()) return a.digest
        val sents = Speaker.splitSentences(fullText(a))
        val out = StringBuilder()
        var n = 0
        for (s in sents) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(s)
            n++
            if (n >= 3 && out.length >= 100) break
            if (out.length > 600) break
        }
        return out.toString()
    }

    fun textFor(a: Article, full: Boolean) = if (full || !summaryFirst()) fullText(a) else summary(a)
}

/**
 * Chạy nền sau mỗi lần cập nhật tin: E2B gắn loại + thẻ cho các bài chưa gắn (12 tiêu đề một lượt),
 * và viết tóm tắt 3 câu cho các bài vừa đưa ra danh sách.
 */
class NewsTagger(private val app: App) {
    @Volatile private var running = false

    suspend fun tagPending(maxArticles: Int = 120) {
        if (running) return
        running = true
        try {
            if (app.thermal.hot.value || app.news.articles.none { !it.aiTagged }) return
            // Đợi E4B nạp xong (không nạp hai mô hình cùng lúc cho máy đỡ nóng), rồi mới nạp E2B
            withTimeoutOrNull(180_000) { app.llmSmart.state.first { it !is LlmManager.State.Loading } }
            if (app.fast.state.value is LlmManager.State.Off) app.fast.refreshState()
            if (app.fast.state.value !is LlmManager.State.Ready) app.fast.initialize()
            if (app.fast.state.value !is LlmManager.State.Ready) { app.fast.markIdle(); return }
            AiLog.add("Gemma E2B", "nạp vào RAM để gắn chủ đề tin", "")
            var rounds = 0
            while (rounds * BATCH < maxArticles) {
                val batch = app.news.articles.filter { !it.aiTagged }.sortedByDescending { it.time }.take(BATCH)
                if (batch.isEmpty()) break
                if (app.thermal.hot.value) break
                val t0 = System.currentTimeMillis()
                val out = runCatching {
                    app.fast.oneShot(SYSTEM, prompt(batch), maxTokens = 40 * batch.size, background = true)
                }.getOrElse {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    delay(20_000) // bị việc khác chen ngang: đợi rồi thử lại
                    rounds++; continue
                }
                val parsed = parse(out, batch.size)
                app.news.patch(batch.mapIndexed { i, a ->
                    a.link to { cur: Article ->
                        val p = parsed[i]
                        NewsTags.withKeywords(cur.copy(
                            cats = ((p?.first ?: emptyList()) + cur.cats).distinct(),
                            tags = ((p?.second ?: emptyList()) + cur.tags).distinctBy { NewsTags.canon(it) }.take(8),
                            aiTagged = true,
                        ))
                    }
                }.toMap())
                AiLog.add(AiStatus.nameOf(app, app.fast), "gắn chủ đề ${batch.size} tin",
                    "%.1f giây: ".format((System.currentTimeMillis() - t0) / 1000.0) +
                        batch.mapIndexed { i, a -> "${a.title.take(30)} → ${parsed[i]?.let { (c, t) -> (c + t).joinToString(", ") } ?: "?"}" }.take(4).joinToString(" | "))
                rounds++
            }
        } finally {
            running = false
            // Gắn xong: gỡ E2B khỏi RAM ngay (tin mới về thì nạp lại)
            if (app.llmSmart.state.value is LlmManager.State.Ready && app.fast.state.value is LlmManager.State.Ready) {
                withContext(NonCancellable) { app.fast.release() }
                AiLog.add("Gemma E2B", "gắn chủ đề xong, đã gỡ khỏi RAM", "")
            }
        }
    }

    /** Tóm tắt 3 câu cho các bài vừa đọc tiêu đề (để khi anh chọn bài thì có sẵn). */
    suspend fun digest(list: List<Article>) {
        // E2B chỉ gắn chủ đề; tóm tắt sẵn nhờ Gemini (không có Gemini thì đọc 3 câu đầu bài, không bắt E4B làm nền khi đang lái)
        if (!Reading.summaryFirst() || !app.gemini.usable) return
        for (a in list) {
            val cur = app.news.articles.firstOrNull { it.link == a.link } ?: continue
            if (cur.digest.isNotBlank()) continue
            val body = Reading.fullText(cur)
            if (body.length < 400) continue // bài ngắn: đọc luôn cả bài
            val t0 = System.currentTimeMillis()
            val out = runCatching {
                app.gemini.oneShot(DIGEST_SYSTEM, "Tiêu đề: ${cur.title}\nNội dung: ${body.take(3000)}", 220, 8000)
            }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; return }
            val clean = Assistant.sanitize(out).replace(Regex("\\s+"), " ").trim()
            if (clean.length < 60 || clean.length > 900) continue
            app.news.patch(mapOf(cur.link to { x: Article -> x.copy(digest = clean) }))
            AiLog.add("Gemini", "tóm tắt sẵn 1 bài", "%.1f giây: ".format((System.currentTimeMillis() - t0) / 1000.0) + cur.title.take(50))
        }
    }

    companion object {
        private const val BATCH = 12
        private val SYSTEM = "Bạn là bộ gắn chủ đề cho tin tức. Chỉ trả lời đúng định dạng được yêu cầu, không giải thích."
        private val DIGEST_SYSTEM = "Bạn tóm tắt báo để đọc to cho người đang lái xe. Viết đúng 3 câu ngắn bằng tiếng Việt, đủ ý chính nhất " +
            "(ai, cái gì, con số quan trọng). Không mở đầu kiểu \"bài báo nói về\", không nhắc tác giả, giờ đăng, nguồn ảnh, quảng cáo. " +
            "Không markdown, không gạch đầu dòng."

        fun prompt(batch: List<Article>) = buildString {
            append("Gắn chủ đề cho từng tin. Mỗi tin một dòng, đúng dạng: số | loại | thẻ 1, thẻ 2, thẻ 3\n")
            append("- loại: chọn một trong: ").append(NewsTags.CAT_NAMES.joinToString(", ")).append("\n")
            append("- thẻ: 1 đến 4 thẻ ngắn: tên riêng chính trong tin (ví dụ GTA VI, RTX 5090, VinFast VF 3, iPhone 17), ")
            append("và ý chính nếu có trong danh sách: ").append(NewsTags.CONCEPT_NAMES.joinToString(", ")).append("\n\nDanh sách tin:\n")
            batch.forEachIndexed { i, a -> append(i + 1).append(". [").append(a.source).append("] ").append(a.title).append('\n') }
        }

        /** "3 | game | GTA VI, giảm giá" → (loại, thẻ) theo số thứ tự. */
        fun parse(out: String, n: Int): Map<Int, Pair<List<String>, List<String>>> {
            val m = mutableMapOf<Int, Pair<List<String>, List<String>>>()
            Regex("(?m)^\\s*(\\d{1,2})\\s*[|.):-]\\s*([^|\\n]+?)\\s*\\|\\s*(.*)$").findAll(out).forEach { r ->
                val i = r.groupValues[1].toInt() - 1
                if (i !in 0 until n) return@forEach
                val catRaw = Assistant.fold(r.groupValues[2].lowercase().trim())
                val cat = NewsTags.CAT_NAMES.firstOrNull { Assistant.fold(it) == catRaw || catRaw.contains(Assistant.fold(it)) }
                val tags = r.groupValues[3].split(',', ';').map { it.trim().trim('.', '"', '[', ']') }
                    .filter { it.length in 2..30 && Assistant.fold(it.lowercase()) != "khong" }
                    .map { t -> NewsTags.CONCEPT_NAMES.firstOrNull { Assistant.fold(it.lowercase()) == Assistant.fold(t.lowercase()) } ?: t }
                    .take(4)
                m[i] = listOfNotNull(cat?.takeIf { it != "khác" }) to tags
            }
            return m
        }
    }
}
