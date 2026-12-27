package dk.magicfinder

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dk.magicfinder.core.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random

/** Real websites, so LIVE=1. A hand-held camera: blurry at first, words missing or misread now and then. */
@RunWith(AndroidJUnit4::class)
class ShakyTest {
    private val covers = mapOf(
        "Ude for uden" to listOf(Triple("Niels", 22.0, 54.0), Triple("Krause-Kjær", 66.0, 60.0), Triple("BERLINGSKE", 354.0, 8.0), Triple("Ude for uden", 366.0, 52.0), Triple("Lindhardt og Ringhof", 418.0, 16.0)),
        "Factfulness" to listOf(Triple("Hans Rosling", 10.0, 20.0), Triple("FACTFULNESS", 40.0, 50.0)),
        "Livets tynde vægge" to listOf(Triple("Nina Burton", 20.0, 40.0), Triple("Livets tynde vægge", 80.0, 50.0), Triple("Gads Forlag", 400.0, 12.0)),
    )

    @Test
    fun handHeld() {
        assumeTrue(System.getenv("LIVE") == "1")
        val app = ApplicationProvider.getApplicationContext<App>()
        val rnd = Random(4)
        fun blur(s: String, p: Double) = s.map { if (it.isLetter() && rnd.nextDouble() < p) "aeiourntlc"[rnd.nextInt(10)] else it }.joinToString("")
        val report = covers.map { (title, cover) ->
            app.scan.begin()
            var at = -1.0
            val start = System.currentTimeMillis()
            while (at < 0 && System.currentTimeMillis() - start < 20_000) {
                val t = (System.currentTimeMillis() - start) / 1000.0
                val p = if (t < 3) 0.35 else 0.04 // the first seconds are aiming and focusing
                val lines = cover.filter { rnd.nextDouble() < if (t < 3) 0.6 else 0.9 }.map { (s, y, h) -> Line(blur(s, p), listOf(Point(20.0, y), Point(280.0, y), Point(280.0, y + h), Point(20.0, y + h))) }
                app.scan.onFrame(Frame(300, 450, lines, emptyList()))
                if (app.store.books.value.any { it.title == title }) at = t
                Thread.sleep(250)
            }
            "$title: ${if (at < 0) "NOT FOUND" else "%.1f s".format(at)}"
        }
        println("SHAKY $report  list ${app.store.books.value.map { it.title }}")
        assertTrue("$report", report.none { "NOT" in it })
    }

    /** The parts of a cover rarely become readable at the same moment. */
    @Test
    fun titleFirstAuthorLater() {
        assumeTrue(System.getenv("LIVE") == "1")
        val app = ApplicationProvider.getApplicationContext<App>()
        val cases = covers + ("Storken" to listOf(Triple("STORKEN", 40.0, 60.0), Triple("Hans Hvass", 300.0, 30.0))) + ("Prins" to listOf(Triple("Prins", 40.0, 60.0), Triple("Ib Michael", 300.0, 30.0)))
        val report = cases.flatMap { (title, cover) -> listOf(false, true).map { authorFirst ->
            app.scan.begin()
            app.store.books.value.forEach { app.store.correct(it.id, it.let { b -> Record("gone ${b.id}", null, "x", listOf("Nobody"), null) }) }
            val big = cover.first { slugify(it.first) == slugify(title) }
            val order = if (authorFirst) cover.filter { it != big } + big else listOf(big) + cover.filter { it != big }
            var at = -1.0
            val start = System.currentTimeMillis()
            while (at < 0 && System.currentTimeMillis() - start < 9_000) {
                val t = (System.currentTimeMillis() - start) / 1000.0
                val lines = order.take(if (t < 2) 1 else order.size).map { (s, y, h) -> Line(s, listOf(Point(20.0, y), Point(280.0, y), Point(280.0, y + h), Point(20.0, y + h))) }
                app.scan.onFrame(Frame(300, 450, lines, emptyList()))
                if (app.store.books.value.any { slugify(it.title) == slugify(title) && it.sure }) at = t
                Thread.sleep(250)
            }
            "$title ${if (authorFirst) "last" else "first"}: ${if (at < 0) "NOT FOUND" else "%.1f s".format(at)}"
        } }
        println("LATER $report")
        assertTrue("$report", report.none { "NOT" in it })
    }
}
