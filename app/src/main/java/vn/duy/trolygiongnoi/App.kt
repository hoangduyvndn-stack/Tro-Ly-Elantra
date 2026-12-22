package vn.duy.trolygiongnoi

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var prefs: Prefs; private set
    lateinit var news: NewsRepository; private set
    lateinit var speaker: Speaker; private set
    /** E2B: đọc báo, chọn tin, việc nhanh (tiết kiệm pin) */
    lateinit var llmFast: LlmManager; private set
    /** E4B: quản gia, trò chuyện, suy luận */
    lateinit var llmSmart: LlmManager; private set

    /** Chế độ mô hình anh chọn trong Cấu hình: "hybrid" (cả hai), "e2b" hoặc "e4b". */
    val modelMode: String get() = AppConfig.raw("mo_hinh").trim().lowercase().ifBlank { "hybrid" }

    /** E2B luôn bật (chỉ lo tin tức: lọc, gắn chủ đề, tóm tắt). Cấu hình "mo_hinh" chỉ chọn có nạp E4B dự phòng cho trò chuyện hay không. */
    fun isEnabled(l: LlmManager) = when (modelMode) {
        "e2b" -> l === llmFast
        else -> true
    }

    /** Mô hình cho việc tin tức: luôn là E2B (anh chốt E2B chỉ lo lọc tin và gắn chủ đề). */
    val fast: LlmManager get() = llmFast

    /** Mô hình cho vai quản gia: E4B nếu sẵn sàng, không thì tạm dùng E2B. */
    val butler: LlmManager
        get() {
            when (modelMode) {
                "e2b" -> return llmFast
                "e4b" -> if (llmSmart.state.value is LlmManager.State.Ready || llmFast.state.value !is LlmManager.State.Ready) return llmSmart
            }
            val fastOk = llmFast.state.value is LlmManager.State.Ready
            if (fastOk && thermal.hot.value) return llmFast // máy nóng: dùng E2B nhẹ hơn
            return if (llmSmart.state.value is LlmManager.State.Ready || !fastOk) llmSmart else llmFast
        }

    /** Nạp mô hình được chọn, giải phóng mô hình bị tắt. Nạp lần lượt để máy không nóng. */
    suspend fun applyModelMode() {
        for (l in listOf(llmFast, llmSmart)) {
            if (isEnabled(l)) {
                if (l.state.value is LlmManager.State.Off) l.refreshState()
                if (l.state.value !is LlmManager.State.Downloading) l.initialize()
            } else if (l.state.value !is LlmManager.State.Off && l.state.value !is LlmManager.State.Downloading) l.release()
        }
    }
    lateinit var thermal: ThermalGuard; private set
    lateinit var voice: VoiceProfile; private set
    lateinit var wake: WakeEngine; private set
    lateinit var asr: VietAsr; private set
    lateinit var memory: MemoryStore; private set
    val traffic by lazy { Traffic(this) }
    val gemini = GeminiClient()
    val tagger by lazy { NewsTagger(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppConfig.init(this)
        AiLog.init(this)
        prefs = Prefs(this)
        news = NewsRepository(this, prefs)
        speaker = Speaker(this, prefs)
        ReadTracker.init(this, speaker)
        // Kho tin vừa đổi: E2B gắn chủ đề cho tin mới (chạy nền, nhường khi anh đang ra lệnh)
        news.onUpdated = {
            scope.launch { runCatching { tagger.tagPending() } }
            AutoMediaService.onNewsUpdated?.invoke()
        }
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
        wake.newsProbe = { speaker.readingNews }
        runCatching { NetworkWatcher(this).start() }
    }

    companion object {
        lateinit var instance: App; private set
    }
}
