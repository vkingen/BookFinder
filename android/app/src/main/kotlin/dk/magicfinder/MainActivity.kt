package dk.magicfinder

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dk.magicfinder.ui.AppTheme
import dk.magicfinder.ui.HomeScreen
import dk.magicfinder.ui.ScannerScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppTheme {
                var scanning by rememberSaveable { mutableStateOf(false) }
                val books by app.store.books.collectAsStateWithLifecycle()
                val benchmark by app.benchmark.collectAsStateWithLifecycle()
                if (scanning) {
                    BackHandler { scanning = false }
                    ScannerScreen(app.scan, books, benchmark, onClose = { scanning = false })
                } else {
                    val ready by app.index.ready.collectAsStateWithLifecycle()
                    val photos by app.store.photos.collectAsStateWithLifecycle()
                    HomeScreen(books, photos, benchmark, ready, app::setBenchmark, onScan = { scanning = true }, onCorrect = { b, r ->
                        app.store.correct(b.id, r)
                        PriceService.start(this)
                    }, onName = { p, r ->
                        app.store.add(r, true)
                        app.store.removePhoto(p)
                        PriceService.start(this)
                    }, onRetry = { p ->
                        app.store.setPhoto(p.id, Photo.State.WAITING)
                        PriceService.start(this)
                    }, onDelete = app.store::removePhoto, onRemove = { gone ->
                        gone.forEach { Notices.remove(this, it) }
                        app.store.remove(gone.map { it.id })
                    })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (app.store.pending() > 0 || app.store.waitingPhotos() > 0) PriceService.start(this) // pick up where it stopped
    }
}
