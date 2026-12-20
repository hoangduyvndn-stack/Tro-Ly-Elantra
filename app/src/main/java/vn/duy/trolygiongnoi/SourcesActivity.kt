package vn.duy.trolygiongnoi

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SourcesActivity : Activity() {

    private val app get() = application as App
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var list: LinearLayout
    private lateinit var txtVoice: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sources)
        list = findViewById(R.id.listSources)
        txtVoice = findViewById(R.id.txtVoice)
        val edit = findViewById<EditText>(R.id.editUrl)

        findViewById<Button>(R.id.btnAdd).setOnClickListener {
            var url = edit.text.toString().trim()
            if (url.isBlank()) return@setOnClickListener
            if (!url.startsWith("http")) url = "https://$url"
            if (app.prefs.sources.contains(url)) { toast("Trang này đã có"); return@setOnClickListener }
            app.prefs.sources = app.prefs.sources + url
            edit.setText("")
            render()
        }
        findViewById<Button>(R.id.btnDefaults).setOnClickListener {
            app.prefs.resetSources()
            render()
        }
        findViewById<Button>(R.id.btnRefresh).setOnClickListener {
            toast("Đang cập nhật tin…")
            scope.launch {
                app.news.refresh()
                when (val st = app.news.status.value) {
                    is NewsRepository.Status.Ready -> toast("Đã lấy ${st.count} tin")
                    is NewsRepository.Status.Error -> toast(st.message)
                    else -> {}
                }
            }
        }
        findViewById<Button>(R.id.btnVoice).setOnClickListener { chooseVoice() }
        findViewById<Button>(R.id.btnTtsData).setOnClickListener {
            runCatching {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(Speaker.GOOGLE_TTS))
            }.onFailure {
                runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
            }
        }
        findViewById<SeekBar>(R.id.seekRate).apply {
            progress = app.prefs.rateStep
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) { app.prefs.rateStep = p; app.speaker.updateRate() }
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    app.speaker.preview("Tốc độ đọc như thế này được không anh?")
                }
            })
        }
        val editCfg = findViewById<EditText>(R.id.editConfigUrl)
        editCfg.setText(app.prefs.configUrl)
        findViewById<TextView>(R.id.txtVersion).text = "Phiên bản đang dùng: ${BuildConfig.VERSION_NAME}"
        val updater = Updater(this).also { this.updater = it }
        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener {
            app.prefs.configUrl = editCfg.text.toString()
            scope.launch {
                if (RemoteConfig.fetch(this@SourcesActivity, app.prefs.configUrl)) updater.checkAndPrompt(manual = true)
                else toast("Không đọc được nguồn cập nhật")
                render()
            }
        }
        render()
    }

    private var updater: Updater? = null

    override fun onResume() {
        super.onResume()
        app.speaker.applyVoice()
        showVoice()
    }

    private fun render() {
        list.removeAllViews()
        val dp = resources.displayMetrics.density
        app.prefs.sources.forEach { url ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.card_bg)
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() }
            }
            row.addView(TextView(this).apply {
                text = url
                textSize = 14f
                setTextColor(getColor(R.color.text))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            row.addView(Button(this).apply {
                text = "Xoá"
                isAllCaps = false
                setTextColor(getColor(R.color.listening))
                setBackgroundResource(R.drawable.btn_bg)
                setOnClickListener {
                    app.prefs.sources = app.prefs.sources - url
                    render()
                }
            })
            list.addView(row)
        }
    }

    private fun showVoice() {
        val name = app.speaker.currentVoiceName
        txtVoice.text = if (name != null) "Đang dùng: $name" else
            (app.speaker.initError ?: "Đang khởi động Google TTS…")
    }

    private fun chooseVoice() {
        val voices = app.speaker.engineVoices
        if (voices.isEmpty()) {
            toast("Chưa có giọng tiếng Việt. Bấm “Tải giọng tiếng Việt offline” trước.")
            return
        }
        val labels = voices.map { v ->
            v.name + if (v.isNetworkConnectionRequired) "  (cần mạng)" else "  (offline)"
        }.toTypedArray()
        val current = voices.indexOfFirst { it.name == app.speaker.currentVoiceName }
        var picked = current
        AlertDialog.Builder(this)
            .setTitle("Chọn giọng (bấm để nghe thử)")
            .setSingleChoiceItems(labels, current) { _, which ->
                picked = which
                app.speaker.setVoice(voices[which].name)
                app.speaker.preview("Xin chào anh Duy, em là Trợ lý Elantra.")
            }
            .setPositiveButton("Dùng giọng này") { _, _ ->
                if (picked >= 0) app.speaker.setVoice(voices[picked].name)
                showVoice()
            }
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        updater?.release()
        scope.cancel()
        super.onDestroy()
    }
}
