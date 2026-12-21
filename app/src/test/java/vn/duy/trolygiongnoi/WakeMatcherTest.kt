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
            "en lan trà ơi", "elantra", "e lăn tra ơi", "ê lam tra ơi", "anh lên cha đã có thông tin chưa", "anh lên tra ơi", "en lên cha", "landra")) {
            assertNotNull(t, WakeMatcher.find(t))
        }
    }

    @Test fun normalSpeechIsNotWake() {
        for (t in listOf("hôm nay trời đẹp quá anh ơi", "đọc tin tức về xe hơi", "em đang lái xe trên đường",
            "lan ơi ra đây", "trà đá ở đâu", "lan đi chợ", "cho anh ly trà", "thị trường xe hơi tháng này", "anh lên chưa", "anh lên chùa", "anh lên xe rồi", "lên cao", "em lên chơi")) {
            assertNull(t, WakeMatcher.find(t))
        }
    }

    @Test fun commandAfterName() {
        val h = WakeMatcher.find("ê lan tra ơi đọc tin tức đi")!!
        assertEquals("đọc tin tức đi", h.command)
        assertFalse(h.stop)
        assertEquals("", WakeMatcher.find("này ê lan tra")!!.command)
        assertEquals("đã có thông tin chưa", WakeMatcher.find("anh lên cha đã có thông tin chưa")!!.command)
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
        val tagged = pool.map { NewsTags.withKeywords(it) }
        val r = NewsTags.match(NewsTags.parseQuery("đọc các tin tức mới nhất về chủ đề xe hơi"), tagged).list
        assertEquals(2, r.size)
        assertTrue(r.all { it.link.contains("autopro") })
        val g = NewsTags.match(NewsTags.parseQuery("tin về GTA"), tagged).list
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

class RoutingTest {
    @Test fun routes() {
        val a = Assistant.routeName("ý của tôi hỏi là đi từ đà nẵng đến huế thì mất tầm bao nhiêu km")
        assertEquals("route_info", a) // từ A đến B: tính tuyến giữa A và B (TomTom)
        assertEquals("huế", Assistant.destOf("ý của tôi hỏi là đi từ đà nẵng đến huế thì mất tầm bao nhiêu km"))
        assertEquals("speed", Assistant.routeName("xe đang chạy bao nhiêu km một giờ"))
        assertEquals("where", Assistant.routeName("anh đang ở đâu"))
        assertEquals("llm", Assistant.routeName("áp suất lốp của xe tôi thì đạt bao nhiêu là đủ"))
        assertEquals("llm", Assistant.routeName("nhiệt độ động cơ bao nhiêu là bình thường"))
        assertEquals("weather", Assistant.routeName("hôm nay trời có mưa không"))
        assertEquals("traffic", Assistant.routeName("hãy xem tình trạng giao thông tại trung tâm thành phố đà nẵng"))
        assertEquals("llm", Assistant.routeName("khi nào thì nên thay dầu xe"))
        assertEquals("instruction", Assistant.routeName("khi đọc báo đừng đọc tên người viết"))
        assertEquals("llm", Assistant.routeName("cho anh hỏi nhạc sĩ trịnh công sơn là ai"))
        assertEquals("music", Assistant.routeName("mở nhạc cho anh nghe"))
        assertEquals("open_app", Assistant.routeName("mở youtube"))
        assertEquals("headlines", Assistant.routeName("đọc tin tức"))
        assertEquals("topic", Assistant.routeName("đọc tin về xe hơi"))
        assertEquals("stop", Assistant.routeName("hãy dừng lại"))
        assertEquals("navigate", Assistant.routeName("chỉ đường tới sân bay"))
        assertEquals("llm", Assistant.routeName("đường từ đà nẵng đi huế bao xa"))
    }
}

class NewsRouteTest {
    @Test fun routes() {
        assertEquals("refresh", Assistant.routeName("cập nhật lại tin tức"))
        assertEquals("refresh", Assistant.routeName("làm mới tin đi em"))
        assertEquals("more", Assistant.routeName("hãy tìm tin tức khác", newsMode = true))
        assertEquals("more", Assistant.routeName("đọc 5 tin khác"))
        assertEquals("more", Assistant.routeName("còn tin nào nữa không"))
        assertEquals("topic", Assistant.routeName("đọc tin tức về công nghệ"))
        assertEquals("topic", Assistant.routeName("tìm tin khác về xe hơi"))
        assertEquals("number", Assistant.routeName("đọc tin số 2", newsMode = true))
        assertEquals("next", Assistant.routeName("tin tiếp theo", newsMode = true))
    }
}

class MisheardTest {
    @org.junit.Test fun parsesFix() {
        org.junit.Assert.assertEquals("đọc tin về xe hơi", Assistant.cleanFix("SUA: đọc tin về xe hơi", "đọc tin dề xe hơi"))
        org.junit.Assert.assertNull(Assistant.cleanFix("GIU", "thời tiết hôm nay"))
        org.junit.Assert.assertNull(Assistant.cleanFix("SUA: Thời tiết hôm nay.", "thời tiết hôm nay"))
        org.junit.Assert.assertEquals("topic", Assistant.routeName("đọc tin về xe hơi"))
    }
}
