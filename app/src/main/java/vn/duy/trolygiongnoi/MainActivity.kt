package vn.duy.trolygiongnoi

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), Speaker.Listener {

    private val app get() = application as App
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var btnMic: ImageButton
    private lateinit var txtStatus: TextView
    private lateinit var txtHint: TextView
    private lateinit var txtConversation: TextView
    private lateinit var scroll: ScrollView
    private lateinit var controls: LinearLayout
    private lateinit var btnPause: Button
    private lateinit var modelPanel: LinearLayout
    private lateinit var modelRows: List<ModelRow>

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private lateinit var assistant: Assistant
    private var userLine = ""
    private lateinit var updater: Updater
    private var cancelledByUser = false
    /** Lượt báo "anh trả lời giúp em" (1..3), 0 = không chờ. */
    private var replyRound = 0
    private var isResumedNow = false
    private var uiVersion = -1

    private fun applyUiTexts() {
        if (uiVersion == AppConfig.version) return
        uiVersion = AppConfig.version
        findViewById<TextView>(R.id.txtTitle).text = AppConfig.text("ui_tieu_de")
        txtHint.text = AppConfig.text("ui_goi_y")
        findViewById<Button>(R.id.btnConfig).text = AppConfig.text("ui_cau_hinh")
        findViewById<Button>(R.id.btnSources).text = AppConfig.text("ui_trang_truy_cap")
        findViewById<Button>(R.id.btnCancel).text = AppConfig.text("ui_huy")
        findViewById<Button>(R.id.btnRepeat).text = AppConfig.text("ui_lap_lai")
        btnPause.text = AppConfig.text(if (app.speaker.state == Speaker.State.PAUSED) "ui_tiep_tuc" else "ui_tam_dung")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_WAKE, false)) onWakeKeyword(WakeEngine.Kind.WAKE, intent.getStringExtra(EXTRA_COMMAND).orEmpty(), beep = false)
        else if (intent.getBooleanExtra(Car.EXTRA_FROM_CAR, false)) greetCar()
    }

    /** Bộ nghe nền vừa nghe thấy "Elantra ơi" hoặc "Stop Elantra". */
    fun onWakeKeyword(kind: WakeEngine.Kind, command: String = "", beep: Boolean = true) {
        if (kind == WakeEngine.Kind.STOP) { stopSession(); return }
        if (kind == WakeEngine.Kind.HUSH) { hushAndListen(); return }
        if (listening) return
        // Đang đọc (vd. danh sách tin dài) thì dừng ngay để nghe anh nói
        cancelledByUser = true
        assistant.cancel()
        cancelledByUser = false
        // "Elantra ơi, đọc tin tức": đã nghe rõ cả câu lệnh thì làm luôn, không cần hỏi lại
        if (command.split(' ').count { it.isNotBlank() } >= 2 && !Assistant.isStop(command)) {
            userLine = command
            controls.visibility = View.VISIBLE
            assistant.handle(app.voice.correct(command))
            return
        }
        if (beep) WakeService.beep(this)
        btnMic.postDelayed({ startListening() }, 250)
    }

    /** Nghe thấy tên nhưng giọng không khớp chủ nhà. */
    fun onWakeRejected(score: Float?) {
        txtHint.text = AppConfig.fill("Nghe có người gọi {ten} nhưng giọng chưa khớp" + (score?.let { " (%.2f)".format(it) } ?: "") +
            ". Nếu là anh, thử huấn luyện giọng lại hoặc giảm Độ nghiêm.")
    }

    /** "Stop Elantra" / "Elantra tắt": huỷ phiên gọi (kể cả khi gọi nhầm). */
    private fun stopSession() {
        replyRound = 0
        assistant.awaitingReply = false
        cancelledByUser = true
        if (listening) { recognizer?.cancel(); setListening(false) }
        assistant.cancel()
        controls.visibility = View.INVISIBLE
        txtHint.text = AppConfig.text("ui_goi_y")
        cancelledByUser = false
    }

    /** "Stop" / "dừng lại": thôi nói ngay rồi nghe anh nói tiếp (khác "Stop Elantra" là huỷ hẳn). */
    private fun hushAndListen() {
        stopSession()
        WakeService.beep(this)
        btnMic.postDelayed({ if (!listening) startListening() }, 300)
    }

    private fun greetCar() {
        userLine = ""
        controls.visibility = View.VISIBLE
        assistant.greet(car = true)
    }

    private var hudJob: Job? = null
    private val monitor by lazy { HardwareMonitor(applicationContext) }

    /** Dòng theo dõi phần cứng nhỏ phía trên (bật trong Cấu hình). */
    private fun startHud() {
        val hud = findViewById<TextView>(R.id.txtHud)
        hudJob?.cancel()
        if (!AppConfig.bool("hien_tieu_hao")) { hud.visibility = View.GONE; return }
        hud.visibility = View.VISIBLE
        hudJob = scope.launch {
            while (isActive) {
                val line = kotlinx.coroutines.withContext(Dispatchers.IO) { monitor.sample() }
                val ai = if (app.butler === app.llmSmart) "AI E4B" else "AI E2B"
                hud.text = "$line · $ai"
                delay(1000)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startHud()
        foreground = this
        isResumedNow = true
        applyUiTexts()
        // Anh vừa đổi chế độ mô hình trong Cấu hình: nạp / giải phóng cho khớp
        if (lastModelMode != null && lastModelMode != app.modelMode) {
            lastModelMode = app.modelMode
            scope.launch { app.applyModelMode() }
        }
    }

    private var lastModelMode: String? = null

    override fun onPause() {
        hudJob?.cancel()
        if (foreground === this) foreground = null
        isResumedNow = false
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        btnMic = findViewById(R.id.btnMic)
        txtStatus = findViewById(R.id.txtStatus)
        txtHint = findViewById(R.id.txtHint)
        txtConversation = findViewById(R.id.txtConversation)
        scroll = findViewById(R.id.scroll)
        controls = findViewById(R.id.controls)
        btnPause = findViewById(R.id.btnPause)
        modelPanel = findViewById(R.id.modelPanel)
        modelRows = listOf(
            ModelRow(app.llmFast, "đọc báo, nhanh và tiết kiệm pin", REQ_PICK_MODEL),
            ModelRow(app.llmSmart, "quản gia, trò chuyện và suy luận", REQ_PICK_MODEL + 1),
        )

        assistant = Assistant(app, scope) { text -> showConversation(text) }
        assistant.onHeard = { fixed -> runOnUiThread { userLine = "$fixed  (${AppConfig.fill("{xung}")} hiểu lại)"; showConversation("…") } }
        app.speaker.listener = this

        btnMic.setOnClickListener { if (listening) stopListening() else startListening() }
        findViewById<View>(R.id.btnType).setOnClickListener { typeCommand() }
        btnPause.setOnClickListener {
            when (app.speaker.state) {
                Speaker.State.PLAYING -> app.speaker.pause()
                Speaker.State.PAUSED -> app.speaker.resume()
                else -> {}
            }
        }
        findViewById<Button>(R.id.btnCancel).setOnClickListener {
            cancelledByUser = true
            assistant.cancel()
            controls.visibility = View.INVISIBLE
        }
        findViewById<Button>(R.id.btnRepeat).setOnClickListener { app.speaker.restart() }
        findViewById<Button>(R.id.btnConfig).setOnClickListener {
            startActivity(Intent(this, ConfigActivity::class.java))
        }
        findViewById<Button>(R.id.btnHistory).setOnClickListener { showHistory() }
        AiStatus.refresh(app)
        findViewById<Button>(R.id.btnSources).setOnClickListener {
            startActivity(Intent(this, SourcesActivity::class.java))
        }

        observeStatus()

        // Mỗi lần mở app: nạp tin đã lưu, rồi tự lấy tin mới từ các trang truy cập.
        updater = Updater(this)
        RemoteConfig.loadCached(this)
        applyUiTexts()
        // Bỏ gọi "Elantra ơi": micro nền không chạy suốt nữa, chỉ bật khi đang đọc báo (App tự bật/tắt)
        if (!app.speaker.readingNews) WakeService.stop(this)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            app.asr.ensure(app.scope) { app.wake.reload() } // bộ nghe tiếng Việt (~60 MB, một lần) để nghe lệnh khi đọc báo
        if (intent?.getBooleanExtra(EXTRA_WAKE, false) == true) btnMic.post { onWakeKeyword(WakeEngine.Kind.WAKE, intent?.getStringExtra(EXTRA_COMMAND).orEmpty(), beep = false) }
        else if (intent?.getBooleanExtra(Car.EXTRA_FROM_CAR, false) == true) greetCar()
        else if (savedInstanceState == null && AppConfig.bool("chao_khi_mo")) {
            userLine = ""
            controls.visibility = View.VISIBLE
            assistant.greet()
        }
        // Máy nóng thì báo và chuyển sang E2B
        scope.launch {
            var first = true
            app.thermal.hot.collect { hot ->
                if (!first && app.speaker.state == Speaker.State.IDLE && !listening) {
                    app.speaker.say(AppConfig.text(if (hot) "may_nong" else "may_mat"))
                }
                first = false
            }
        }
        scope.launch {
            app.news.loadCache()
            // Nạp cấu hình từ mạng (danh sách báo, luật lọc quảng cáo, bản APK mới)
            RemoteConfig.fetch(this@MainActivity, app.prefs.configUrl)
            applyUiTexts()
            updater.checkAndPrompt()
            if (AppConfig.bool("tu_lay_tin") || app.news.articles.isEmpty()) app.news.refresh()
        }
        // Nạp mô hình Gemma nếu đã có trong máy
        // Nạp lần lượt: E2B trước (đọc báo), rồi E4B (quản gia), tránh nạp cùng lúc gây nóng máy
        scope.launch {
            for (row in modelRows) {
                if (!app.isEnabled(row.llm)) { row.llm.release(); continue } // anh chọn không dùng mô hình này
                row.llm.refreshState()
                if (app.prefs.downloadId(row.llm.spec.id) >= 0) row.watchDownload()
                else row.llm.initialize()
            }
            lastModelMode = app.modelMode
        }

        val missing = listOf(
            Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS,
        )
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_AUDIO)
    }

    private fun observeStatus() {
        scope.launch {
            combine(app.news.status, app.llmFast.state, app.llmSmart.state, app.thermal.hot, AiStatus.state) { n, a, b, _, _ -> Triple(n, a, b) }
                .collect { (n, a, b) ->
                    val news = when (n) {
                        is NewsRepository.Status.Idle -> "Tin: chưa tải"
                        is NewsRepository.Status.Loading -> "Tin: đang tải ${n.done}/${n.total}"
                        is NewsRepository.Status.Ready -> "Tin: ${n.count} bài trong kho" +
                            (if (app.news.freshCount > 0) ", ${app.news.freshCount} bài mới nhất" else "") + " (cập nhật ${TIME.format(Date(n.at))})"
                        is NewsRepository.Status.Error -> "Tin: ${n.message}"
                    }
                    val sb = android.text.SpannableStringBuilder(news).append("\n")
                    sb.append(aiLine(a, b))
                    app.speaker.initError?.let { sb.append("\n").append(it) }
                    if (app.thermal.hot.value) sb.append("\nMáy đang nóng (${app.thermal.batteryTemp.toInt()}°C): tạm dùng E2B cho mát")
                    txtStatus.text = sb
                    modelRows.forEach { it.render() }
                    modelPanel.visibility = if (modelRows.any { it.needsAction() && app.isEnabled(it.llm) }) View.VISIBLE else View.GONE
                }
        }
    }

    /**
     * Một dòng: AI đang dùng. "AI: Gemini"; Gemini lỗi thì gạch ngang "Gemini → Gemma E4B";
     * đọc báo giao cho E2B (đúng thiết kế) thì không gạch: "Gemini → Gemma E2B".
     */
    private fun aiLine(fast: LlmManager.State, smart: LlmManager.State): CharSequence {
        val st = AiStatus.state.value
        val b = android.text.SpannableStringBuilder("AI: ")
        val start = b.length
        b.append(st.main)
        if (st.failed) b.setSpan(android.text.style.StrikethroughSpan(), start, b.length, 0)
        st.via?.let { b.append(" → ").append(it) }
        // Gemma chưa sẵn sàng thì nói ngắn gọn lý do
        val gemma = if (app.butler === app.llmSmart) smart else fast
        if (gemma !is LlmManager.State.Ready && gemma !is LlmManager.State.Off) b.append("  (Gemma: ").append(modelLine("", gemma).removePrefix(": ")).append(")")
        return b
    }

    private fun showHistory() {
        val dp = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = AiLog.text().ifBlank { "Chưa có hoạt động nào." }
            textSize = 13f
            setTextIsSelectable(true)
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
        }
        val sc = android.widget.ScrollView(this).apply { addView(tv) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Lịch sử hoạt động (mới nhất trên cùng)")
            .setView(sc)
            .setPositiveButton("Đóng", null)
            .setNeutralButton("Sao chép") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Lịch sử Elantra", AiLog.text()))
                toast("Đã sao chép, anh dán gửi Claude để kiểm tra")
            }
            .setNegativeButton("Xoá") { _, _ -> AiLog.clear() }
            .show()
    }

    private fun modelLine(name: String, l: LlmManager.State) = "$name: " + when (l) {
        is LlmManager.State.NoModel -> "chưa có mô hình"
        is LlmManager.State.Downloading -> "đang tải ${(l.progress * 100).toInt()}%"
        is LlmManager.State.Loading -> "đang khởi động…"
        is LlmManager.State.Ready -> "sẵn sàng (${l.backend})"
        is LlmManager.State.Error -> l.message
        is LlmManager.State.Off -> "đang tắt (chọn trong Cấu hình)"
    }

    /** Một dòng tải / chọn file cho mỗi mô hình. */
    private inner class ModelRow(val llm: LlmManager, role: String, val requestCode: Int) {
        private val dp = resources.displayMetrics.density
        private val box = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, (10 * dp).toInt())
        }
        private val title = TextView(this@MainActivity).apply {
            text = "${llm.spec.label} (khoảng ${llm.spec.sizeGb} GB): $role. Tải một lần, sau đó chạy offline."
            textSize = 14f
        }
        private val progress = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; visibility = View.GONE
        }
        private val btnDl = smallButton("Tải mô hình") {
            llm.startDownload(app.prefs)
            toast("Đang tải ${llm.spec.label} (~${llm.spec.sizeGb} GB). Nên dùng Wi-Fi.")
            watchDownload()
        }
        private val btnPick = smallButton("Chọn file có sẵn") {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), requestCode
            )
        }
        private var pollJob: Job? = null

        init {
            box.addView(title)
            box.addView(progress)
            val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(btnDl, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() })
            row.addView(btnPick, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f).apply { marginStart = (6 * dp).toInt() })
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
            modelPanel.addView(box)
        }

        fun needsAction() = llm.state.value.let {
            it is LlmManager.State.NoModel || it is LlmManager.State.Error || it is LlmManager.State.Downloading
        }

        fun render() {
            val st = llm.state.value
            box.visibility = if (needsAction() && app.isEnabled(llm)) View.VISIBLE else View.GONE
            val downloading = st is LlmManager.State.Downloading
            progress.visibility = if (downloading) View.VISIBLE else View.GONE
            if (st is LlmManager.State.Downloading) progress.progress = (st.progress * 1000).toInt()
            btnDl.isEnabled = !downloading
            btnPick.isEnabled = !downloading
        }

        fun watchDownload() {
            pollJob?.cancel()
            pollJob = scope.launch {
                while (isActive) {
                    if (llm.pollDownload(app.prefs)) break
                    delay(1000)
                }
                llm.initialize()
            }
        }

        fun import(uri: android.net.Uri) {
            progress.visibility = View.VISIBLE
            title.text = "Đang chép ${llm.spec.label} vào app…"
            scope.launch {
                runCatching {
                    llm.importModel(uri) { p -> runOnUiThread { progress.progress = (p * 1000).toInt() } }
                }.onFailure { toast("Không chép được file: ${it.message}") }
                llm.initialize()
            }
        }
    }

    private fun smallButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(getColor(R.color.text))
        setBackgroundResource(R.drawable.btn_bg)
        setOnClickListener { onClick() }
    }

    // ---------------- Nhận giọng nói ----------------

    private var listenStart = 0L
    private var navRetry = 0

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Máy chưa có dịch vụ nhận giọng nói của Google"); return
        }
        cancelledByUser = true // dừng đọc để nghe, không tự bật micro lần nữa
        assistant.cancel()
        cancelledByUser = false
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply { setRecognitionListener(recListener) }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(VoiceTraining.COMMANDS + listOf(AppConfig.raw("ten"))))
                }
            }
        app.wake.pause() // nhường micro cho bộ nhận giọng
        app.speaker.requestFocus(exclusive = true) // tạm dừng nhạc để nghe rõ
        listenStart = System.currentTimeMillis()
        recognizer?.startListening(intent)
        setListening(true)
        txtHint.text = AppConfig.text("ui_dang_nghe")
    }

    /** Tiếng "bíp bíp" rõ, dễ nghe khi lái xe, rồi mới mở micro (để bộ nghe không nghe nhầm tiếng báo). */
    private fun chimeThenListen() {
        runCatching {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 350)
            btnMic.postDelayed({ runCatching { tg.release() } }, 600)
        }
        txtHint.text = AppConfig.fill("{goi} trả lời giúp {xung} nha…")
        btnMic.postDelayed({ if (!listening && app.speaker.state == Speaker.State.IDLE) startListening() }, 750)
    }

    private fun stopListening() {
        recognizer?.stopListening()
        setListening(false)
    }

    private fun setListening(on: Boolean) {
        listening = on
        if (!on && app.speaker.state == Speaker.State.IDLE) app.speaker.abandonFocus()
        if (!on) app.wake.resume()
        btnMic.isSelected = on
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private val recListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            val s = 1f + (rmsdB.coerceIn(0f, 10f) / 40f)
            btnMic.scaleX = s; btnMic.scaleY = s
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { btnMic.scaleX = 1f; btnMic.scaleY = 1f }
        override fun onError(error: Int) {
            setListening(false)
            btnMic.scaleX = 1f; btnMic.scaleY = 1f
            // Đang chờ anh trả lời mà chưa nghe gì: báo lại, tối đa 3 lần
            if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) && replyRound in 1..2 && isResumedNow) {
                replyRound++; chimeThenListen(); return
            }
            replyRound = 0
            txtHint.text = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> AppConfig.text("khong_nghe_ro")
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "Lỗi mạng khi nhận giọng nói. Hãy tải gói tiếng Việt offline cho Google"
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    "Chưa có gói nhận giọng nói tiếng Việt"
                else -> "Lỗi nhận giọng nói ($error), thử lại nhé"
            }
        }
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let {
                txtHint.text = it
            }
        }
        override fun onResults(results: Bundle?) {
            replyRound = 0
            setListening(false)
            btnMic.scaleX = 1f; btnMic.scaleY = 1f
            val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val raw = all.firstOrNull().orEmpty()
            var text = app.voice.correct(raw)
            txtHint.text = AppConfig.text("ui_goi_y")
            // VietMap nói chen lúc đang nghe: không coi là lệnh của anh, 2 giây sau nghe lại
            if (NavAudio.heardSince(listenStart) && navRetry < 2) {
                navRetry++
                AiLog.add("Âm thanh dẫn đường", "bỏ câu nghe được lúc VietMap đang nói: $raw")
                btnMic.postDelayed({ startListening() }, 2000); return
            }
            navRetry = 0
            // Câu bắt đầu bằng tên (Google hay viết "Elantra" thành "anh lên cha"...): bỏ tên, giữ phần lệnh
            WakeMatcher.find(text, app.voice.wakeAliases)?.takeIf { it.start <= 1 }?.let { h ->
                if (h.stop) { stopSession(); return }
                text = Assistant.capitalizeFirst(h.command)
                if (text.isBlank()) { btnMic.postDelayed({ startListening() }, 200); return }
            }
            if (text.isBlank()) return
            if (Assistant.isStop(text)) { hushAndListen(); return }
            userLine = text
            controls.visibility = View.VISIBLE
            assistant.handle(text, all.map { app.voice.correct(it) })
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    /** Gõ lệnh bằng tay thay cho nói (để thử các tính năng). Lệnh đi đúng đường như khi nói. */
    private fun typeCommand() {
        if (listening) stopListening()
        val input = android.widget.EditText(this).apply {
            hint = "Ví dụ: kiểm tra giao thông đến thành cổ Huế"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            isSingleLine = true
            setPadding(48, 32, 48, 32)
        }
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("Gõ lệnh cho ${AppConfig.raw("ten").ifBlank { "Elantra" }}")
            .setView(input)
            .setPositiveButton("Gửi") { _, _ -> sendTyped(input.text.toString()) }
            .setNegativeButton("Huỷ", null)
            .create()
        input.setOnEditorActionListener { _, _, _ -> sendTyped(input.text.toString()); dlg.dismiss(); true }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    private fun sendTyped(raw: String) {
        val text = raw.trim()
        if (text.isBlank()) return
        if (Assistant.isStop(text)) { stopSession(); return }
        userLine = text
        controls.visibility = View.VISIBLE
        assistant.handle(text)
    }

    private fun showConversation(answer: String) {
        val ai = AppConfig.text("ui_nhan_ai")
        txtConversation.text = if (userLine.isNotBlank()) "${AppConfig.text("ui_nhan_chu")}: $userLine\n\n$ai: $answer" else "$ai: $answer"
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------------- Speaker.Listener ----------------

    override fun onStateChanged(state: Speaker.State) {
        when (state) {
            Speaker.State.PLAYING -> {
                app.wake.speakingGuard = true
                controls.visibility = View.VISIBLE
                btnPause.text = AppConfig.text("ui_tam_dung")
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            Speaker.State.PAUSED -> btnPause.text = AppConfig.text("ui_tiep_tuc")
            Speaker.State.IDLE -> {
                app.wake.speakingGuard = false
                btnPause.text = AppConfig.text("ui_tam_dung")
                // Elantra vừa hỏi lại anh: phát tiếng báo rồi tự nghe câu trả lời
                if (assistant.awaitingReply && AppConfig.bool("bao_can_tra_loi") && !cancelledByUser && !listening && isResumedNow) {
                    assistant.awaitingReply = false
                    replyRound = 1
                    chimeThenListen()
                }
                // Chế độ rảnh tay: đọc xong thì tự nghe tiếp (không áp dụng khi bấm Huỷ)
                else if (AppConfig.bool("ranh_tay") && !cancelledByUser && !listening && isResumedNow) {
                    btnMic.postDelayed({ if (app.speaker.state == Speaker.State.IDLE && !listening) startListening() }, 600)
                }
                cancelledByUser = false
                // vẫn giữ 3 nút để có thể "Lặp lại từ đầu"
                if (!app.speaker.hasContent) controls.visibility = View.INVISIBLE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        modelRows.firstOrNull { it.requestCode == requestCode }?.import(uri)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Lần đầu mới cho quyền micro: bật luôn bộ nghe "Elantra ơi" (trước đây phải mở lại app)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            app.asr.ensure(app.scope) { app.wake.reload() }
        }
        if (requestCode == REQ_AUDIO && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Cần quyền micro để nghe giọng nói")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        updater.release()
        recognizer?.destroy()
        if (app.speaker.listener === this) app.speaker.listener = null
        assistant.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WAKE = "wake"
        const val EXTRA_COMMAND = "command"
        @Volatile var foreground: MainActivity? = null
        private const val REQ_AUDIO = 1
        private const val REQ_PICK_MODEL = 2
        private val TIME = SimpleDateFormat("HH:mm", Locale.getDefault())
    }
}
