package dk.magicfinder

import android.app.Application
import android.content.Context
import dk.magicfinder.core.Catalogue
import dk.magicfinder.core.Identifier
import dk.magicfinder.core.Spelling
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.zip.GZIPInputStream

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store by lazy { Store(this) }
    val index by lazy { ListingIndex(this) }
    val catalogue by lazy { Catalogue(store) }
    val identifier by lazy {
        Identifier(catalogue, Spelling(GZIPInputStream(assets.open("words.gzip")).bufferedReader().use { it.readText() }))
    }
    val scan by lazy { ScanSession(this) }
    val photos by lazy { PhotoReader(this) }

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    val benchmark by lazy { MutableStateFlow(prefs.getInt("benchmark", 100)) }

    /** Photos or live camera, whichever was used last. */
    var live: Boolean
        get() = prefs.getBoolean("live", false)
        set(on) = prefs.edit().putBoolean("live", on).apply()

    fun setBenchmark(kr: Int) {
        benchmark.value = kr
        prefs.edit().putInt("benchmark", kr).apply()
    }

    override fun onCreate() {
        super.onCreate()
        Notices.createChannels(this)
        scope.launch {
            index.prepare()
            identifier // loads the word lists
        }
    }
}

val Context.app get() = applicationContext as App
