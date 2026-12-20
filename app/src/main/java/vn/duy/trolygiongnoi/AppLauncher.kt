package vn.duy.trolygiongnoi

import android.content.Context
import android.content.Intent

/** Xem danh sách ứng dụng đã cài và mở ứng dụng theo tên. */
class AppLauncher(private val context: Context) {

    data class AppItem(val label: String, val pkg: String)

    fun installed(): List<AppItem> {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(main, 0)
            .map { AppItem(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != context.packageName }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }

    /** Tìm app khớp tên nhất (không dấu, không phân biệt hoa thường). */
    fun find(name: String): AppItem? {
        val q = norm(name)
        if (q.isBlank()) return null
        val apps = installed()
        return apps.firstOrNull { norm(it.label) == q }
            ?: apps.firstOrNull { norm(it.label).startsWith(q) }
            ?: apps.firstOrNull { norm(it.label).contains(q) }
            ?: apps.firstOrNull { q.contains(norm(it.label)) && norm(it.label).length >= 3 }
            ?: apps.firstOrNull { a -> q.split(' ').filter { it.length >= 3 }.let { ws -> ws.isNotEmpty() && ws.all { norm(a.label).contains(it) } } }
    }

    fun launch(app: AppItem): Boolean {
        val i = context.packageManager.getLaunchIntentForPackage(app.pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(i) }.isSuccess
    }

    private fun norm(s: String) = Assistant.fold(s.lowercase()).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
}
