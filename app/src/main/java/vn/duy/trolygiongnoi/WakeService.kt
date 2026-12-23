package vn.duy.trolygiongnoi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.IBinder
import android.provider.Settings

/** Dịch vụ chạy nền giữ bộ nghe "Elantra ơi" hoạt động cả khi app ở dưới nền / tắt màn hình. */
class WakeService : Service(), WakeEngine.Listener {

    private val app get() = application as App

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startForegroundCompat()
        app.wake.listener = this
        app.wake.start()
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Nghe lệnh khi đọc báo", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, WakeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(AppConfig.fill("{ten} đang nghe lệnh trong lúc đọc báo"))
            .setContentText(AppConfig.fill("Nói “tin số 2”, “tìm tin khác”, “dừng lại”… Đọc xong là tắt micro."))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Tắt nghe", stop).build())
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    override fun onKeyword(kind: WakeEngine.Kind, score: Float?, command: String) {
        if (command.startsWith(WakeEngine.ASK_MARK)) { ArticleAsk.handle(app, app.voice.correct(command.removePrefix(WakeEngine.ASK_MARK))); return }
        val ui = MainActivity.foreground
        if (ui != null) { ui.onWakeKeyword(kind, command); return }
        if (AutoMediaService.wakeHandler?.invoke(kind, command) == true) return // đang nghe Elantra trên Android Auto: làm ngay trên xe
        app.speaker.cancel() // đang đọc dưới nền thì dừng ngay để nghe anh
        if (kind == WakeEngine.Kind.STOP) return
        beep(this)
        val open = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_WAKE, true)
            .putExtra(MainActivity.EXTRA_COMMAND, command)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Settings.canDrawOverlays(this)) runCatching { startActivity(open) }
    }

    override fun onRejected(score: Float?) {
        MainActivity.foreground?.onWakeRejected(score)
    }

    override fun onDestroy() {
        app.wake.stop()
        if (app.wake.listener === this) app.wake.listener = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "wake"
        private const val NOTIF_ID = 11
        const val ACTION_STOP = "stop"

        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, WakeService::class.java)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, WakeService::class.java)) }
        }

        fun beep(ctx: Context) {
            runCatching {
                ToneGenerator(AudioManager.STREAM_MUSIC, 70).startTone(ToneGenerator.TONE_PROP_ACK, 150)
            }
        }
    }
}
