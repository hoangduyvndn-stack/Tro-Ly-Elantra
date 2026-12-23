package vn.duy.trolygiongnoi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceFixTest {
    @Test fun centralDialectBecomesStandard() {
        assertEquals("Đường đâu đang kẹt vậy em", VoiceProfile.dialect("Đường mô đang kẹt rứa em"))
        assertEquals("Sao giờ chưa có tin mới", VoiceProfile.dialect("Răng chừ chưa có tin mới"))
        assertEquals("hôm nay có tin gì hay không", VoiceProfile.dialect("bựa ni có tin chi hay không"))
        assertEquals("đọc tin thứ nhất", VoiceProfile.dialect("đọc tin thứ nhứt"))
        // chữ phổ thông trùng âm giữ nguyên
        assertEquals("tin xe mô tô mới", VoiceProfile.dialect("tin xe mô tô mới"))
        assertEquals("chi phí đổ xăng", VoiceProfile.dialect("chi phí đổ xăng"))
        assertEquals("tin tức", VoiceProfile.dialect("tin tức"))
    }

    @Test fun learnsRepeatedWordMistakes() {
        val pairs = listOf(
            "đọc tin số ba" to "đọc tinh số ba",
            "tin tiếp theo" to "tinh tiếp theo",
            "tìm tin khác" to "tìm tin khác",
            "tóm tắt tin số hai" to "tóm tắt tin số hai",
            "dừng lại" to "giừng lại", // sai một lần: chưa đủ để sửa
        )
        val fix = VoiceProfile.learnWordFixes(pairs)
        assertEquals("tin", fix["tinh"])
        assertFalse(fix.containsKey("giừng"))
        assertEquals("Đọc tin số hai", VoiceProfile.fixWords("Đọc tinh số hai", fix))
        assertEquals("tin, mới", VoiceProfile.fixWords("tinh, mới", fix))
    }

    @Test fun alignmentHandlesDroppedWords() {
        // nói nhanh nuốt chữ "số": vẫn ghép đúng chữ "tinh" với "tin"
        val subs = VoiceProfile.substitutions("đọc tin số ba", "đọc tinh ba")
        assertTrue(subs.contains("tinh" to "tin"))
        assertEquals(1, subs.size)
    }
}

class ReadingFixTest {
    @Test fun thousandsSeparatorsReadAsOneNumber() {
        assertEquals("giá 740000000 đồng", Speaker.speakableNumbers("giá 740.000.000 đồng"))
        assertEquals("có 1200 người", Speaker.speakableNumbers("có 1,200 người"))
        assertEquals("tăng 2500,5 tỷ", Speaker.speakableNumbers("tăng 2.500,5 tỷ"))
        assertEquals("lãi suất 1,5%", Speaker.speakableNumbers("lãi suất 1,5%"))
        assertEquals("năm 2026", Speaker.speakableNumbers("năm 2026"))
        val s = Speaker.splitSentences("Mẫu xe mới có giá bán 1.000.000.000 đồng tại đại lý. Bản cao cấp 3.5 tỷ.")
        assertEquals(2, s.size)
        assertTrue(s[0].contains("1000000000"))
    }

    @Test fun midArticleQuestionsAndReplay() {
        assertTrue(ArticleAsk.isQuestion("giá xe đó có giá bao nhiêu"))
        assertTrue(ArticleAsk.isQuestion("xe đó ra mắt khi nào"))
        assertTrue(ArticleAsk.isQuestion("giá xe đó răng rứa"))
        assertFalse(ArticleAsk.isQuestion("dừng lại"))
        assertTrue(ArticleAsk.isReplay("đọc lại đoạn vừa rồi"))
        assertTrue(ArticleAsk.isReplay("anh chưa nghe rõ"))
        assertFalse(ArticleAsk.isReplay("đọc lại từ đầu"))
        // câu điều khiển tin vẫn là lệnh tin, không bị coi là câu hỏi về bài
        assertEquals("Tin tiếp theo", WakeEngine.newsCommand("tin tiếp theo", ""))
        assertTrue(WakeEngine.newsCommand("giá xe đó bao nhiêu vậy", "")!!.startsWith(WakeEngine.ASK_MARK))
    }
}

class SpeakableTest {
    private fun s(x: String) = Speaker.speakable(x)
    @Test fun datesAndTimes() {
        assertEquals("ngày 12 tháng 12 năm 2026", s("12/12/2026"))
        assertEquals("Sáng ngày 5 tháng 1 năm 2027, xe ra mắt", s("Sáng ngày 05/01/2027, xe ra mắt"))
        assertEquals("ngày 23 tháng 12 năm 2026", s("23-12-2026"))
        assertEquals("hôm ngày 12 tháng 12", s("hôm 12/12"))
        assertEquals("ra mắt (ngày 24 tháng 12)", s("ra mắt (24/12)"))
        assertEquals("tháng 3 năm 2027", s("3/2027"))
        assertEquals("lúc 12 giờ 30 phút", s("lúc 12:30"))
        assertEquals("lúc 12 giờ 30 phút", s("lúc 12h30"))
        assertEquals("lúc 8 giờ", s("lúc 8h"))
        assertEquals("từ 8 giờ đến 10 giờ", s("từ 8h-10h"))
        assertEquals("tỷ lệ 1/3 dân số", s("tỷ lệ 1/3 dân số")) // phân số giữ nguyên
    }
    @Test fun numbersAndUnits() {
        assertEquals("tăng 5 đến 7%", s("tăng 5-7%"))
        assertEquals("tỷ số 2-1", s("tỷ số 2-1"))
        assertEquals("200 km một giờ", s("200 km/h"))
        assertEquals("giá 740000000 đồng", s("giá 740.000.000đ"))
        assertEquals("999 đô la", s("$999"))
        assertEquals("động cơ 150 phân khối", s("động cơ 150cc"))
        assertEquals("pin 64 ki lô oát giờ", s("pin 64 kWh"))
    }
}

class ConfirmAndWrongTest {
    @Test fun yesNoReplies() {
        assertEquals(true, Assistant.yesNo("phải"))
        assertEquals(true, Assistant.yesNo("đúng rồi em"))
        assertEquals(true, Assistant.yesNo("ừ chỗ đó"))
        assertEquals(true, Assistant.yesNo("dạ đúng"))
        assertEquals(false, Assistant.yesNo("không phải"))
        assertEquals(false, Assistant.yesNo("sai rồi"))
        assertEquals(null, Assistant.yesNo("đọc tin tức"))
        assertEquals(null, Assistant.yesNo("đường Nguyễn Tất Thành có kẹt không em ơi nói nhanh"))
    }
    @Test fun wrongRoute() {
        assertEquals("wrong", Assistant.routeName("sai rồi"))
        assertEquals("wrong", Assistant.routeName("em hiểu sai rồi"))
        assertEquals("wrong", Assistant.routeName("không phải ý anh"))
        assertEquals("misread", Assistant.routeName("đọc nhầm rồi"))
        assertTrue(Assistant.routeName("giá xe sai rồi hả") != "wrong")
    }
}

class AddressFixTest {
    @Test fun destStopsAtComma() {
        assertEquals("350 ông ích khiêm", Assistant.destOf("Tôi đang đi đến 350 ông ích khiêm,tình trạng đường đi như thế nào"))
        assertEquals("350 điệp biên phủ", Assistant.destOf("Kiểm tra tình trạng đường đi đến 350 điệp biên phủ"))
    }
    @Test fun nearlyMatchesMisheardWord() {
        assertTrue(Traffic.nameNearlyMatches("350 điệp biên phủ", "350 Điện Biên Phủ, Phường Thanh Khê, Thành phố Đà Nẵng"))
        assertFalse(Traffic.nameNearlyMatches("350 điệp biên phủ", "64 Điện Biên Phủ, Phường Thanh Khê")) // sai số nhà
        assertFalse(Traffic.nameNearlyMatches("ori garden", "English Garden"))
        assertTrue(Traffic.nameMatches("350 ông ích khiêm", "350 Ông Ích Khiêm, Phường Thanh Khê"))
    }
    @Test fun shortAddressNoRepeat() {
        assertEquals("350 Ông Ích Khiêm, Thanh Khê", Traffic.shortAddr("350, 350 Ông Ích Khiêm, Thanh Khê, Đà Nẵng 550000, Việt Nam"))
    }
    @Test fun retryRoute() {
        assertEquals("retry", Assistant.routeName("Kiểm tra lại thông tin"))
        assertEquals("retry", Assistant.routeName("thử lại đi em"))
    }
}

class Fix0303Test {
    @Test fun misheardNewsCommands() {
        assertEquals("đọc tin số 1", VoiceProfile.commonMisheard("bật tivi số 1"))
        assertEquals("đọc trọn bài", VoiceProfile.commonMisheard("đọc trọng bài"))
        assertEquals("full", Assistant.routeName(VoiceProfile.commonMisheard("đọc trọng bài")))
    }
    @Test fun heavyJamWarningPerSegment() {
        // Đoạn kẹt cứng 600 m phía trước: báo "kẹt nặng" để né, dù cả tuyến chỉ hơi đông
        val sev = TrafficRules.judge(8_000.0, 1000.0, 900.0,
            listOf(TrafficRules.Interval(1000.0, 1600.0, TrafficRules.Speed.JAM, severe = true)), speedKmh = 30.0)
        assertTrue(sev.attentionHeavy)
        // Đoạn "heavy" 1,9 km trên tuyến ngắn, chỉ chậm ~2 phút: không gọi là kẹt nặng
        val mild = TrafficRules.judge(2_500.0, 420.0, 360.0, listOf(TrafficRules.Interval(300.0, 2192.0, TrafficRules.Speed.JAM)))
        assertFalse(mild.attentionHeavy)
        // Đoạn heavy dài 3 km trong phố (chậm thêm >3 phút riêng đoạn đó): báo kẹt nặng
        val long = TrafficRules.judge(10_000.0, 1300.0, 1200.0, listOf(TrafficRules.Interval(1000.0, 4000.0, TrafficRules.Speed.JAM)), speedKmh = 30.0)
        assertTrue(long.attentionHeavy)
    }
}
