package vn.duy.trolygiongnoi

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper

/**
 * Nhận ra tiếng cảnh báo / dẫn đường của app bản đồ (VietMap Live…) đang phát trên xe.
 * Android cho biết các âm thanh đang phát và loại của chúng (không cho biết của app nào):
 * app dẫn đường phát với loại "dẫn đường" (USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).
 * Khi tiếng đó vang lên: Elantra dừng đọc, bộ nghe bỏ qua những gì nghe được (không coi là anh ra lệnh);
 * tiếng đó tắt thì 2 giây sau đọc tiếp.
 * Ngoài ra app bản đồ thường xin quyền phát tạm thời: Speaker cũng dừng rồi đọc tiếp theo cách đó.
 */
object NavAudio {
    @Volatile var active = false; private set
    @Volatile private var lastEnd = 0L
    @Volatile private var lastStart = 0L

    /** Đang có tiếng dẫn đường, hoặc vừa tắt trong [windowMs] mili giây. */
    fun quiet(windowMs: Long = 1500): Boolean = active || System.currentTimeMillis() - lastEnd < windowMs

    /** Có tiếng dẫn đường phát lúc nào đó kể từ [since] không. */
    fun heardSince(since: Long): Boolean = active || lastStart >= since || lastEnd >= since

    fun init(ctx: Context, speaker: Speaker) {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            am.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                    val nav = configs.any { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE }
                    if (nav && !active) {
                        active = true; lastStart = System.currentTimeMillis()
                        AiLog.add("Âm thanh dẫn đường", "nghe tiếng app bản đồ (VietMap): dừng đọc, không coi là lệnh", "")
                        speaker.pauseForOther("tiếng dẫn đường")
                    } else if (!nav && active) {
                        active = false; lastEnd = System.currentTimeMillis()
                        speaker.resumeAfterOther()
                    }
                }
            }, Handler(Looper.getMainLooper()))
        }
    }
}
