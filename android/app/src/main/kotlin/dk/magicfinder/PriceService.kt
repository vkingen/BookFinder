package dk.magicfinder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dk.magicfinder.core.Bogbasen
import dk.magicfinder.core.HttpError
import dk.magicfinder.core.Kind
import dk.magicfinder.core.authorSeen
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

object Notices {
    const val WORK = "work"
    const val WORTH = "worth"
    const val WORK_ID = 1

    private fun manager(c: Context) = c.getSystemService(NotificationManager::class.java)

    fun createChannels(c: Context) = manager(c).createNotificationChannels(
        listOf(
            NotificationChannel(WORTH, "Worth taking", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(WORK, "Price checking", NotificationManager.IMPORTANCE_LOW),
        ),
    )

    private fun open(c: Context) = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

    fun progress(c: Context, text: String): Notification = NotificationCompat.Builder(c, WORK)
        .setSmallIcon(R.drawable.ic_book).setContentTitle("Checking your finds").setContentText(text)
        .setContentIntent(open(c)).setOngoing(true).setSilent(true).build()

    fun showProgress(c: Context, text: String) = manager(c).notify(WORK_ID, progress(c, text))

    private fun tag(book: Book) = "book${book.id}"

    fun worth(c: Context, book: Book) = manager(c).notify(
        tag(book), 2,
        NotificationCompat.Builder(c, WORTH).setSmallIcon(R.drawable.ic_book)
            .setContentTitle("${book.price} kr: ${book.title}")
            .setContentText(listOfNotNull(book.authorName, if (book.sure) null else "check that the author is right").joinToString(", "))
            .setContentIntent(open(c)).setAutoCancel(true).setOnlyAlertOnce(true).setPriority(NotificationCompat.PRIORITY_HIGH).build(),
    )

    fun remove(c: Context, book: Book) = manager(c).cancel(tag(book), 2)
}

/** One step of price checking. Returns false when there is nothing left to do. */
class Pricer(
    private val store: Store,
    private val candidates: (String) -> List<Pair<Long, String>>,
    private val fetch: (Long, String) -> Bogbasen.Page,
    private val benchmark: () -> Int,
    private val worth: (Book) -> Unit,
    private val notWorth: (Book) -> Unit,
) {
    @Throws(IOException::class)
    fun step(): Boolean {
        val book = store.nextPending() ?: return false
        val next = if (book.kind != Kind.BOOK || book.people.isEmpty() || book.listings.size >= ENOUGH) null else candidates(book.title).firstOrNull { it.first !in book.checked }
        if (next == null) {
            store.setDone(book.id)
            return true
        }
        val (id, slug) = next
        val page = store.page(id) ?: try {
            store.savePage(id, fetch(id, slug))
        } catch (e: HttpError) {
            if (e.code == 429 || e.code >= 500) throw e
            null // the listing is gone
        }
        // Same title by someone else is another book
        store.setChecked(book.id, id, page != null && authorSeen(page.author, book.people))
        store.book(book.id)?.let(::tell)
        return true
    }

    private fun tell(book: Book) {
        val over = book.section(benchmark()) == Section.OVER
        if (over) worth(book) else if (book.notified) notWorth(book)
        if (over != book.notified) store.setNotified(book.id, over)
    }

    companion object {
        const val ENOUGH = 4 // listings by the right author
        const val TRY = 8 // listings opened to find them
    }
}

/** Reads photos and looks up prices while the app is in the background, and stops when every book is done. */
class PriceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null
    @Volatile private var lastStart = 0

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, Notices.WORK_ID, Notices.progress(this, "Starting"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        lastStart = startId
        if (work?.isActive != true) work = scope.launch { run() }
        return START_STICKY
    }

    private suspend fun run() {
        val app = app
        app.index.prepare()
        val pricer = Pricer(
            app.store, { app.index.search(it, Pricer.TRY) }, { id, slug -> Bogbasen.parsePage(Bogbasen.get("/showBook?id=$id-$slug")) },
            { app.benchmark.value }, { Notices.worth(app, it) }, { Notices.remove(app, it) },
        )
        do {
            coroutineScope { // photos do not wait for prices, which come one every 10 seconds
                val pricing = launch { price(app, pricer) }
                launch {
                    do {
                        app.photos.run { Notices.showProgress(app, if (it == 1) "1 photo left" else "$it photos left") }
                        delay(300)
                    } while (pricing.isActive) // photos taken meanwhile
                }
            }
            try {
                refreshIndex()
            } catch (e: IOException) {
                Log.w("MagicFinder", "book list not updated", e) // the old list still works
            }
        } while (scope.isActive && !stopSelfResult(lastStart)) // something new arrived meanwhile
    }

    private suspend fun price(app: App, pricer: Pricer) {
        while (scope.isActive) {
            val left = app.store.pending()
            if (left == 0 && app.store.waitingPhotos() > 0) { delay(500); continue } // photos may bring more
            if (left > 0) Notices.showProgress(app, if (left == 1) "1 price left" else "$left prices left")
            try {
                if (!pricer.step()) break
            } catch (e: IOException) {
                Log.w("MagicFinder", "price lookup failed", e)
                Notices.showProgress(app, "Waiting for a connection. $left left")
                delay(20_000)
            }
        }
    }

    /** Weekly, and only on Wi-Fi: the list is a large download. */
    private fun refreshIndex() {
        val net = getSystemService(ConnectivityManager::class.java)
        val free = net.getNetworkCapabilities(net.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        if (app.index.ageDays < 7 || !free) return
        val files = Bogbasen.sitemaps(Bogbasen.get("/sitemap.xml"))
        val rows = LinkedHashMap<Long, String>()
        files.forEachIndexed { n, name ->
            if (app.store.pending() > 0 || app.store.waitingPhotos() > 0) return // scanned books go first, the list can wait
            Notices.showProgress(app, "Updating the book list, part ${n + 1} of ${files.size}")
            rows.putAll(Bogbasen.parseSitemap(Bogbasen.get(name)))
        }
        if (rows.size > 100_000) app.index.replace(System.currentTimeMillis() / 1000, rows.asSequence().map { it.toPair() })
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf() // continues when the app is opened again

    override fun onDestroy() = scope.cancel()

    companion object {
        /** Safe to call at any time. */
        fun start(c: Context) {
            try {
                ContextCompat.startForegroundService(c, Intent(c, PriceService::class.java))
            } catch (e: IllegalStateException) {
                Log.w("MagicFinder", "in the background, continues when the app is opened", e)
            }
        }
    }
}
