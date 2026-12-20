package vn.duy.trolygiongnoi

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var prefs: Prefs; private set
    lateinit var news: NewsRepository; private set
    lateinit var speaker: Speaker; private set
    /** E2B: đọc báo, chọn tin, việc nhanh (tiết kiệm pin) */
    lateinit var llmFast: LlmManager; private set
    /** E4B: quản gia, trò chuyện, suy luận */
    lateinit var llmSmart: LlmManager; private set

    /** Mô hình cho vai quản gia: E4B nếu sẵn sàng, không thì tạm dùng E2B. */
    val butler: LlmManager
        get() {
            val fastOk = llmFast.state.value is LlmManager.State.Ready
            if (fastOk && thermal.hot.value) return llmFast // máy nóng: dùng E2B nhẹ hơn
            return if (llmSmart.state.value is LlmManager.State.Ready || !fastOk) llmSmart else llmFast
        }
    lateinit var thermal: ThermalGuard; private set
    lateinit var voice: VoiceProfile; private set
    lateinit var wake: WakeEngine; private set
    lateinit var asr: VietAsr; private set
    lateinit var memory: MemoryStore; private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppConfig.init(this)
        prefs = Prefs(this)
        news = NewsRepository(this, prefs)
        speaker = Speaker(this, prefs)
        llmFast = LlmManager(this, LlmManager.E2B)
        llmSmart = LlmManager(this, LlmManager.E4B)
        memory = MemoryStore(this)
        thermal = ThermalGuard(this).also { it.start() }
        voice = VoiceProfile(this)
        asr = VietAsr(this)
        wake = WakeEngine(this, voice, asr)
        // câu trợ lý đang/vừa đọc (gồm cả câu trước đó, vì nhận dạng chạy trễ vài giây)
        wake.speechProbe = { speaker.recentSpeech(12_000).ifBlank { null } }
        wake.speakingProbe = { speaker.state == Speaker.State.PLAYING }
        NetworkWatcher(this).start()
    }

    companion object {
        lateinit var instance: App; private set
    }
}
