package dk.magicfinder

import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dk.magicfinder.core.Line
import dk.magicfinder.core.Point
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** Uses the real websites, so it only runs with LIVE=1 set. */
@RunWith(AndroidJUnit4::class)
class LiveTest {
    private fun line(text: String, y: Double, h: Double) = Line(text, listOf(Point(20.0, y), Point(280.0, y), Point(280.0, y + h), Point(20.0, y + h)))

    @Test
    fun fromCameraTextToNotification() {
        assumeTrue(System.getenv("LIVE") == "1")
        val app = ApplicationProvider.getApplicationContext<App>()
        val cover = listOf(line("Niels", 22.0, 54.0), line("Krause-Kjær", 66.0, 60.0), line("BERLINGSKE", 354.0, 8.0), line("Ude for uden", 366.0, 52.0), line("Lindhardt og Ringhof", 418.0, 16.0))
        val pile = listOf(line("Hans Rosling", 10.0, 20.0), line("FACTFULNESS", 40.0, 50.0))
        fun until(what: String, ok: () -> Boolean) {
            val end = System.currentTimeMillis() + 60_000
            while (!ok()) { assertTrue("$what: ${app.store.books.value} ${app.scan.view.value}", System.currentTimeMillis() < end); Thread.sleep(100) }
        }
        app.scan.begin()
        for ((n, lines) in listOf(cover, pile).withIndex()) {
            repeat(2) { app.scan.onFrame(Frame(300, 450, lines, emptyList())) }
            until("book ${n + 1}") { app.store.books.value.size == n + 1 && !app.scan.view.value.searching }
        }
        app.scan.onFrame(Frame(300, 450, emptyList(), listOf("9788787698337")))
        until("ISBN") { app.store.books.value.size == 3 }
        assertEquals(setOf("Ude for uden", "Factfulness", "Mit Odense"), app.store.books.value.map { it.title }.toSet())

        app.setBenchmark(50)
        assertNotNull("scanning starts the service", shadowOf(app).nextStartedService)
        val service = Robolectric.buildService(PriceService::class.java, Intent()).create().startCommand(0, 1)
        until("prices") { app.store.pending() == 0 }
        val b = app.store.books.value.first { it.title == "Factfulness" }
        println("LIVE ${app.store.books.value.map { "${it.title}: ${it.price} ${it.section(50)}" }}")
        assertTrue(b.listings.size >= 3 && b.price!! > 50)
        val shown = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.map { it.extras.getCharSequence("android.title").toString() }
        println("NOTIFICATIONS $shown")
        assertTrue(shown.any { it == "${b.price} kr: Factfulness" })
        until("service stops") { shadowOf(service.get()).isStoppedBySelf }
    }
}
