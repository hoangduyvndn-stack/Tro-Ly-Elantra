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
}
