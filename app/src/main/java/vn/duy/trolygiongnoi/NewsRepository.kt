package vn.duy.trolygiongnoi

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale

data class Article(
    val title: String,
    val link: String,
    val source: String,
    val time: Long,
    val summary: String,
    val body: String,
    /** Loại tin lớn: game, công nghệ, xe hơi, phim, khác. */
    val cats: List<String> = emptyList(),
    /** Thẻ nhỏ: tên riêng (GTA VI, RTX 5090) và ý chính (giảm giá, ra mắt…). */
    val tags: List<String> = emptyList(),
    /** Tóm tắt 3 câu do E2B viết (trống = dùng 3 câu đầu bài). */
    val digest: String = "",
    /** E2B đã gắn thẻ cho bài này chưa. */
    val aiTagged: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("t", title).put("l", link).put("s", source)
        .put("time", time).put("sum", summary).put("b", body).apply {
            if (cats.isNotEmpty()) put("c", JSONArray(cats))
            if (tags.isNotEmpty()) put("tg", JSONArray(tags))
            if (digest.isNotBlank()) put("dg", digest)
            if (aiTagged) put("ai", true)
        }

    companion object {
        private fun strs(a: JSONArray?) = if (a == null) emptyList() else List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
        fun fromJson(o: JSONObject) = Article(
            o.getString("t"), o.getString("l"), o.getString("s"),
            o.optLong("time"), o.optString("sum"), o.optString("b"),
            strs(o.optJSONArray("c")), strs(o.optJSONArray("tg")), o.optString("dg"), o.optBoolean("ai"),
        )
    }
}

/**
 * Lấy tin mới từ các "trang truy cập" (RSS hoặc trang chủ báo), tải nội dung bài,
 * lọc bỏ quảng cáo / tin tài trợ, lưu vào bộ nhớ máy.
 */
class NewsRepository(private val context: Context, private val prefs: Prefs) {

    sealed class Status {
        data object Idle : Status()
        data class Loading(val done: Int, val total: Int) : Status()
        data class Ready(val count: Int, val at: Long) : Status()
        data class Error(val message: String) : Status()
    }

    private val cacheFile = File(context.filesDir, "news.json")
    /** Số tin của lần cập nhật gần nhất (nằm đầu danh sách, được ưu tiên đọc). */
    @Volatile var freshCount = 0; private set
    @Volatile var storeBytes = 0L; private set
    private fun hostLabel(u: String) = runCatching { java.net.URI(u).host.removePrefix("www.") }.getOrDefault(u)
    private val mutex = Mutex()

    @Volatile var articles: List<Article> = emptyList(); private set
    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status

    suspend fun loadCache() = withContext(Dispatchers.IO) {
        runCatching {
            if (!cacheFile.exists()) return@runCatching
            val arr = JSONArray(cacheFile.readText())
            articles = List(arr.length()) { Article.fromJson(arr.getJSONObject(it)).let { a -> NewsTags.withKeywords(a.copy(title = clean(a.title))) } }
            _status.value = Status.Ready(articles.size, cacheFile.lastModified())
            onUpdated?.invoke()
        }
    }

    /** Cập nhật vài bài (thẻ chủ đề, tóm tắt) rồi lưu lại kho. */
    suspend fun patch(changed: Map<String, (Article) -> Article>) = withContext(Dispatchers.IO) {
        if (changed.isEmpty()) return@withContext
        synchronized(this@NewsRepository) {
            articles = articles.map { a -> changed[a.link]?.invoke(a) ?: a }
        }
        runCatching { cacheFile.writeText(JSONArray(articles.map { it.toJson() }).toString()) }
    }

    /** Báo cho app biết kho tin vừa đổi (để gắn chủ đề cho tin mới). */
    var onUpdated: (() -> Unit)? = null

    @Volatile private var lastRefresh = 0L

    /** Chỉ tải lại khi tin đã cũ hơn [maxAgeMinutes] phút và không đang tải. */
    suspend fun refreshIfStale(maxAgeMinutes: Int) {
        if (mutex.isLocked) return
        val age = System.currentTimeMillis() - maxOf(lastRefresh, if (cacheFile.exists()) cacheFile.lastModified() else 0L)
        if (articles.isEmpty() || age > maxAgeMinutes * 60_000L) refresh()
    }

    suspend fun refresh() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val sources = prefs.sources
            if (sources.isEmpty()) {
                _status.value = Status.Error("Chưa có trang truy cập nào"); return@withContext
            }
            _status.value = Status.Loading(0, sources.size)
            // 1) Lấy danh sách bài từ từng nguồn
            val items = coroutineScope {
                sources.map { src -> async { runCatching { listItems(src) }.onFailure { Log.w(TAG, "src $src", it) }.getOrDefault(emptyList()) } }
                    .awaitAll()
            }
            // Xen kẽ các nguồn để tin không bị dồn một báo
            items.forEachIndexed { i, l -> Log.i(TAG, "${sources[i]}: ${l.size} tin") }
            val merged = interleave(items.map { l -> l.sortedByDescending { it.time } })
                .distinctBy { normalizeTitle(it.title) }.take(MAX_TOTAL)
            // Kho tin cũ (đã lưu trong máy): bài đã có nội dung thì không tải lại
            val old = articles.ifEmpty { runCatching { JSONArray(cacheFile.readText()).let { arr -> List(arr.length()) { Article.fromJson(arr.getJSONObject(it)) } } }.getOrDefault(emptyList()) }
            val oldByLink = old.associateBy { it.link }
            // 2) Tải nội dung từng bài (song song có giới hạn)
            val sem = Semaphore(4)
            var done = 0
            val full = coroutineScope {
                merged.map { item ->
                    async {
                        sem.withPermit {
                            val known = oldByLink[item.link]
                            // Bài đã lưu mà nội dung quá ngắn (lấy thiếu ở bản cũ): tải lại
                            val result = if (known != null && known.body.length >= SHORT_BODY) {
                                // Bài đã có trong kho: giữ nội dung, thẻ chủ đề, tóm tắt và giờ thấy lần đầu
                                item.copy(body = known.body, time = minOf(known.time.takeIf { it > 0 } ?: item.time, item.time),
                                    cats = known.cats, tags = known.tags, digest = known.digest, aiTagged = known.aiTagged)
                            } else {
                                val (body, pageTime) = runCatching { fetchBody(item.link) }.getOrDefault("" to null)
                                if (body == VIDEO_ONLY) null // bài chủ yếu là video, ít chữ: không lưu
                                else item.copy(body = body.ifBlank { item.summary }, time = pageTime ?: item.time)
                            }
                            synchronized(this@NewsRepository) { done++ }
                            _status.value = Status.Loading(done, merged.size)
                            result?.let { NewsTags.withKeywords(it) }
                        }
                    }
                }.awaitAll()
            }.filterNotNull().filter { it.body.isNotBlank() || it.title.isNotBlank() }
            val videoLinks = merged.map { it.link }.toSet() - full.map { it.link }.toSet()
            if (videoLinks.isNotEmpty()) AiLog.add("Tin tức", "bỏ ${videoLinks.size} bài chỉ có video", videoLinks.take(5).joinToString(" | "))
            // Giữ thứ tự xen kẽ các báo (mỗi báo đã xếp mới nhất trước), không dồn một báo lên đầu

            if (full.isEmpty()) {
                _status.value = Status.Error("Không lấy được tin (kiểm tra mạng hoặc link)")
                return@withContext
            }
            // 3) Gộp vào kho: tin mới lên đầu (được ưu tiên đọc), tin cũ không trùng xếp sau, giới hạn dung lượng
            val seenLinks = full.map { it.link }.toHashSet()
            val seenTitles = full.map { normalizeTitle(it.title) }.toHashSet()
            val older = old.filter { it.link !in seenLinks && normalizeTitle(it.title) !in seenTitles }
                .distinctBy { it.link }.sortedByDescending { it.time }
            // Gộp tin trùng giữa các báo (cùng một sự kiện, tiêu đề gần giống nhau)
            val (unique, dropped) = dedupeStories(full + older)
            val budget = AppConfig.int("kho_tin_mb", 50).coerceIn(5, 500) * 1024L * 1024L
            var used = 0L
            val store = ArrayList<Article>()
            for (a in unique) {
                val size = a.toJson().toString().toByteArray().size + 2L
                if (used + size > budget) break
                used += size; store += a
            }
            val oldLinks = old.map { it.link }.toHashSet()
            val freshUnique = unique.count { it.link in seenLinks }
            val newCount = unique.count { it.link in seenLinks && it.link !in oldLinks }
            freshCount = freshUnique
            articles = store
            lastRefresh = System.currentTimeMillis()
            runCatching { cacheFile.writeText(JSONArray(store.map { it.toJson() }).toString()) }
            storeBytes = used
            AiLog.add("Tin tức", "cập nhật xong, $newCount tin mới, kho ${store.size} tin",
                items.mapIndexed { i, l -> "${hostLabel(sources[i])}: ${l.size} tin" }.joinToString(", ") +
                    "; kho ${"%.1f".format(used / 1048576.0)} MB / ${budget / 1048576} MB" +
                    (if (dropped.isNotEmpty()) "; gộp ${dropped.size} tin trùng: " + dropped.take(5).joinToString(" | ") { it.title.take(50) } else ""))
            _status.value = Status.Ready(store.size, System.currentTimeMillis())
            onUpdated?.invoke()
        }
    }

    // ------------------------------------------------------------------

    private fun interleave(lists: List<List<Article>>): List<Article> {
        val out = mutableListOf<Article>()
        val max = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) for (l in lists) if (i < l.size) out += l[i]
        return out
    }

    private fun get(url: String) = Jsoup.connect(url)
        .userAgent(UA)
        .timeout(15_000)
        .followRedirects(true)
        .ignoreContentType(true)
        .maxBodySize(5 * 1024 * 1024)
        .execute()

    private fun listItems(url: String): List<Article> {
        val res = get(url)
        val body = res.body()
        val type = res.contentType().orEmpty()
        val head = body.take(600).lowercase()
        return if (type.contains("xml") || head.contains("<rss") || head.contains("<feed")) {
            parseFeed(body, url)
        } else {
            val doc = Jsoup.parse(body, res.url().toString())
            val rss = doc.select("link[type=application/rss+xml], link[type=application/atom+xml]")
                .firstOrNull()?.absUrl("href")
            // Trang chuyên mục (vd. /tin-game/): ưu tiên bài trên chính trang đó, RSS chung của báo chỉ là dự phòng
            val isSection = runCatching { URI(url).path.trim('/') }.getOrDefault("").isNotEmpty()
            val scraped = if (isSection || rss.isNullOrBlank()) scrapeHome(doc) else emptyList()
            if (scraped.size >= 4 || rss.isNullOrBlank()) scraped
            else runCatching { parseFeed(get(rss).body(), rss) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: scraped.ifEmpty { scrapeHome(doc) }
        }
    }

    private fun parseFeed(xml: String, url: String): List<Article> {
        val doc = Jsoup.parse(xml, url, Parser.xmlParser())
        val source = sourceName(url)
        val entries = doc.select("item").ifEmpty { doc.select("entry") }
        return entries.mapNotNull { e ->
            val title = clean(e.selectFirst("title")?.text().orEmpty())
            val link = e.selectFirst("link")?.let { l -> l.text().ifBlank { l.attr("href") } }?.trim().orEmpty()
            if (title.length < 8 || link.isBlank() || isAd(title, link)) return@mapNotNull null
            val descHtml = e.selectFirst("description, summary, content")?.text().orEmpty()
            val summary = clean(Jsoup.parse(descHtml).text())
            val date = e.selectFirst("pubDate, published, updated, dc|date")?.text().orEmpty()
            Article(title, link, source, parseDate(date), summary, "")
        }.take(PER_SOURCE)
    }

    /** Trang chủ không có RSS: lấy các link bài viết có tiêu đề dài. */
    private fun scrapeHome(doc: Document): List<Article> {
        val host = runCatching { URI(doc.location()).host }.getOrNull().orEmpty()
        val source = sourceName(doc.location())
        val now = System.currentTimeMillis()
        fun pick(selector: String) = doc.select(selector)
            .asSequence()
            .mapNotNull { a ->
                val href = a.absUrl("href").substringBefore('#')
                // Thẻ bài thường gói cả tiêu đề, tác giả, giờ: ưu tiên chữ trong thẻ tiêu đề bên trong
                val inner = a.selectFirst("h1, h2, h3, h4, h5, [class*=title]")?.text().orEmpty()
                val title = clean(a.attr("title").ifBlank { inner.ifBlank { a.ownText().ifBlank { a.text() } } })
                val h = runCatching { URI(href).host }.getOrNull().orEmpty()
                if (title.split(' ').size < 6 || !h.endsWith(host.removePrefix("www.")) || isAd(title, href)) null
                else if (!ARTICLE_LINK.containsMatchIn(href)) null
                else Article(title, href, source, 0L, "", "")
            }
            .distinctBy { it.link }
            .take(PER_SOURCE)
            .toList()
        val first = pick("h1 a[href], h2 a[href], h3 a[href], h4 a[href], a[href][title]")
        val list = if (first.size >= 4) first else (first + pick("a[href]")).distinctBy { it.link }.take(PER_SOURCE)
        // Trang chủ không ghi giờ: giữ thứ tự trên trang (bài trên cùng là mới nhất)
        return list.mapIndexed { i, a -> a.copy(time = now - i * 60_000L) }
    }

    /** Tải nội dung bài; kèm giờ đăng ghi trong trang (nếu có) để xếp "mới nhất" cho đúng. */
    private fun fetchBody(url: String): Pair<String, Long?> = extractBody(get(url).body(), url)

    /** Lấy thân bài từ HTML (tách riêng để kiểm thử với trang thật đã lưu). */
    internal fun extractBody(html: String, url: String): Pair<String, Long?> {
        val doc = Jsoup.parse(html, url)
        val pageTime = doc.selectFirst("meta[property=article:published_time], meta[itemprop=datePublished], meta[name=pubdate], meta[name=publishdate], time[datetime]")
            ?.let { it.attr("content").ifBlank { it.attr("datetime") } }?.let { parseDateOrNull(it) }
            ?.takeIf { it <= System.currentTimeMillis() + 3_600_000 }
        val video = hasVideo(doc, url) // xem trước khi bỏ thẻ video/iframe
        doc.select(JUNK_TAGS).remove()
        // Bỏ khối quảng cáo/liên quan, nhưng không bỏ chính khung thân bài (VnExpress đặt class "block_ads_connect" lên thân bài)
        val bodySelectors = RemoteConfig.rules.articleSelectors + ARTICLE_SELECTORS
        doc.select("[class~=$JUNK_ATTR], [id~=$JUNK_ATTR]")
            .filterNot { el -> bodySelectors.any { sel -> runCatching { el.`is`(sel) }.getOrDefault(false) } }
            .forEach { it.remove() }
        RemoteConfig.rules.junkSelectors.forEach { sel -> runCatching { doc.select(sel).remove() } }
        doc.select("[style*=display:none], [hidden], [aria-hidden=true]").remove()
        val container = (RemoteConfig.rules.articleSelectors + ARTICLE_SELECTORS)
            .firstNotNullOfOrNull { runCatching { doc.selectFirst(it) }.getOrNull() }
            ?: bestContainer(doc)
            ?: return "" to pageTime
        // Đoạn mở đầu (sapo) nằm ngoài thân bài ở VnExpress
        val sapo = doc.selectFirst("p.description, p.short_intro, h2.description, div.sapo, h2.sapo")?.let { clean(it.text()) }.orEmpty()
        val paragraphs = (listOfNotNull(sapo.takeIf { it.length >= 40 }) + container.select("p").ifEmpty { listOf(container) }.map { it.text() }).asSequence()
            .map { clean(it) }
            .map { it.replace(TITLE_JUNK, "").trim() }
            .distinct()
            .filter { p -> p.length >= 40 && !isAdParagraph(p) && !BYLINE.containsMatchIn(p) }
        val text = StringBuilder()
        for (p in paragraphs) {
            if (text.length + p.length > MAX_BODY) break
            text.append(p).append('\n')
        }
        val body = cleanBody(text.toString())
        if (body.length < VIDEO_MAX_TEXT && video) return VIDEO_ONLY to pageTime
        return body to pageTime
    }

    /** Trang có video chính (thẻ video, YouTube, khung video của báo, hoặc báo cho biết đây là bài video). */
    private fun hasVideo(doc: Document, url: String): Boolean =
        url.contains("video.", true) || url.contains("/video/", true) ||
            doc.selectFirst("meta[property=og:type][content*=video], meta[property=og:video], meta[property=og:video:url]") != null ||
            doc.selectFirst("video, iframe[src*=youtube], iframe[src*=player], [class*=box_embed_video], [class*=video-player], [data-component-type=video]") != null

    /** Khối nào có nhiều chữ trong thẻ <p> nhất thì coi là thân bài. */
    private fun bestContainer(doc: Document): Element? =
        doc.select("article, main, div, section")
            .maxByOrNull { el -> el.children().filter { it.tagName() == "p" }.sumOf { it.text().length } }

    private fun isAd(title: String, link: String): Boolean {
        val t = title.lowercase()
        val l = link.lowercase()
        val r = RemoteConfig.rules
        return (AD_TITLE + r.adTitles).any { t.contains(it) } || (AD_LINK + r.adLinks).any { l.contains(it) }
    }

    private fun isAdParagraph(p: String): Boolean {
        val s = p.lowercase()
        return (AD_PARAGRAPH + RemoteConfig.rules.adParagraphs).any { s.contains(it) } || s.startsWith(">>") || s.startsWith("xem thêm")
    }

    private fun clean(s: String) = Parser.unescapeEntities(s, false).replace(Regex("\\s+"), " ").trim()
        .replace(TITLE_JUNK, "").trim()

    private fun normalizeTitle(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun sourceName(url: String): String {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty().removePrefix("www.")
        // VnExpress có nhiều chuyên mục: ghi rõ chuyên mục để gắn đúng loại tin (xe, phim)
        if (host.contains("vnexpress")) {
            val path = runCatching { URI(url).path }.getOrNull().orEmpty()
            when {
                path.contains("oto-xe-may") -> return "VnExpress Xe"
                path.contains("phim") || path.contains("giai-tri") -> return "VnExpress Phim"
            }
        }
        return KNOWN_NAMES.entries.firstOrNull { host.contains(it.key) }?.value
            ?: host.substringBefore('.').replaceFirstChar { it.uppercase() }
    }

    private fun parseDateOrNull(s: String): Long? {
        if (s.isBlank()) return null
        for (f in DATE_FORMATS) runCatching { return SimpleDateFormat(f, Locale.US).parse(s.trim())!!.time }
        return null
    }

    private fun parseDate(s: String): Long {
        if (s.isBlank()) return System.currentTimeMillis()
        for (f in DATE_FORMATS) {
            runCatching { return SimpleDateFormat(f, Locale.US).parse(s.trim())!!.time }
        }
        return System.currentTimeMillis()
    }

    companion object {
        private const val TAG = "News"
        private const val PER_SOURCE = 12
        private const val MAX_TOTAL = 40
        private const val MAX_BODY = 6000
        private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

        private const val JUNK_TAGS =
            "script, style, noscript, iframe, ins, aside, nav, footer, header, form, button, svg, video, audio, figure, figcaption, table.picture, table.tplCaption, .box-tinlienquan"

        /** Regex lớp/id của khối quảng cáo, tài trợ, tin liên quan, chia sẻ... */
        private const val JUNK_ATTR =
            "(?i)(^|[\\s_-])(ads?|adv|advert\\w*|banner\\w*|qc|quangcao|quang-cao|sponsor\\w*|tai-tro|taitro|promo\\w*|related\\w*|lien-quan|tinlienquan|tin-lien-quan|recommend\\w*|social|share\\w*|comment\\w*|newsletter|outbrain|taboola|eclick|admicro|adsbygoogle|google-auto-placed|box-category|readmore|xem-them|author\\w*|byline|post-meta|entry-meta|article-meta|meta-info|publish\\w*|datetime|time-ago|post-date|entry-date)([\\s_-]|$)"

        /** Link trông giống bài viết: .html, .chn (GenK, Autopro), mã số dài, /năm/, /bai-viet/.../12345 (Moveek), slug dài (VietGame). */
        /** Phần thừa trong tiêu đề: "... - Tin Game" (VietGame), "Tin điện ảnh ..."/"Đánh giá phim ..." (Moveek). */
        private val TITLE_JUNK = Regex(
            """\s*[-–|]\s*Tin Game\s*$|^(Tin điện ảnh|Đánh giá phim)\s+""" +
                // "... linhhuynh0257 · 17:45 18/12", "... 13:59 17/12", "... 2 giờ trước", "... - 20/12/2026"
                """|(\s+[\p{L}\p{N}_.]+\s*[·•|]\s*|\s+)\d{1,2}[:h]\d{2}(\s+\d{1,2}/\d{1,2}(/\d{2,4})?)?\s*$""" +
                """|\s*[·•|-]?\s*\d{1,2}/\d{1,2}/\d{2,4}\s*$|\s*[·•|-]?\s*\d+\s+(phút|giờ|ngày|tuần)\s+trước\s*$""",
            RegexOption.IGNORE_CASE,
        )
        /** Dòng tác giả, giờ đăng, nguồn ảnh... trong thân bài. */
        private val BYLINE = Regex(
            """^(tác giả|người viết|bài(:| viết:)|đăng lúc|cập nhật lúc|cập nhật:)(?!\p{L}).{0,80}$|^(nguồn|ảnh)\s*[:\-–].{0,80}$|^theo\s+[\p{L}\p{N} .&-]{2,40}$|^[\p{L}\p{N}_. ]{2,40}\s*[·•|-]\s*\d{1,2}[:h]\d{2}|^\d{1,2}[:h]\d{2}.{0,20}\d{1,2}/\d{1,2}|^(thứ (hai|ba|tư|năm|sáu|bảy)|chủ nhật),?\s+\d{1,2}/\d{1,2}""",
            RegexOption.IGNORE_CASE,
        )

        private val ARTICLE_LINK = Regex(
            """\.(html?|htm|chn)$|-\d{5,}|/\d{4}/|/\d{4,}/?$|/[a-z0-9]+(-[a-z0-9]+){4,}/?$""",
            RegexOption.IGNORE_CASE,
        )

        /** Bài dưới ngần này ký tự mà có video: coi là bài video, không lưu. */
        private const val VIDEO_MAX_TEXT = 600
        /** Nội dung đã lưu ngắn hơn ngần này: lần cập nhật sau tải lại. */
        private const val SHORT_BODY = 300
        private const val VIDEO_ONLY = "\u0000video"

        private val ARTICLE_SELECTORS = listOf(
            "div.knc-content",                 // GenK, Autopro (VCCorp)
            "div.detail-cmain", "div#ContentDetail", "div.contentdetail",
            "article.fck_detail", "div.fck_detail", // VnExpress (trang cho điện thoại dùng div)
            "div.detail-content",              // Tuổi Trẻ, Thanh Niên, Người Lao Động
            "div.singular-content",            // Dân Trí
            "div.the-article-body",            // Znews
            "div.maincontent", "div.content-detail", // Vietnamnet
            "div.art-body",                    // Lao Động
            "#article_body",                   // 24h
            "div.detail__content", "div.article-content", "div.article__body",
            "div.cms-body", "div.entry-content", "div[itemprop=articleBody]",
        )

        private val AD_TITLE = listOf("[qc]", "(qc)", "quảng cáo", "tài trợ", "[pr]", "khuyến mãi", "ưu đãi", "giảm giá", "mua ngay")
        private val AD_LINK = listOf("eclick", "adnet", "admicro", "sponsor", "/ads/", "doubleclick", "/quang-cao", "/pr/")
        private val AD_PARAGRAPH = listOf(
            "quảng cáo", "nội dung tài trợ", "bài viết được tài trợ", "đọc thêm", "tin liên quan",
            "theo dõi chúng tôi", "tải ứng dụng", "liên hệ quảng cáo", "bình luận", "đăng ký nhận tin",
            "hotline",
        )

        // ---------------- Lọc rác trong thân bài (chú thích ảnh, nguồn, tác giả, "Xem thêm") ----------------

        /** Chú thích nằm giữa đoạn: "(Ảnh: Reuters)", "(Ảnh minh họa)", "(Nguồn: …)", "Ảnh: GenK". */
        private val INLINE_JUNK = Regex(
            """\((?:ảnh|hình|nguồn|video|clip|đồ họa|đồ hoạ|photo|source)[^()]{0,80}\)|\[(?:ảnh|hình|nguồn|video)[^\[\]]{0,80}\]""" +
                """|(?<![\p{L}])(?:Ảnh|Hình ảnh|Nguồn ảnh|Ảnh chụp màn hình)\s*:\s*[^.!?]{1,60}$""",
            RegexOption.IGNORE_CASE,
        )
        /** Cả câu/dòng là rác: "Xem thêm: …", "Đọc thêm …", "Nguồn: …", "Theo VnExpress", tên tác giả ở cuối bài. */
        private val JUNK_LINE = Regex(
            """^(xem thêm|đọc thêm|tham khảo thêm|xem tiếp|tin liên quan|bài liên quan|có thể bạn quan tâm|video:|clip:|>>|►|➤)""" +
                """|^(nguồn|ảnh|hình|tác giả|người viết|biên tập|tổng hợp|lược dịch)\s*[:\-–]\s*[\p{L}\p{N} .,&/()-]{0,60}$""" +
                """|^theo\s+[\p{L}\p{N} .&-]{2,40}$""",
            RegexOption.IGNORE_CASE,
        )

        /** Làm sạch thân bài (dùng cả cho bài đã lưu từ bản cũ). */
        fun cleanBody(body: String): String {
            val lines = body.split('\n').map { line ->
                line.replace(INLINE_JUNK, "").replace(Regex("\\s{2,}"), " ").trim()
            }.filter { l -> l.isNotBlank() && !JUNK_LINE.containsMatchIn(l) && !BYLINE.containsMatchIn(l) }
                .toMutableList()
            // Dòng cuối rất ngắn, không có dấu câu (thường là tên tác giả hoặc nguồn) thì bỏ
            while (lines.isNotEmpty()) {
                val last = lines.last()
                val words = last.split(' ').size
                if (lines.size > 1 && words <= 6 && !last.trimEnd().endsWith('.') && !last.trimEnd().endsWith('!') && !last.trimEnd().endsWith('?')) lines.removeAt(lines.lastIndex)
                else break
            }
            return lines.joinToString("\n").trim()
        }

        private fun wordSet(title: String): Set<String> =
            Assistant.fold(title.lowercase()).split(Regex("[^a-z0-9]+")).filter { it.length >= 2 && it !in DUP_STOP }.toSet()
        private val DUP_STOP = setOf("va", "cua", "cho", "voi", "la", "co", "cac", "nhung", "mot", "duoc", "khi", "trong", "tai", "ve", "tu", "den", "nay", "da", "se", "thi", "bi", "nhu")

        /** Giữ tin đầu tiên của mỗi câu chuyện; tin sau trùng ý (tiêu đề giống ≥ 60%) bị bỏ. */
        fun dedupeStories(list: List<Article>, threshold: Double = 0.6): Pair<List<Article>, List<Article>> {
            val kept = ArrayList<Article>(); val keptSets = ArrayList<Set<String>>(); val dropped = ArrayList<Article>()
            for (a in list) {
                val w = wordSet(a.title)
                val dup = w.size >= 4 && keptSets.any { k ->
                    if (k.size < 4) false else {
                        val inter = w.count { it in k }
                        inter.toDouble() / (w.size + k.size - inter) >= threshold
                    }
                }
                if (dup) dropped += a else { kept += a; keptSets += w }
            }
            return kept to dropped
        }
        private val KNOWN_NAMES = mapOf(
            "vnexpress" to "VnExpress", "tuoitre" to "Tuổi Trẻ", "thanhnien" to "Thanh Niên",
            "dantri" to "Dân Trí", "vietnamnet" to "Vietnamnet", "znews" to "Znews", "zingnews" to "Znews",
            "nld" to "Người Lao Động", "laodong" to "Lao Động", "24h" to "24h", "vtv" to "VTV",
            "genk" to "GenK", "autopro" to "Autopro", "vietgame" to "VietGame", "moveek" to "Moveek",
            "baomoi" to "Báo Mới", "cafef" to "CafeF", "vov" to "VOV", "nhandan" to "Nhân Dân",
        )
        private val DATE_FORMATS = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yy HH:mm:ss Z", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd HH:mm:ss",
        )
    }
}
