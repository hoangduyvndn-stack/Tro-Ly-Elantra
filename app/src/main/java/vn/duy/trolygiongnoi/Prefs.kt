package vn.duy.trolygiongnoi

import android.content.Context
import org.json.JSONArray

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    init {
        // Bản 0.10: anh Duy thay toàn bộ danh sách báo, xoá danh sách cũ đã lưu trong máy
        val ver = sp.getInt(KEY_SOURCES_VER, 0)
        if (ver < 2) sp.edit().remove(KEY_SOURCES).apply()
        // Bản 0.29: anh thêm 2 mục của VnExpress (xe, phim) vào danh sách đang có
        if (ver < 3) {
            sp.getString(KEY_SOURCES, null)?.let { raw ->
                val list = runCatching { JSONArray(raw).let { a -> List(a.length()) { a.getString(it) } } }.getOrDefault(emptyList())
                val add = ADDED_V3.filter { n -> list.none { it.trimEnd('/') == n.trimEnd('/') } }
                if (add.isNotEmpty()) sp.edit().putString(KEY_SOURCES, JSONArray(list + add).toString()).apply()
            }
        }
        if (ver < SOURCES_VER) sp.edit().putInt(KEY_SOURCES_VER, SOURCES_VER).apply()
    }

    var sources: List<String>
        get() {
            val raw = sp.getString(KEY_SOURCES, null) ?: return RemoteConfig.sources ?: DEFAULT_SOURCES
            val arr = JSONArray(raw)
            // index.rss của Autopro chỉ là trang giới thiệu, nguồn tin thật là home.rss
            return List(arr.length()) { arr.getString(it).replace("autopro.com.vn/index.rss", "autopro.com.vn/home.rss") }
        }
        set(value) = sp.edit().putString(KEY_SOURCES, JSONArray(value).toString()).apply()

    var configUrl: String
        get() = sp.getString("config_url", null) ?: BuildConfig.CONFIG_URL
        set(value) = sp.edit().putString("config_url", value.trim()).apply()

    fun resetSources() = sp.edit().remove(KEY_SOURCES).apply()

    var voiceName: String?
        get() = sp.getString("voice", null)
        set(value) = sp.edit().putString("voice", value).apply()

    /** Tốc độ đọc: 0..15 tương ứng 0.5x .. 2.0x, mặc định 5 = 1.0x */
    var rateStep: Int
        get() = sp.getInt("rate", 5)
        set(value) = sp.edit().putInt("rate", value).apply()

    val speechRate: Float get() = 0.5f + rateStep * 0.1f

    fun downloadId(model: String): Long = sp.getLong("dl_id_$model", if (model == "e2b") sp.getLong("dl_id", -1L) else -1L)
    fun setDownloadId(model: String, id: Long) = sp.edit().putLong("dl_id_$model", id).remove("dl_id").apply()

    companion object {
        private const val KEY_SOURCES = "sources"
        private const val KEY_SOURCES_VER = "sources_ver"
        private const val SOURCES_VER = 3
        private val ADDED_V3 = listOf("https://vnexpress.net/oto-xe-may", "https://vnexpress.net/giai-tri/phim")
        val DEFAULT_SOURCES = listOf(
            "https://vietgame.asia/tin-game/",
            "https://genk.vn/",
            "https://autopro.com.vn/home.rss",
            "https://moveek.com/tin-tuc/",
        ) + ADDED_V3
    }
}
