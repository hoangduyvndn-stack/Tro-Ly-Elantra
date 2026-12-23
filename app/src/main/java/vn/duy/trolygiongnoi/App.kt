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

    /** Không còn mục chọn mô hình: luôn nạp cả hai (E2B gắn chủ đề tin, E4B hiểu ngữ cảnh khi không có Gemini). */
    val modelMode: String get() = "hybrid"

    fun isEnabled(l: LlmManager) = true

    /** E2B chỉ lo việc nền khi mở app: gắn chủ đề tin mới. */
    val fast: LlmManager get() = llmFast

    /** Hiểu ngữ cảnh, trò chuyện khi không có Gemini: E4B. E4B chưa nạp xong (mới mở app) thì tạm dùng E2B. */
    val butler: LlmManager
        get() = if (llmSmart.state.value is LlmManager.State.Ready || llmFast.state.value !is LlmManager.State.Ready) llmSmart else llmFast

    /** Nạp mô hình được chọn, giải phóng mô hình bị tắt. Nạp lần lượt để máy không nóng. */
    suspend fun applyModelMode() {
        // E4B nạp sẵn và giữ suốt (trò chuyện không bị ngắt quãng khi Gemini lỗi).
        // E2B (~2,6 GB RAM) chỉ nạp khi có tin cần gắn chủ đề, xong là gỡ ra (NewsTagger).
        llmFast.markIdle()
        if (llmSmart.state.value is LlmManager.State.Off) llmSmart.refreshState()
        if (llmSmart.state.value !is LlmManager.State.Downloading) llmSmart.initialize()
        scope.launch { runCatching { tagger.tagPending() } }
    }
    lateinit var thermal: ThermalGuard; private set
    lateinit var voice: VoiceProfile; private set
    lateinit var wake: WakeEngine; private set
    lateinit var asr: VietAsr; private set
    lateinit var memory: MemoryStore; private set
    val traffic by lazy { Traffic(this) }
    val manual by lazy { ManualStore(this) }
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
        ReadTracker.init(this, speaker) { prefs.speechRate }
        // Bài đã đọc (xong, hoặc quá nửa thời gian rồi bị ngắt): gắn thẻ "đã đọc" vào bài trong kho
        ReadTracker.readListeners += { link ->
            scope.launch { runCatching { news.patch(mapOf(link to { a: Article -> if (ReadTracker.READ_TAG in a.tags) a else a.copy(tags = a.tags + ReadTracker.READ_TAG) })) } }
        }
        // Kho tin vừa đổi: E2B gắn chủ đề cho tin mới (chạy nền, nhường khi anh đang ra lệnh)
        news.onUpdated = {
            scope.launch { runCatching { tagger.tagPending() } }
            AutoMediaService.onNewsUpdated?.invoke()
        }
        llmFast = LlmManager(this, LlmManager.E2B)
        llmSmart = LlmManager(this, LlmManager.E4B)
        memory = MemoryStore(this)
        scope.launch(Dispatchers.IO) { runCatching { manual.preload() } }
        thermal = ThermalGuard(this).also { it.start() }
        voice = VoiceProfile(this)
        asr = VietAsr(this)
        wake = WakeEngine(this, voice, asr)
        // câu trợ lý đang/vừa đọc (gồm cả câu trước đó, vì nhận dạng chạy trễ vài giây)
        wake.speechProbe = { speaker.recentSpeech(12_000).ifBlank { null } }
        wake.speakingProbe = { speaker.state == Speaker.State.PLAYING }
        wake.newsProbe = { speaker.readingNews }
        NavAudio.init(this, speaker)
        // Micro nền chỉ mở khi đang đọc báo (nghe lệnh đúng giọng anh, "dừng lại"); đọc xong thì tắt
        speaker.observers += object : Speaker.Listener {
            private val main = android.os.Handler(android.os.Looper.getMainLooper())
            private val stop = Runnable { if (!speaker.readingNews) WakeService.stop(this@App) }
            override fun onStateChanged(state: Speaker.State) {
                if (speaker.readingNews && AppConfig.bool("nghe_khi_doc_bao") &&
                    checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    main.removeCallbacks(stop)
                    if (!wake.isRunning) WakeService.start(this@App)
                } else if (wake.isRunning) { main.removeCallbacks(stop); main.postDelayed(stop, 4000) }
            }
        }
        runCatching { NetworkWatcher(this).start() }
    }

    companion object {
        lateinit var instance: App; private set
    }
}
