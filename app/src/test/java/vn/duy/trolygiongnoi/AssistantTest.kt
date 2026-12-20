package vn.duy.trolygiongnoi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTest {
    private fun isHeadlines(q: String): Boolean {
        val n = Assistant.fold(q.lowercase())
        return Regex("(doc|nghe|co|xem|ban).*(tin tuc|tin moi|ban tin|tieu de|thoi su|bao)").containsMatchIn(n)
    }

    @Test fun numbers() {
        assertEquals(3, Assistant.articleNumber("đọc tin số 3"))
        assertEquals(3, Assistant.articleNumber("đọc tin số ba"))
        assertEquals(12, Assistant.articleNumber("đọc bài 12"))
        assertEquals(1, Assistant.articleNumber("đọc tin đầu tiên"))
        assertEquals(11, Assistant.articleNumber("nghe tin thứ mười một"))
        assertEquals(null, Assistant.articleNumber("hãy đọc tin tức"))
        assertEquals(null, Assistant.articleNumber("đọc tin mới"))
    }

    @Test fun headlines() {
        assertTrue(isHeadlines("Hãy đọc tin tức"))
        assertTrue(isHeadlines("có tin mới không"))
        assertTrue(isHeadlines("đọc báo cho anh nghe"))
    }

    @Test fun sanitize() {
        assertEquals("Chào anh! Hôm nay đẹp trời.", Assistant.sanitize("**Chào anh!** 😀 Hôm nay đẹp trời."))
    }

    @Test fun split() {
        val s = Speaker.splitSentences("Câu thứ nhất khá dài đây. Câu thứ hai cũng dài vậy! Ngắn.")
        assertEquals(3, s.size)
    }

    @Test fun remember() {
        assertEquals("anh thích cà phê sữa đá", Assistant.REMEMBER.find("hãy nhớ rằng anh thích cà phê sữa đá")?.groupValues?.last())
        assertEquals("mai anh đi Đà Lạt", Assistant.REMEMBER.find("nhớ giúp anh là mai anh đi Đà Lạt")?.groupValues?.last())
        assertEquals(null, Assistant.REMEMBER.find("em có nhớ là hôm qua mưa không"))
    }

    @Test fun memoryWords() {
        val w = MemoryStore.words("Anh thích nghe nhạc Trịnh khi lái xe")
        assertTrue("nhac" in w && "trinh" in w && "anh" !in w)
    }

    @Test fun parseNumbers() {
        assertEquals(listOf(3, 1, 7), Assistant.parseNumbers("3, 1, 7, 3, 99", 10))
        assertEquals(emptyList<Int>(), Assistant.parseNumbers("0", 10))
    }

    private fun f(q: String) = Assistant.fold(q.lowercase())

    @Test fun webRouting() {
        assertTrue(Assistant.WEATHER.containsMatchIn(f("Thời tiết ở Đà Lạt hôm nay thế nào")))
        assertTrue(Assistant.WEATHER.containsMatchIn(f("chiều nay trời có mưa không")))
        assertTrue(Assistant.TRAFFIC.containsMatchIn(f("cao tốc Long Thành đang kẹt xe không")))
        assertTrue(Assistant.TRAFFIC.containsMatchIn(f("đường Nguyễn Văn Linh giờ này thế nào")))
        assertTrue(Assistant.LIVE.containsMatchIn(f("giá xăng hôm nay bao nhiêu")))
        assertTrue(!Assistant.LIVE.containsMatchIn(f("hôm nay anh mệt quá em ơi")))
        assertTrue(!Assistant.LIVE.containsMatchIn(f("đọc tin tức mới nhất")))
    }
}
