package vn.duy.trolygiongnoi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewsTagsTest {
    private fun art(title: String, link: String, time: Long, body: String = "") =
        NewsTags.withKeywords(Article(title, link, "X", time, "", body))

    private val pool = listOf(
        art("Steam giảm giá 90% loạt game hành động hay nhất năm", "https://vietgame.asia/a-1", 5),
        art("Rockstar công bố trailer thứ ba của GTA VI", "https://vietgame.asia/a-2", 9),
        art("Cấu hình đề nghị cho GTA 6 trên PC lộ diện", "https://genk.vn/b-3.chn", 7),
        art("VinFast VF 3 giảm giá mạnh dịp cuối năm", "https://autopro.com.vn/c-4.chn", 8),
        art("Epic Games tặng miễn phí game kinh dị tuần này", "https://genk.vn/d-5.chn", 3),
        art("Đánh giá RTX 5090: card đồ hoạ mạnh nhất hiện nay", "https://genk.vn/e-6.chn", 6),
    )

    @Test fun parseQuerySplitsIntoTags() {
        val q = NewsTags.parseQuery("đọc các chủ đề về các game giảm giá")
        assertEquals(listOf("game"), q.cats)
        assertEquals(listOf("giảm giá"), q.concepts)
        assertTrue(q.words.isEmpty())
        val g = NewsTags.parseQuery("đọc tin về GTA 6")
        assertEquals(listOf("gta", "6"), g.words)
        assertEquals("GTA 6", g.label)
    }

    @Test fun keywordTags() {
        val a = pool[1]
        assertTrue(a.cats.contains("game"))
        assertTrue(a.tags.any { NewsTags.canon(it) == "gta 6" })
        assertTrue(a.tags.contains("trailer"))
        assertTrue(pool[0].tags.contains("giảm giá"))
        assertTrue(pool[3].cats.contains("xe hơi"))
        assertTrue(NewsTags.entities("Đánh giá RTX 5090: card đồ hoạ mạnh nhất").contains("RTX 5090"))
    }

    @Test fun gameAndDiscountMustBothMatchNewestFirst() {
        val m = NewsTags.match(NewsTags.parseQuery("đọc tin game giảm giá"), pool)
        assertTrue(m.exact)
        // game + giảm giá: Steam (giảm giá) và Epic (miễn phí); không lấy VinFast (xe) hay GTA trailer (không giảm giá)
        assertEquals(listOf("https://vietgame.asia/a-1", "https://genk.vn/d-5.chn"), m.list.map { it.link })
    }

    @Test fun gtaRomanAndDigitsAreSame() {
        val m = NewsTags.match(NewsTags.parseQuery("tin về GTA VI"), pool)
        assertEquals(listOf("https://vietgame.asia/a-2", "https://genk.vn/b-3.chn"), m.list.map { it.link })
    }

    @Test fun relaxesWhenNothingMatchesAll() {
        val m = NewsTags.match(NewsTags.parseQuery("tin phim giảm giá"), pool)
        assertFalse(m.exact)
        assertTrue(m.list.isNotEmpty())
        assertTrue(m.list.all { it.tags.contains("giảm giá") })
    }

    @Test fun taggerOutputParse() {
        val out = "1 | game | GTA VI, trailer\n2 | xe hơi | VinFast VF 3, Giảm giá\n3 | khác | KHONG"
        val p = NewsTagger.parse(out, 3)
        assertEquals(listOf("game") to listOf("GTA VI", "trailer"), p[0])
        assertEquals(listOf("xe hơi") to listOf("VinFast VF 3", "giảm giá"), p[1])
        assertEquals(emptyList<String>(), p[2]!!.first)
    }

    @Test fun cleanBodyRemovesCaptionsAndAuthor() {
        val body = "Xe được trang bị động cơ mới mạnh hơn (Ảnh: Hyundai). Giá bán dự kiến công bố tháng sau.\n" +
            "Xem thêm: Những mẫu xe đáng chú ý nhất năm\n" +
            "Theo Reuters\n" +
            "Nhiều đại lý đã nhận đặt cọc từ tuần trước với số lượng lớn.\n" +
            "Nguyễn Văn An"
        val c = NewsRepository.cleanBody(body)
        assertFalse(c.contains("Ảnh"))
        assertFalse(c.contains("Xem thêm"))
        assertFalse(c.contains("Reuters"))
        assertFalse(c.contains("Nguyễn Văn An"))
        assertTrue(c.contains("Giá bán dự kiến"))
        assertTrue(c.contains("đặt cọc"))
        // không bỏ nhầm câu bắt đầu bằng "Ảnh hưởng" hay "Theo báo cáo…" dài
        val keep = "Ảnh hưởng của bão khiến nhiều tuyến đường bị ngập sâu.\nTheo báo cáo của hãng, doanh số tháng này tăng hơn 20% so với tháng trước."
        assertEquals(keep, NewsRepository.cleanBody(keep))
    }

    @Test fun dedupeAcrossSources() {
        val a = Article("Hyundai Elantra 2027 ra mắt tại Việt Nam giá từ 599 triệu đồng", "https://autopro.com.vn/x.chn", "Autopro", 1, "", "")
        val b = Article("Hyundai Elantra 2027 ra mắt Việt Nam, giá từ 599 triệu đồng", "https://genk.vn/y.chn", "GenK", 2, "", "")
        val c = Article("Kia K3 2027 ra mắt Việt Nam giá từ 549 triệu đồng", "https://genk.vn/z.chn", "GenK", 3, "", "")
        val (kept, dropped) = NewsRepository.dedupeStories(listOf(a, b, c))
        assertEquals(listOf(a, c), kept)
        assertEquals(listOf(b), dropped)
    }

    @Test fun summaryIsFirstSentences() {
        val body = "Câu thứ nhất nói về chiếc xe mới ra mắt hôm nay. Câu thứ hai nói giá bán khoảng sáu trăm triệu. " +
            "Câu thứ ba nói thời điểm giao xe vào tháng sau. Câu thứ tư là chi tiết phụ không cần đọc ngay."
        val s = Reading.summary(Article("T", "l", "s", 0, "", body))
        assertTrue(s.contains("Câu thứ ba"))
        assertFalse(s.contains("Câu thứ tư"))
    }

    @Test fun newRoutes() {
        assertEquals("full", Assistant.routeName("đọc hết bài", newsMode = true))
        assertEquals("full", Assistant.routeName("đọc toàn bộ bài số 2", newsMode = true))
        assertEquals("misread", Assistant.routeName("đọc nhầm rồi", newsMode = true))
        assertEquals("misread", Assistant.routeName("em đọc sai rồi"))
        assertEquals("topic", Assistant.routeName("đọc các tin về game giảm giá"))
        assertEquals("topic", Assistant.routeName("đọc tin giảm giá"))
        assertEquals("headlines", Assistant.routeName("hãy đọc tin tức"))
    }

    @Test fun drivingSessionFixes() {
        assertEquals("headlines", Assistant.routeName("đọc cho tôi một số tin tức mới nhất"))
        assertEquals("headlines", Assistant.routeName("đọc cho tôi một số tin tức"))
        assertEquals("restart", Assistant.routeName("khởi động lại"))
        assertEquals("restart", Assistant.routeName("Elantra khởi động lại đi"))
        assertEquals("route_info", Assistant.routeName("từ đại đi đến 92 lê duẩn thì tốn bao nhiêu thời gian"))
        assertEquals(null, Assistant.originOf("từ đại đi đến 92 lê duẩn thì tốn bao nhiêu thời gian"))
        assertEquals("92 lê duẩn", Assistant.destOf("từ đại đi đến 92 lê duẩn thì tốn bao nhiêu thời gian"))
        assertEquals("llm", Assistant.routeName("hãy gợi ý tôi một món ăn ngon tối nay"))
        assertEquals("summarize", Assistant.routeName("tóm tắt tin số 2"))
    }

    @Test fun newTopicsDoNotBecomeCars() {
        val a = NewsTags.parseQuery("tìm cho tôi tin tức về avenger đêm nay")
        assertTrue(a.cats.isEmpty())
        assertEquals(listOf("avenger"), a.words)
        assertEquals(listOf("phim"), a.inferred)
        val g = NewsTags.parseQuery("hãy tìm cho tôi tin tức về gta 5")
        assertTrue(g.cats.isEmpty())
        assertEquals(listOf("game"), g.inferred)
        val r = NewsTags.parseQuery("đọc cho tôi tin tức về thị trường ram")
        assertEquals(listOf("thị trường"), r.concepts)
        assertEquals(listOf("công nghệ"), r.inferred)
        // không có tin GTA 5: chỉ nới sang tin game, không bao giờ đọc tin xe
        val pool2 = pool + art("Toyota ra mắt mẫu xe mới", "https://autopro.com.vn/x-9.chn", 10)
        val m = NewsTags.match(NewsTags.parseQuery("tin về Minecraft 2"), pool2)
        assertTrue(m.list.isEmpty() || m.list.all { it.cats.contains("game") })
        val m2 = NewsTags.match(g, pool2)
        assertTrue(m2.list.none { it.cats.contains("xe hơi") })
    }

    @Test fun elantraIsATopicWord() {
        val q = NewsTags.parseQuery("Hãy đọc tôi các tin về xe elantra")
        assertEquals(listOf("xe hơi"), q.cats)
        assertEquals(listOf("elantra"), q.words)
    }

    @Test fun routeQuestions() {
        assertEquals("route_best", Assistant.routeName("Tuyến đường nào tôi đi sẽ là hợp lý nhất"))
        assertEquals("route_best", Assistant.routeName("nên đi đường nào tới sân bay"))
        assertEquals("Chung cư ori garden phường hải vân", Assistant.clarifiedQuery("chung cư ori garden", "Chung cư ori garden ở phường hải vân"))
        assertEquals("ori garden phường Hải Vân", Assistant.clarifiedQuery("ori garden", "ở phường Hải Vân"))
        assertEquals(listOf("hai van"), Traffic.areaTokens("Chung cư ori garden phường hải vân"))
        assertTrue(Assistant.ROUTEISH.containsMatchIn(Assistant.fold("quãng đường từ đây về nhà bao xa")))
        // câu trả lời ngắn về vị trí thì ghép, câu hỏi mới thì không
        assertTrue(Assistant.isClarification("chung cư origarden ở phường hải văn", "llm"))
        assertTrue(Assistant.isClarification("ở phường Hải Vân", "llm"))
        assertFalse(Assistant.isClarification("đường đi đến hội an có kẹt xe không", Assistant.routeName("đường đi đến hội an có kẹt xe không")))
        assertFalse(Assistant.isClarification("đường đi đến hội an hiện tại có kẹt xe không", "llm"))
        assertFalse(Assistant.isClarification("đọc tin tức đi", "headlines"))
        assertTrue(Traffic.nameMatches("chung cư origarden", "The Ori Garden"))
        assertEquals("đường Nguyễn Thành Long, quận Liên Chiểu", Traffic.shortAddr("Nguyễn Thành Long, Nguyễn Thành Long, quận Liên Chiểu, Đà Nẵng, Việt Nam"))
    }

    @Test fun greetingMustMatchTimeOfDay() {
        assertFalse(Assistant.greetingOk("Chào anh, chiều nay anh muốn ăn gì?", "sáng"))
        assertFalse(Assistant.greetingOk("Chào buổi sáng anh, sáng nay ăn gì chưa?", "sáng"))
        assertTrue(Assistant.greetingOk("Chào buổi sáng anh, em sẵn sàng rồi. Có 12 tin mới.", "sáng"))
        assertTrue(Assistant.greetingOk("Chào anh, mọi thứ sẵn sàng.", "tối"))
    }

    @Test fun commandsWhileReadingNews() {
        assertNotNull(WakeEngine.newsCommand("đọc tin số 2", "Theo Genk, chiếc điện thoại mới ra mắt hôm qua."))
        assertNotNull(WakeEngine.newsCommand("tìm tin khác", ""))
        assertNotNull(WakeEngine.newsCommand("đọc hết bài", ""))
        assertNull(WakeEngine.newsCommand("hôm nay trời đẹp quá ha", ""))
        assertNull(WakeEngine.newsCommand("tin", ""))
        // tiếng loa đọc lại chính câu đang đọc thì bỏ qua
        assertNull(WakeEngine.newsCommand("tin số 2 genk điện thoại mới", "Tin số 2, Genk: điện thoại mới ra mắt."))
    }

    @Test fun conversationModes() {
        assertEquals(Assistant.Mode.NEWS, Assistant.parseIntent("TIN: đọc tin về game")?.first)
        assertEquals("đọc tin về game", Assistant.parseIntent("TIN: đọc tin về game")?.second)
        assertEquals(Assistant.Mode.TRAFFIC, Assistant.parseIntent("DUONG: đường đến Hội An có kẹt xe không")?.first)
        assertEquals(Assistant.Mode.CHAT, Assistant.parseIntent("CHUYEN")?.first)
        val ask = Assistant.parseIntent("HOI")
        assertNotNull(ask); assertNull(ask!!.first)
        assertNull(Assistant.parseIntent("tôi không biết"))
        assertEquals(Assistant.Mode.NEWS, Assistant.domainOf(Assistant.routeName("đọc cho tôi tin tức mới nhất")))
        assertEquals(Assistant.Mode.NEWS, Assistant.domainOf(Assistant.routeName("tìm tin tức về chủ đề phim")))
        assertEquals(Assistant.Mode.TRAFFIC, Assistant.domainOf(Assistant.routeName("đoạn đường đi đến Hội An có bị kẹt xe không")))
        assertNull(Assistant.domainOf("restart"))
    }

    @Test fun roadOnRoute() {
        assertEquals("nguyễn tất thành", Assistant.roadOf("Ngoài đường nguyễn tất thành có đang kẹt xe không?"))
        assertEquals("Nguyễn Văn Linh", Assistant.roadOf("đường Nguyễn Văn Linh thế nào"))
        assertEquals("cầu Rồng", Assistant.roadOf("cầu Rồng có đông không"))
        assertNull(Assistant.roadOf("Đường đến chung cư ori garden có kẹt xe không?"))
        assertNull(Assistant.roadOf("đoạn đường đó có kẹt không"))
        assertNull(Assistant.roadOf("đường đi Hội An bao xa"))
    }
}
