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
    lateinit var llm: LlmManager; private set
    lateinit var memory: MemoryStore; private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppConfig.init(this)
        prefs = Prefs(this)
        news = NewsRepository(this, prefs)
        speaker = Speaker(this, prefs)
        llm = LlmManager(this)
        memory = MemoryStore(this)
    }

    companion object {
        lateinit var instance: App; private set
    }
}
