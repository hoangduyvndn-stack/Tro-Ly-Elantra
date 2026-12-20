package vn.duy.trolygiongnoi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class WakeMatcherTest {
    @Test fun wakeVariants() {
        for (t in listOf("ê lan tra ơi", "ĐI LĂNG CHA ÔNG", "LAN CHA Ở", "LÀNG TRÀ ƠI", "này elantra", "hey e lan tra",
            "en lan trà ơi", "elantra", "e lăn tra ơi", "ê lam tra ơi")) {
            assertNotNull(t, WakeMatcher.find(t))
        }
    }

    @Test fun normalSpeechIsNotWake() {
        for (t in listOf("hôm nay trời đẹp quá anh ơi", "đọc tin tức về xe hơi", "em đang lái xe trên đường",
            "lan ơi ra đây", "trà đá ở đâu", "lan đi chợ", "cho anh ly trà", "thị trường xe hơi tháng này")) {
            assertNull(t, WakeMatcher.find(t))
        }
    }

    @Test fun commandAfterName() {
        val h = WakeMatcher.find("ê lan tra ơi đọc tin tức đi")!!
        assertEquals("đọc tin tức đi", h.command)
        assertFalse(h.stop)
        assertEquals("", WakeMatcher.find("này ê lan tra")!!.command)
    }

    @Test fun stopPhrases() {
        assertTrue(WakeMatcher.find("ê lan tra tắt")!!.stop)
        assertTrue(WakeMatcher.find("stop e lan tra")!!.stop)
    }

    @Test fun learnedAlias() {
        val a = WakeMatcher.learnAlias("THÌ LÀ ƠI")!!
        assertNull(WakeMatcher.find("thì là ơi"))
        assertNotNull(WakeMatcher.find("thì là ơi", setOf(a)))
    }
}

class TopicTest {
    private fun a(t: String, l: String) = Article(t, l, "", 0, "", "")
    @Test fun carTopic() {
        val pool = listOf(
            a("Nvidia ra mắt RTX 6090", "https://genk.vn/x-1234567.chn"),
            a("Hyundai Elantra 2027 lộ diện tại Việt Nam", "https://autopro.com.vn/y-1234567.chn"),
            a("Giá xe VinFast VF 3 giảm mạnh", "https://autopro.com.vn/z-1234567.chn"),
            a("GTA 6 có mod mua nhà", "https://vietgame.asia/gta-6-co-mod-mua-nha-tin-game/"),
        )
        val r = Assistant.topicMatchesStatic("đọc các tin tức mới nhất về chủ đề xe hơi", pool)
        assertEquals(2, r.size)
        assertTrue(r.all { it.link.contains("autopro") })
        val g = Assistant.topicMatchesStatic("tin về GTA", pool)
        assertEquals("GTA 6 có mod mua nhà", g.first().title)
    }
}

class CommandTest {
    @Test fun stops() {
        for (t in listOf("hãy dừng lại", "dừng lại", "thôi", "Elantra tắt", "em dừng đọc đi", "ngừng lại", "thôi đủ rồi", "im đi", "stop"))
            assertTrue(t, Assistant.isStop(t))
        for (t in listOf("đọc tin tức", "dừng xe ở đâu", "hôm nay trời đẹp"))
            assertFalse(t, Assistant.isStop(t))
    }
    @Test fun instructions() {
        val f = { t: String -> Assistant.isInstruction(Assistant.fold(t.lowercase())) }
        assertTrue(f("khi đọc báo đừng đọc tên người viết và thời gian của bài viết đó"))
        assertTrue(f("từ nay em đọc ít tin thôi"))
        assertTrue(f("anh không thích nghe tin bóng đá"))
        assertFalse(f("đọc tin tức về xe hơi"))
        assertFalse(f("hôm nay trời thế nào"))
    }
}

class NewsIntentTest {
    private fun newsish(t: String) = Regex("\\b(tin|bai|bao|chu de|tieu de)\\b").containsMatchIn(Assistant.newsNeutral(Assistant.fold(t.lowercase())))
    @Test fun notNews() {
        for (t in listOf("áp suất lốp của xe tôi thì đạt bao nhiêu là đủ", "bao giờ thì nên thay dầu xe", "cho anh thông tin về xe Elantra", "mở bài hát vui"))
            assertFalse(t, newsish(t))
        for (t in listOf("đọc tin tức", "đọc báo xe hơi", "tin về GTA", "chủ đề xe hơi"))
            assertTrue(t, newsish(t))
    }
}
