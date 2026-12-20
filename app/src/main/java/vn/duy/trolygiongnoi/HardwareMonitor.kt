package vn.duy.trolygiongnoi

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File
import kotlin.math.abs

/** Đo mức tiêu hao để hiện dòng theo dõi nhỏ trên màn hình chính. */
class HardwareMonitor(private val context: Context) {

    private val uid = Process.myUid()
    private val startRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0)
    private val startTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0)
    private var lastCpuTicks = -1L
    private var lastWall = 0L
    private val cores = Runtime.getRuntime().availableProcessors()
    private val am = context.getSystemService(ActivityManager::class.java)
    private val bm = context.getSystemService(BatteryManager::class.java)
    private var memSampleAt = 0L
    private var lastPssMb = 0

    /** Một dòng ngắn, ví dụ: CPU 12% · GPU 30% · RAM 2,1G (máy còn 7,9G) · 3,2W · 38°C · Mạng 4,5MB */
    fun sample(): String {
        val parts = mutableListOf<String>()
        parts += "CPU ${cpuPercent()?.let { "$it%" } ?: "?"}"
        parts += "GPU ${gpuPercent()?.let { "$it%" } ?: "–"}"
        parts += ram()
        watts()?.let { parts += it }
        batteryTemp()?.let { parts += "${it}°C" }
        parts += "Mạng ${dataUsed()}"
        return parts.joinToString(" · ")
    }

    /** CPU của app (% của toàn bộ các nhân). */
    private fun cpuPercent(): Int? = runCatching {
        val f = File("/proc/self/stat").readText().substringAfterLast(')').trim().split(' ')
        val ticks = f[11].toLong() + f[12].toLong() // utime + stime
        val now = SystemClock.elapsedRealtime()
        val pct = if (lastCpuTicks >= 0 && now > lastWall) {
            val cpuMs = (ticks - lastCpuTicks) * 10.0 // 100 tick/giây
            (cpuMs / ((now - lastWall) * cores) * 100).toInt().coerceIn(0, 100)
        } else null
        lastCpuTicks = ticks; lastWall = now
        pct
    }.getOrNull()

    /** GPU Adreno (Snapdragon). Một số máy chặn đọc file này. */
    private fun gpuPercent(): Int? {
        for (p in listOf("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage", "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load")) {
            runCatching { File(p).readText().trim().removeSuffix("%").trim().toInt() }.getOrNull()?.let { return it }
        }
        return runCatching {
            val (busy, total) = File("/sys/class/kgsl/kgsl-3d0/gpubusy").readText().trim().split(Regex("\\s+")).map { it.toLong() }
            if (total > 0) (busy * 100 / total).toInt() else 0
        }.getOrNull()
    }

    private fun ram(): String {
        val now = SystemClock.elapsedRealtime()
        if (now - memSampleAt > 3000) { // đo bộ nhớ tốn chút thời gian, 3 giây một lần
            val mi = Debug.MemoryInfo(); Debug.getMemoryInfo(mi)
            lastPssMb = mi.totalPss / 1024
            memSampleAt = now
        }
        val sys = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return "RAM ${gb(lastPssMb * 1024L * 1024)} (máy còn ${gb(sys.availMem)})"
    }

    private fun watts(): String? {
        val ua = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (ua == Long.MIN_VALUE || ua == 0L) return null
        val mv = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        if (mv <= 0) return null
        // Có máy báo µA, có máy báo mA
        val amps = if (abs(ua) > 20_000) abs(ua) / 1_000_000.0 else abs(ua) / 1000.0
        val w = amps * mv / 1000.0
        val charging = bm.isCharging
        return (if (charging) "sạc " else "") + "%.1fW".format(w)
    }

    private fun batteryTemp(): Int? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it > 0 }?.div(10)

    private fun dataUsed(): String {
        val rx = TrafficStats.getUidRxBytes(uid); val tx = TrafficStats.getUidTxBytes(uid)
        if (rx < 0 || tx < 0) return "?"
        return mb(rx - startRx + tx - startTx)
    }

    private fun gb(b: Long) = "%.1fG".format(b / 1_073_741_824.0)
    private fun mb(b: Long) = if (b < 1_048_576) "${b / 1024}KB" else "%.1fMB".format(b / 1_048_576.0)
}
