package vn.duy.trolygiongnoi

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** Tự cập nhật: tải APK mới về rồi mở màn hình Cài đặt của Android. */
class Updater(private val activity: Activity) {

    private val apkFile get() = File(activity.getExternalFilesDir("updates"), "update.apk")
    private var receiver: BroadcastReceiver? = null

    fun currentVersionCode(): Int =
        activity.packageManager.getPackageInfo(activity.packageName, 0).longVersionCode.toInt()

    /** Gọi sau khi đã nạp RemoteConfig. */
    fun checkAndPrompt(manual: Boolean = false) {
        val u = RemoteConfig.update
        if (u == null || u.versionCode <= currentVersionCode()) {
            if (manual) Toast.makeText(activity, "Đang dùng bản mới nhất", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!manual && prefs.getInt("skip_version", 0) == u.versionCode) return
        AlertDialog.Builder(activity)
            .setTitle("Có bản mới ${u.versionName}")
            .setMessage(u.notes.ifBlank { "Bản cập nhật mới của Trợ lý Elantra." } + "\n\nCập nhật ngay? Dữ liệu và mô hình AI được giữ nguyên.")
            .setPositiveButton("Cập nhật") { _, _ -> download(u) }
            .setNegativeButton("Để sau", null)
            .setNeutralButton("Bỏ qua bản này") { _, _ -> prefs.edit().putInt("skip_version", u.versionCode).apply() }
            .show()
    }

    private fun download(u: RemoteConfig.Update) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "Hãy bật “Cho phép từ nguồn này” cho Trợ lý Elantra, rồi bấm Cập nhật lại", Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
            return
        }
        apkFile.delete()
        val dm = activity.getSystemService(DownloadManager::class.java)
        val id = dm.enqueue(
            DownloadManager.Request(Uri.parse(u.apkUrl))
                .setTitle("Trợ lý Elantra ${u.versionName}")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(activity, "updates", "update.apk")
        )
        Toast.makeText(activity, "Đang tải bản cập nhật…", Toast.LENGTH_SHORT).show()
        receiver?.let { runCatching { activity.unregisterReceiver(it) } }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                runCatching { activity.unregisterReceiver(this) }
                receiver = null
                val ok = dm.query(DownloadManager.Query().setFilterById(id)).use { cur ->
                    cur.moveToFirst() && cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL
                }
                if (ok) install() else Toast.makeText(activity, "Tải bản cập nhật thất bại", Toast.LENGTH_LONG).show()
            }
        }
        activity.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED)
    }

    private fun install() {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", apkFile)
        activity.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun release() {
        receiver?.let { runCatching { activity.unregisterReceiver(it) } }
        receiver = null
    }
}
