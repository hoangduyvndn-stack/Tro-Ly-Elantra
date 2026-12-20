package vn.duy.trolygiongnoi

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Nhận tín hiệu điện thoại kết nối / ngắt Bluetooth (kể cả khi app đang tắt). */
class CarReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        val saved = Car.savedAddress(context) ?: return
        if (device?.address != saved) return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> Car.onConnected(context)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> Car.onDisconnected(context)
        }
    }
}

object Car {
    const val EXTRA_FROM_CAR = "from_car"
    private const val CHANNEL = "car"

    @Volatile var connected = false; private set

    fun savedAddress(ctx: Context): String? =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("car_address", null)

    fun savedName(ctx: Context): String? =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("car_name", null)

    fun save(ctx: Context, name: String?, address: String?) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putString("car_name", name).putString("car_address", address).apply()
    }

    fun hasBtPermission(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Danh sách thiết bị Bluetooth đã ghép đôi (tên, địa chỉ). */
    @SuppressLint("MissingPermission")
    fun bondedDevices(ctx: Context): List<Pair<String, String>> {
        if (!hasBtPermission(ctx)) return emptyList()
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return runCatching { adapter.bondedDevices.map { (it.name ?: it.address) to it.address } }.getOrDefault(emptyList())
            .sortedBy { it.first.lowercase() }
    }

    fun onConnected(ctx: Context) {
        connected = true
        val app = ctx.applicationContext as App
        Log.i("Car", "connected to car")
        // Tải sẵn tin ngay khi lên xe
        app.scope.launch { app.news.refreshIfStale(maxAgeMinutes = 10) }
        if (!AppConfig.bool("tu_mo_khi_len_xe")) return
        val open = Intent(ctx, MainActivity::class.java)
            .putExtra(EXTRA_FROM_CAR, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        // Android chỉ cho app tự mở từ nền khi được quyền "Hiển thị trên ứng dụng khác"
        if (Settings.canDrawOverlays(ctx)) {
            runCatching { ctx.startActivity(open) }.onFailure { notify(ctx, open) }
        } else notify(ctx, open)
    }

    fun onDisconnected(ctx: Context) {
        connected = false
        (ctx.applicationContext as App).speaker.cancel()
    }

    private fun notify(ctx: Context, open: Intent) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Lên xe", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = android.app.Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(AppConfig.text("ui_tieu_de"))
            .setContentText(AppConfig.fill("Đã kết nối xe. Chạm để {ten} sẵn sàng."))
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(7, n) }
    }
}

/** Theo dõi nhiệt độ máy để chuyển sang E2B khi nóng. */
class ThermalGuard(private val app: App) {
    private val _hot = MutableStateFlow(false)
    val hot: StateFlow<Boolean> = _hot
    @Volatile var batteryTemp = 0f; private set
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    var onChange: ((Boolean) -> Unit)? = null

    fun start() {
        val pm = app.getSystemService(PowerManager::class.java)
        runCatching {
            thermalStatus = pm.currentThermalStatus
            pm.addThermalStatusListener(app.mainExecutor) { s -> thermalStatus = s; evaluate() }
        }
        runCatching { app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                batteryTemp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
                evaluate()
            }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
    }

    private fun evaluate() {
        if (!AppConfig.bool("giu_may_mat")) { set(false); return }
        val limit = AppConfig.int("nguong_nhiet", 42).toFloat()
        val now = _hot.value
        val isHot = if (now) {
            // nguội hẳn (thấp hơn ngưỡng 3 độ) mới quay lại E4B, tránh đổi qua đổi lại
            batteryTemp >= limit - 3 || thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        } else {
            batteryTemp >= limit || thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        }
        set(isHot)
    }

    private fun set(v: Boolean) {
        if (_hot.value == v) return
        _hot.value = v
        onChange?.invoke(v)
    }
}

/** Có mạng trở lại thì tải sẵn tin. */
class NetworkWatcher(private val app: App) {
    fun start() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                app.scope.launch { app.news.refreshIfStale(maxAgeMinutes = 20) }
                app.scope.launch { RemoteConfig.fetch(app, app.prefs.configUrl) }
            }
        })
    }
}
