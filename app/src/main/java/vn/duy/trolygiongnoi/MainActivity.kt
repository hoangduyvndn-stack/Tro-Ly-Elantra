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
    private lateinit var txtModel: TextView
    private lateinit var progressModel: ProgressBar
    private lateinit var btnDownload: Button
    private lateinit var btnPickModel: Button

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private lateinit var assistant: Assistant
    private var userLine = ""
    private var pollJob: Job? = null
    private lateinit var updater: Updater
    private var cancelledByUser = false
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

    override fun onResume() {
        super.onResume()
        isResumedNow = true
        applyUiTexts()
    }

    override fun onPause() {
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
        txtModel = findViewById(R.id.txtModel)
        progressModel = findViewById(R.id.progressModel)
        btnDownload = findViewById(R.id.btnDownload)
        btnPickModel = findViewById(R.id.btnPickModel)

        assistant = Assistant(app, scope) { text -> showConversation(text) }
        app.speaker.listener = this

        btnMic.setOnClickListener { if (listening) stopListening() else startListening() }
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
        findViewById<Button>(R.id.btnSources).setOnClickListener {
            startActivity(Intent(this, SourcesActivity::class.java))
        }
        btnDownload.setOnClickListener { startModelDownload() }
        btnPickModel.setOnClickListener {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                REQ_PICK_MODEL
            )
        }

        observeStatus()

        // Mỗi lần mở app: nạp tin đã lưu, rồi tự lấy tin mới từ các trang truy cập.
        updater = Updater(this)
        RemoteConfig.loadCached(this)
        applyUiTexts()
        if (savedInstanceState == null && AppConfig.bool("chao_khi_mo")) {
            userLine = ""
            controls.visibility = View.VISIBLE
            assistant.greet()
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
        app.llm.refreshState()
        if (app.prefs.downloadId >= 0) watchDownload()
        else scope.launch { app.llm.initialize() }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
        }
    }

    private fun observeStatus() {
        scope.launch {
            combine(app.news.status, app.llm.state) { n, l -> n to l }.collect { (n, l) ->
                val news = when (n) {
                    is NewsRepository.Status.Idle -> "Tin: chưa tải"
                    is NewsRepository.Status.Loading -> "Tin: đang tải ${n.done}/${n.total}"
                    is NewsRepository.Status.Ready -> "Tin: ${n.count} bài (cập nhật ${TIME.format(Date(n.at))})"
                    is NewsRepository.Status.Error -> "Tin: ${n.message}"
                }
                val ai = when (l) {
                    is LlmManager.State.NoModel -> "AI: chưa có mô hình"
                    is LlmManager.State.Downloading -> "AI: đang tải ${(l.progress * 100).toInt()}%"
                    is LlmManager.State.Loading -> "AI: đang khởi động Gemma…"
                    is LlmManager.State.Ready -> "AI: Gemma 4 E2B sẵn sàng (${l.backend})"
                    is LlmManager.State.Error -> "AI: ${l.message}"
                }
                txtStatus.text = "$news\n$ai" + (app.speaker.initError?.let { "\n$it" } ?: "")
                modelPanel.visibility = when (l) {
                    is LlmManager.State.NoModel, is LlmManager.State.Error, is LlmManager.State.Downloading -> View.VISIBLE
                    else -> View.GONE
                }
                val downloading = l is LlmManager.State.Downloading
                progressModel.visibility = if (downloading) View.VISIBLE else View.GONE
                if (l is LlmManager.State.Downloading) progressModel.progress = (l.progress * 1000).toInt()
                btnDownload.isEnabled = !downloading
                btnPickModel.isEnabled = !downloading
            }
        }
    }

    // ---------------- Nhận giọng nói ----------------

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
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        recognizer?.startListening(intent)
        setListening(true)
        txtHint.text = AppConfig.text("ui_dang_nghe")
    }

    private fun stopListening() {
        recognizer?.stopListening()
        setListening(false)
    }

    private fun setListening(on: Boolean) {
        listening = on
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
            setListening(false)
            btnMic.scaleX = 1f; btnMic.scaleY = 1f
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            txtHint.text = AppConfig.text("ui_goi_y")
            if (text.isBlank()) return
            userLine = text
            controls.visibility = View.VISIBLE
            assistant.handle(text)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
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
                controls.visibility = View.VISIBLE
                btnPause.text = AppConfig.text("ui_tam_dung")
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            Speaker.State.PAUSED -> btnPause.text = AppConfig.text("ui_tiep_tuc")
            Speaker.State.IDLE -> {
                btnPause.text = AppConfig.text("ui_tam_dung")
                // Chế độ rảnh tay: đọc xong thì tự nghe tiếp (không áp dụng khi bấm Huỷ)
                if (AppConfig.bool("ranh_tay") && !cancelledByUser && !listening && isResumedNow) {
                    btnMic.postDelayed({ if (app.speaker.state == Speaker.State.IDLE && !listening) startListening() }, 600)
                }
                cancelledByUser = false
                // vẫn giữ 3 nút để có thể "Lặp lại từ đầu"
                if (!app.speaker.hasContent) controls.visibility = View.INVISIBLE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ---------------- Mô hình ----------------

    private fun startModelDownload() {
        app.llm.startDownload(app.prefs)
        toast("Đang tải mô hình (~2,6 GB). Nên dùng Wi-Fi.")
        watchDownload()
    }

    private fun watchDownload() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                if (app.llm.pollDownload(app.prefs)) break
                delay(1000)
            }
            app.llm.initialize()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_MODEL && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            progressModel.visibility = View.VISIBLE
            txtModel.text = "Đang chép mô hình vào app…"
            scope.launch {
                runCatching {
                    app.llm.importModel(uri) { p -> runOnUiThread { progressModel.progress = (p * 1000).toInt() } }
                }.onFailure { toast("Không chép được file: ${it.message}") }
                app.llm.initialize()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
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
        private const val REQ_AUDIO = 1
        private const val REQ_PICK_MODEL = 2
        private val TIME = SimpleDateFormat("HH:mm", Locale.getDefault())
    }
}
