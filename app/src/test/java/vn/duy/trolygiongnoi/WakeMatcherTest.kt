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
