package vn.duy.trolygiongnoi

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cấu hình nạp từ mạng mỗi lần mở app (không cần cài lại APK):
 *  - danh sách báo mặc định
 *  - luật lọc quảng cáo bổ sung
 *  - thông tin bản APK mới nhất để tự cập nhật
 *
 * Định dạng config.json:
 * {
 *   "versionCode": 2, "versionName": "0.2.0", "apkUrl": "https://.../app.apk", "notes": "…",
 *   "sources": ["https://…rss"],
 *   "rules": { "adTitles": [], "adLinks": [], "adParagraphs": [], "junkSelectors": [], "articleSelectors": [] }
 * }
 */
object RemoteConfig {

    data class Rules(
        val adTitles: List<String> = emptyList(),
        val adLinks: List<String> = emptyList(),
        val adParagraphs: List<String> = emptyList(),
        val junkSelectors: List<String> = emptyList(),
        val articleSelectors: List<String> = emptyList(),
    )

    data class Update(val versionCode: Int, val versionName: String, val apkUrl: String, val notes: String)

    @Volatile var rules = Rules(); private set
    @Volatile var sources: List<String>? = null; private set
    @Volatile var update: Update? = null; private set

    private fun cache(ctx: Context) = File(ctx.filesDir, "remote_config.json")

    fun loadCached(ctx: Context) {
        runCatching { cache(ctx).takeIf { it.exists() }?.readText()?.let { apply(JSONObject(it)) } }
    }

    /** Tải config mới. Trả về true nếu thành công. */
    suspend fun fetch(ctx: Context, url: String): Boolean = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext false
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("Cache-Control", "no-cache")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(text)
            apply(json)
            cache(ctx).writeText(text)
            true
        }.onFailure { Log.w("RemoteConfig", "fetch failed", it) }.getOrDefault(false)
    }

    private fun apply(o: JSONObject) {
        fun JSONObject?.list(key: String): List<String> {
            val a: JSONArray = this?.optJSONArray(key) ?: return emptyList()
            return List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
        }
        val r = o.optJSONObject("rules")
        rules = Rules(
            r.list("adTitles").map { it.lowercase() }, r.list("adLinks").map { it.lowercase() },
            r.list("adParagraphs").map { it.lowercase() }, r.list("junkSelectors"), r.list("articleSelectors"),
        )
        sources = o.list("sources").ifEmpty { null }
        AppConfig.setRemote(o.optJSONObject("settings"))
        val apk = o.optString("apkUrl")
        update = if (apk.isNotBlank()) Update(o.optInt("versionCode"), o.optString("versionName"), apk, o.optString("notes")) else null
    }
}
