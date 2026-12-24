package vn.duy.trolygiongnoi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualTest {
    private val idx = ManualStore.Index(listOf(
        ManualStore.Chunk("Catalogue", "", "Thông số bản N Line", "Động cơ 1.6 T-GDi công suất 204 PS (mã lực), mô men xoắn 265 Nm, lốp 235/40R18, tiêu thụ nhiên liệu hỗn hợp 5,83", priority = true),
        ManualStore.Chunk("2-12", "Tổng quan", "Lốp và bánh xe", "Áp suất lốp nguội 230 kPa (2,3 bar, 33 psi) cho lốp 235/40 R18. Lực siết đai ốc bánh xe 11 đến 13 kgf·m."),
        ManualStore.Chunk("8-5", "Khẩn cấp", "Cầu chì", "Hộp cầu chì nằm dưới bảng táp-lô phía người lái. Thay cầu chì cùng định mức."),
        ManualStore.Chunk("6-30", "Lái xe", "Hộp số ly hợp kép", "Hộp số ly hợp kép có thể quá nhiệt khi bò chậm lên dốc. Đèn cảnh báo nhấp nháy."),
    ))

    @Test fun findsRightPage() {
        assertEquals("2-12", idx.search("áp suất lốp bao nhiêu", 3).first().chunk.page)
        assertEquals("8-5", idx.search("hộp cầu chì ở đâu", 3).first().chunk.page)
        assertEquals("6-30", idx.search("hộp số ly hợp kép bị quá nhiệt", 3).first().chunk.page)
        assertEquals("Catalogue", idx.search("công suất xe bao nhiêu mã lực", 3).first().chunk.page)
        assertTrue(idx.search("hôm nay trời mưa không", 3).isEmpty())
    }

    @Test fun catalogueAlwaysIncludedWhenRelevant() {
        val hits = idx.search("lốp 235/40 áp suất", 1)
        assertEquals(1, hits.size)
        assertTrue(hits.first().chunk.priority)
    }

    @Test fun routesCarQuestions() {
        fun r(s: String) = Assistant.routeName(s, manualOn = true)
        assertEquals("manual", r("áp suất lốp xe mình bao nhiêu"))
        assertEquals("manual", r("đèn báo hình động cơ màu vàng trên xe tôi nghĩa là gì"))
        assertFalse(r("đèn báo hình động cơ màu vàng nghĩa là gì") == "manual")
        assertEquals("manual", r("chiếc Elantra N Line bao lâu thì thay dầu máy"))
        assertEquals("manual", r("sách hướng dẫn nói gì về cầu chì"))
        assertEquals("manual", r("làm sao để bật auto hold trên xe mình"))
        assertEquals("manual", r("xe mình công suất bao nhiêu"))
        assertFalse(r("đọc tin về hộp số ly hợp kép") == "manual")
        assertFalse(r("từ đây tới Hội An bao xa") == "manual")
        assertEquals("llm", Assistant.routeName("áp suất lốp xe mình bao nhiêu", manualOn = false).let { if (it == "manual") "x" else "llm" })
    }

    @Test fun webAskAndGearWords() {
        assertEquals("live", Assistant.routeName("Hãy tìm trên mạng, hộp số S có nghĩa là gì? Nó khác hộp số D điểm nào?", manualOn = true))
        assertEquals("manual", Assistant.routeName("Hãy kiểm tra thông tin trên mạng, hộp số S trên xe tôi là gì", manualOn = true))
        assertTrue(Assistant.WEB_ASK.containsMatchIn(Assistant.fold("hãy kiểm tra thông tin trên mạng")))
        assertEquals("live", Assistant.routeName("hãy kiểm tra thông tin trên mạng giá vé tàu tết", manualOn = true))
        assertEquals("Hyundai Elantra N Line 2024 hộp số S có nghĩa là gì? Nó khác hộp số D điểm nào", ManualStore.webQuery("Hãy tìm trên mạng, hộp số S có nghĩa là gì? Nó khác hộp số D điểm nào?"))
        assertEquals("manual", Assistant.routeName("Hộp số S trên xe tôi có nghĩa là gì?", manualOn = true))
        assertTrue(ManualStore.expand("Hộp số S trên xe tôi có nghĩa là gì?").contains("Drive Sporty"))
        assertEquals("Hộp cầu chì ở đâu", ManualStore.expand("Hộp cầu chì ở đâu"))
    }

    @Test fun pagesSpokenClearly() {
        assertEquals("Dạ, 2,3 bar (trang 2 gạch 12).", ManualStore.speakablePages("Dạ, 2,3 bar (trang 2-12)."))
    }
}
