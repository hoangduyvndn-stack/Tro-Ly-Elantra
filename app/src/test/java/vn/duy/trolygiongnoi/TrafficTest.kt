package vn.duy.trolygiongnoi

import android.location.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import vn.duy.trolygiongnoi.TrafficRules.Interval
import vn.duy.trolygiongnoi.TrafficRules.Level
import vn.duy.trolygiongnoi.TrafficRules.Speed

class TrafficRulesTest {
    @Test fun shortTripSmallDelayIsNotJam() {
        // 0,3 km, thường 0,6 phút, nay 1,6 phút: chậm 67% nhưng chỉ 1 phút, không đoạn kẹt → không phải kẹt
        val v = TrafficRules.judge(300.0, 96.0, 36.0, emptyList())
        assertEquals(Level.CLEAR, v.level)
        assertTrue(!v.suggestDetour)
    }

    @Test fun placeNameMustMatch() {
        assertTrue(Traffic.nameMatches("chung cư ori garden", "Ori Garden Đà Nẵng"))
        assertTrue(!Traffic.nameMatches("chung cư ori garden", "Công Ty Quản Lý Nhà Chung Cư"))
        assertTrue(!Traffic.nameMatches("ori garden", "English Garden"))
        assertTrue(Traffic.nameMatches("thành cổ Huế", "Thành Cổ Huế, Phú Hậu"))
    }

    private fun iv(a: Double, b: Double, s: Speed) = Interval(a, b, s)

    @Test fun cleanMergesAndDropsShort() {
        val j = TrafficRules.cleanJams(listOf(
            iv(1000.0, 1200.0, Speed.JAM), iv(1350.0, 1500.0, Speed.JAM), // cách 150 m → gộp, dài 500 m
            iv(5000.0, 5200.0, Speed.JAM), // 200 m → bỏ
        ), 200.0, 300.0)
        assertEquals(1, j.size); assertEquals(500.0, j[0].len, 0.1)
    }

    @Test fun cityLevels() {
        // Từ 3 km: 10 km, bình thường 20 phút — đủ cả % và phút
        assertEquals(Level.CLEAR, TrafficRules.judge(10_000.0, 1380.0, 1200.0, emptyList()).level) // chậm 15%
        assertEquals(Level.BUSY, TrafficRules.judge(10_000.0, 1500.0, 1200.0, emptyList()).level) // 25%, 5 phút
        assertEquals(Level.LIGHT, TrafficRules.judge(10_000.0, 1680.0, 1200.0, emptyList()).level) // 40%
        assertEquals(Level.HEAVY, TrafficRules.judge(10_000.0, 1920.0, 1200.0, emptyList()).level) // 60%
        // Đoạn kẹt/chậm dài mà chậm ít: chỉ "hơi đông"
        assertEquals(Level.BUSY, TrafficRules.judge(10_000.0, 1200.0, 1200.0, listOf(iv(0.0, 5500.0, Speed.SLOW))).level)
        assertEquals(Level.BUSY, TrafficRules.judge(10_000.0, 1200.0, 1200.0, listOf(iv(2000.0, 5000.0, Speed.JAM))).level)
        assertTrue(!TrafficRules.judge(10_000.0, 1740.0, 1200.0, emptyList()).suggestDetour) // 45%
        assertTrue(TrafficRules.judge(10_000.0, 1900.0, 1200.0, emptyList()).suggestDetour) // 58%
    }

    @Test fun duyExampleRoutes() {
        // 89 Nguyễn Chí Thanh: 2,5 km, chậm 1 phút, kẹt 1892 m → hơi đông, không nói "kẹt nặng"
        val a = TrafficRules.judge(2_500.0, 420.0, 360.0, listOf(iv(300.0, 2192.0, Speed.JAM)))
        assertEquals(Level.BUSY, a.level); assertTrue(!a.attentionHeavy)
        // Crowne Plaza: 7,9 km, chậm 3 phút (19%), kẹt 1089 m → hơi đông
        val b = TrafficRules.judge(7_900.0, 1128.0, 948.0, listOf(iv(3000.0, 4089.0, Speed.JAM)))
        assertEquals(Level.BUSY, b.level); assertTrue(!b.attentionHeavy)
        // Dưới 3 km chỉ tính phút: chậm 5 phút là kẹt, 10 phút là kẹt nặng
        assertEquals(Level.LIGHT, TrafficRules.judge(2_000.0, 600.0, 300.0, emptyList()).level)
        assertEquals(Level.HEAVY, TrafficRules.judge(2_000.0, 900.0, 300.0, emptyList()).level)
    }

    @Test fun oldSavedThresholdsAreIgnored() {
        val old = TrafficRules.spec("dong_xe_cham = 10\nket_phut_min = 3\nket_nang_cham = 25")
        assertEquals(20.0, old["dong_xe_cham"], 0.0)  // mức cũ còn lưu → dùng mức mới
        assertEquals(25.0, old["ket_nang_cham"], 0.0) // anh tự chỉnh → giữ
    }

    @Test fun longTripUsesMinutesAndWindow() {
        // 150 km, bình thường 2 tiếng; chậm 12 phút (10%) → chưa kẹt; chậm 18 phút → kẹt nhẹ nhờ ngưỡng phút
        assertEquals(Level.CLEAR, TrafficRules.judge(150_000.0, 7920.0, 7200.0, emptyList()).level)
        assertEquals(Level.LIGHT, TrafficRules.judge(150_000.0, 8280.0, 7200.0, emptyList()).level)
        assertEquals(Level.HEAVY, TrafficRules.judge(150_000.0, 9100.0, 7200.0, emptyList()).level)
        // Kẹt 7 km ở km 100: ngoài tầm 30 km phía trước nên không tính
        val far = TrafficRules.judge(150_000.0, 7200.0, 7200.0, listOf(iv(100_000.0, 107_000.0, Speed.JAM)))
        assertEquals(Level.CLEAR, far.level)
        // Đi tới km 80 thì đoạn đó nằm trong tầm, nhưng không chậm thêm phút nào → chỉ hơi đông
        val near = TrafficRules.judge(150_000.0, 7200.0, 7200.0, listOf(iv(100_000.0, 107_000.0, Speed.JAM)), posM = 80_000.0)
        assertEquals(Level.BUSY, near.level)
    }

    @Test fun attentionRadiusBySpeed() {
        val jam = listOf(Interval(5_000.0, 6_200.0, Speed.JAM))
        assertNull(TrafficRules.judge(12_000.0, 1500.0, 1400.0, jam, speedKmh = 30.0).attention) // phố: 3 km
        val hw = TrafficRules.judge(120_000.0, 6800.0, 4900.0, jam, speedKmh = 90.0) // cao tốc: 8 km, cả tuyến kẹt nặng (chậm 31 phút)
        assertTrue(!TrafficRules.judge(120_000.0, 5000.0, 4900.0, jam, speedKmh = 90.0).attentionHeavy) // chậm ít: không nói kẹt nặng
        assertNotNull(hw.attention); assertTrue(hw.attentionHeavy); assertEquals(5000.0, hw.attentionDistM, 1.0)
    }

    @Test fun texts() {
        assertEquals("800 mét", TrafficRules.distText(790.0))
        assertEquals("2,5 ki lô mét", TrafficRules.distText(2_480.0))
        assertEquals("1 tiếng 5 phút", TrafficRules.minText(65))
    }

    @Test fun specOverride() {
        val s = TrafficRules.spec("ket_nang_cham = 40")
        assertEquals(Level.LIGHT, TrafficRules.judge(10_000.0, 1620.0, 1200.0, emptyList(), s = s).level)
    }
}

class TrafficRouteTest {
    @Test fun routes() {
        assertEquals("traffic_route", Assistant.routeName("kiểm tra tình trạng giao thông đoạn đi đến thành cổ huế"))
        assertEquals("thành cổ huế", Assistant.destOf("kiểm tra tình trạng giao thông đoạn đi đến thành cổ huế"))
        assertEquals("traffic_route", Assistant.routeName("đường đến sân bay Đà Nẵng có kẹt không"))
        assertEquals("sân bay Đà Nẵng", Assistant.destOf("đường đến sân bay Đà Nẵng có kẹt không"))
        assertEquals("traffic_when", Assistant.routeName("khi nào sẽ gặp kẹt xe"))
        assertEquals("traffic_when", Assistant.routeName("còn bao xa nữa thì gặp kẹt xe"))
        assertEquals("traffic_where", Assistant.routeName("đoạn đường nào đang kẹt xe"))
        assertEquals("traffic_where", Assistant.routeName("kẹt xe ở đâu vậy em"))
        assertEquals("traffic_when", Assistant.routeName("đoạn nào là kẹt gần nhất"))
        assertEquals("traffic_when", Assistant.routeName("chỗ kẹt gần nhất ở đâu"))
        assertEquals("traffic_where", Assistant.routeName("khúc nào đang kẹt"))
        assertEquals("traffic_route", Assistant.routeName("kiểm tra đoạn đường đi đến cầu Rồng có kẹt không"))
        assertEquals("traffic", Assistant.routeName("giao thông hôm nay thế nào"))
        assertEquals("route_info", Assistant.routeName("đi từ đà nẵng đến huế mất bao nhiêu km"))
    }

    @Test fun distanceAndOrigin() {
        assertEquals("route_info", Assistant.routeName("đoạn đường đi đến chung cư ori garden cách bao xa"))
        assertEquals("chung cư ori garden", Assistant.destOf("đoạn đường đi đến chung cư ori garden cách bao xa"))
        assertNull(Assistant.originOf("đoạn đường đi đến chung cư ori garden cách bao xa"))
        assertEquals("route_info", Assistant.routeName("tới sân bay mất bao lâu"))
        assertEquals("đà nẵng", Assistant.originOf("đi từ đà nẵng đến huế mất bao nhiêu km"))
        assertEquals("huế", Assistant.destOf("đi từ đà nẵng đến huế mất bao nhiêu km"))
        assertNull(Assistant.originOf("từ đây đến cầu Rồng bao xa"))
        assertEquals("traffic_route", Assistant.routeName("đường từ Hội An đến Đà Nẵng có kẹt không"))
        assertEquals("Hội An", Assistant.originOf("đường từ Hội An đến Đà Nẵng có kẹt không"))
        assertNull(Assistant.destOf("đoạn đường đó có kẹt xe không"))
    }

    @Test fun roadNames() {
        assertEquals("Hùng Vương", Traffic.roadFromInstruction("Rẽ phải vào Hùng Vương"))
        assertEquals("QL1A", Traffic.roadFromInstruction("Tiếp tục đi theo QL1A"))
        assertNull(Traffic.roadFromInstruction("Rẽ trái"))
        assertEquals("đường Hùng Vương", Traffic.roadLabel("Hùng Vương"))
        assertEquals("Quốc lộ 1A", Traffic.roadLabel("Quốc lộ 1A"))
    }
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
class TrafficParseTest {
    @Test fun parseVietmapResponse() {
        // Tuyến thẳng 4 điểm (~3,3 km), đoạn giữa kẹt nặng, đoạn cuối hơi chậm
        val poly = encode(listOf(16.3196 to 107.7747, 16.3296 to 107.7747, 16.3396 to 107.7747, 16.3496 to 107.7747))
        val json = """{"code":"OK","paths":[{"distance":3340,"time":360000,"points":"${poly.replace("\\", "\\\\")}",
            "instructions":[{"distance":1100,"interval":[0,1],"text":"Đi về hướng Bắc trên QL1A","street_name":"QL1A","time":120000},
              {"distance":2240,"interval":[1,3],"text":"Rẽ phải vào Hùng Vương","street_name":"Hùng Vương","time":240000},
              {"distance":0,"interval":[3,3],"text":"Đến nơi","street_name":""}],
            "annotations":{"congestion":["low","severe","moderate"],"congestion_distance":[1110]}}]}"""
        val loc = Location("t").apply { latitude = 16.3196; longitude = 107.7747 }
        val t = Traffic.parse(json, "Huế", loc)!!
        assertEquals(3340.0, t.totalM, 1.0)
        assertEquals(360.0, t.staticS, 0.1)
        assertTrue(t.hasTraffic)
        assertTrue(t.durationS > t.staticS + 300) // 1,1 km ở 7 km/h chậm thêm nhiều phút
        assertEquals(1, t.intervals.count { it.speed == Speed.JAM })
        assertEquals(1, t.intervals.count { it.speed == Speed.SLOW })
        val v = TrafficRules.judge(t.totalM, t.durationS, t.staticS, t.intervals)
        assertEquals(Level.HEAVY, v.level)
        assertEquals("đường Hùng Vương", Traffic.roadAt(t, v.jamsAhead[0]))
        val mid = Location("t").apply { latitude = 16.3396; longitude = 107.7747 }
        assertTrue(Traffic.posOn(t, mid) > 2000)
        // không có mức kẹt: nói thật là không có dữ liệu
        val none = Traffic.parse(json.replace(Regex("\"annotations\":\\{[^}]*\\}"), "\"annotations\":{}"), "Huế", loc)!!
        assertFalse(none.hasTraffic)
    }

    @Test fun congestionShapes() {
        val tri = org.json.JSONArray("[[0,2,\"heavy\"],[2,3,\"low\"]]")
        assertEquals(listOf(Triple(0, 2, "heavy"), Triple(2, 3, "low")), Traffic.congestionSegments(tri, 4))
        val obj = org.json.JSONArray("[{\"from\":1,\"to\":3,\"value\":\"moderate\"}]")
        assertEquals(listOf(Triple(1, 3, "moderate")), Traffic.congestionSegments(obj, 4))
        // dạng Vietmap thật (Lịch sử của anh): {"value":..., "first":..., "last":...}
        val vm = org.json.JSONArray("[{\"value\":\"heavy\",\"first\":0,\"last\":2}]")
        assertEquals(listOf(Triple(0, 2, "heavy")), Traffic.congestionSegments(vm, 4))
    }

    @Test fun parseVietmapSearch() {
        val body = """[{"ref_id":"vm:1","distance":11.8,"address":"Nguyễn Tất Thành, Hải Vân, Đà Nẵng","name":"Chung cư Ori Garden","display":"Chung cư Ori Garden, Nguyễn Tất Thành"},
            {"ref_id":"vm:2","distance":0.5,"address":"Hàm Nghi, Đà Nẵng","name":"English Garden"}]"""
        val r = Traffic.parseSearch(body)
        assertEquals(2, r.size)
        assertTrue(Traffic.nameMatches("ori garden", "${r[0].name} ${r[0].address}"))
        assertFalse(Traffic.nameMatches("ori garden", "${r[1].name} ${r[1].address}"))
        val place = Traffic.parsePlace("""{"display":"x","lat":16.12,"lng":108.13}""")!!
        assertEquals(16.12, place[0], 1e-6)
        assertEquals("đường Hùng Vương, Hải Châu", Traffic.parseReverse("""[{"name":"12 Hùng Vương","address":"12 Hùng Vương, Hải Châu, Đà Nẵng","lat":16.0,"lng":108.0}]"""))
    }

    private fun encode(pts: List<Pair<Double, Double>>): String {
        val sb = StringBuilder(); var pl = 0L; var pg = 0L
        fun enc(v: Long) { var x = if (v < 0) (v shl 1).inv() else v shl 1; while (x >= 0x20) { sb.append(((0x20 or (x and 0x1f).toInt()) + 63).toChar()); x = x shr 5 }; sb.append((x + 63).toInt().toChar()) }
        for ((a, b) in pts) { val la = Math.round(a * 1e5); val lo = Math.round(b * 1e5); enc(la - pl); enc(lo - pg); pl = la; pg = lo }
        return sb.toString()
    }
}
