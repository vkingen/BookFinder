package dk.magicfinder

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dk.magicfinder.core.Bogbasen
import dk.magicfinder.core.HttpError
import dk.magicfinder.core.Line
import dk.magicfinder.core.Point
import dk.magicfinder.core.Record
import dk.magicfinder.ui.AppTheme
import dk.magicfinder.ui.HomeScreen
import dk.magicfinder.ui.ScannerLayout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun rec(title: String, vararg people: String) = Record(title, null, people.firstOrNull(), people.toList(), null)
    private fun page(author: String, price: Int?) = Bogbasen.Page("T", author, "1999", null, price)
    private fun line(text: String, x: Double, y: Double, w: Double, h: Double) =
        Line(text, listOf(Point(x, y), Point(x + w, y), Point(x + w, y + h), Point(x, y + h)))

    @Test
    fun pricesNotifyAndSort() {
        val store = Store(context)
        val a = store.add(rec("Storken", "Skov, Hans"), true)!!
        assertNull(store.add(rec("Storken", "Hans Skov"), true)) // same book scanned twice
        val b = store.add(rec("Factfulness", "Rosling, Hans"), false)!!
        val c = store.add(rec("Ude for uden", "Krause-Kjær, Niels"), true)!!
        val pages = mapOf(1L to page("Hvass, Hans", 900), 2L to page("Hans Skov", 60), 3L to page("Hans Rosling", 300), 4L to page("Hans Rosling", 20), 6L to page("Hans Rosling", 40))
        val listed = mapOf("Storken" to listOf(1L, 2L), "Factfulness" to listOf(3L, 5L, 4L, 6L), "Ude for uden" to emptyList())
        val log = mutableListOf<String>()
        val order = mutableListOf<Long>()
        var broken = true
        val pricer = Pricer(store, { t -> listed.getValue(t).map { it to "x" } }, { id, _ ->
            if (id == 4L && broken) { broken = false; throw IOException("offline") }
            order += id
            pages[id] ?: throw HttpError(404)
        }, { 100 }, { log += "worth ${it.title} ${it.price}" }, { log += "not ${it.title}" })
        var steps = 0
        while (try { pricer.step() } catch (e: IOException) { true }) assertTrue(++steps < 50)

        assertEquals(setOf(1L, 3L), order.take(2).toSet()) // one check per book before seconds
        assertEquals(60, store.book(a.id)!!.price) // the 900 kr Storken is by someone else
        assertEquals(Section.OTHER, store.book(a.id)!!.section(100))
        assertEquals(Section.NO_PRICE, store.book(c.id)!!.section(100))
        assertEquals(3, store.book(b.id)!!.listings.size) // continued after the lost connection and the 404
        assertEquals("worth Factfulness 300", log[0])
        assertEquals("not Factfulness", log.last { !it.startsWith("worth Factfulness 160") })
        assertEquals(Section.OVER, store.book(b.id)!!.section(40))

        val again = Store(context) // survives a restart
        assertEquals(store.books.value, again.books.value)
        again.remove(listOf(a.id))
        assertEquals(2, again.books.value.size)
        assertNotNull(again.add(rec("Factfulness", "Rosling, Hans"), true) ?: again.book(b.id)!!.takeIf { it.sure })
    }

    @Test
    fun listingIndexLoadsFromTheApp() {
        val index = ListingIndex(context)
        val t = System.currentTimeMillis()
        index.prepare()
        println("INDEX ${System.currentTimeMillis() - t} ms")
        assertTrue(index.search("Factfulness", 8).size in 3..8)
        assertTrue(index.search("Bevidst nærvær", 8).all { it.second.startsWith("bevidst-naervaer") })
        assertTrue(index.search("Ude for uden", 8).isEmpty())
        index.replace(1, sequenceOf(7L to "en-ny-bog"))
        assertEquals(listOf(7L), index.search("En ny bog", 8).map { it.first })
        assertTrue(index.search("Factfulness", 8).isEmpty())
    }

    @Test
    fun onlySteadyNewTextIsLookedUp() {
        val m = SceneMemory()
        val shelf = listOf(line("Bargums synder", 0.0, 0.0, 200.0, 30.0), line("SOFIE MALMBORG", 0.0, 50.0, 200.0, 20.0))
        assertFalse(m.see(shelf).worthAsking) // first sight may be a blur
        assertTrue(m.see(shelf).worthAsking)
        m.asked(shelf)
        assertTrue(m.see(shelf).worthAsking)
        m.asked(shelf)
        assertFalse(m.see(shelf).worthAsking) // asked twice, enough
        val more = shelf + line("Factfulness", 0.0, 90.0, 200.0, 30.0)
        m.see(more)
        assertTrue(m.see(more).worthAsking)
        m.explain(listOf("Factfulness"))
        assertEquals(setOf(2), m.see(more).explained)
        assertFalse(m.see(more).worthAsking)
        assertFalse(m.see(listOf(line("Fuzzy blob", 0.0, 0.0, 9.0, 9.0))).worthAsking)
    }

    @Test
    fun sidewaysTextIsPlacedBackOnThePicture() {
        // A picture 200 wide, 100 high. Turned 90 degrees clockwise, its top left corner is at (100, 0)
        assertEquals(Point(0.0, 0.0), FrameReader.turnBack(Point(100.0, 0.0), 90, 200.0, 100.0))
        assertEquals(Point(200.0, 100.0), FrameReader.turnBack(Point(0.0, 200.0), 90, 200.0, 100.0))
        assertEquals(Point(0.0, 0.0), FrameReader.turnBack(Point(0.0, 200.0), 270, 200.0, 100.0))
        assertEquals(Point(200.0, 100.0), FrameReader.turnBack(Point(100.0, 0.0), 270, 200.0, 100.0))
    }

    private fun book(id: Long, title: String, author: String, done: Boolean, sure: Boolean = true, vararg prices: Int) =
        Book(id, title, author, listOf(author), sure, null, id, done, emptySet(), false, prices.mapIndexed { i, p -> Listing(id * 10 + i, title, author, "2018", p) })

    private val shelf = listOf(
        book(1, "Factfulness", "Rosling, Hans", true, true, 125, 85, 195, 145), book(2, "Mennesker og typer", "Helweg, Hjalmar", true, false, 180),
        book(3, "Kedsomhed", "Doehlemann, Martin", true, true, 70), book(4, "Ude for uden", "Krause-Kjær, Niels", true), book(5, "Livets tynde vægge", "Burton, Nina", false),
    )

    private fun picture(name: String, content: @Composable () -> Unit) {
        compose.setContent { AppTheme(content) }
    }

    private fun save(name: String) = File("build/shots").apply { mkdirs() }.resolve("$name.png").outputStream().use {
        compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }

    @Test
    fun homeScreen() {
        var benchmark = 0
        picture("home") { HomeScreen(shelf, 100, true, { benchmark = it }, {}, {}) }
        compose.onNodeWithText("100 kr or more (2)").assertExists()
        compose.onNodeWithText("No price found (1)").assertExists()
        compose.onNodeWithText("Other (2)").assertExists()
        save("home")
        compose.onNodeWithText("Factfulness").performClick()
        compose.onNodeWithText("DBA").assertExists()
        save("home_open")
        compose.onNodeWithText("100").performTextReplacement("250")
        assertEquals(250, benchmark)
    }

    @Test
    @Config(application = Application::class, qualifiers = "w360dp-h800dp-night-xhdpi")
    fun scannerScreen() {
        val seen = listOf(Mark.FOUND, Mark.SEARCHING, Mark.READ).mapIndexed { i, m -> Seen(line("x", 150.0, 400.0 + i * 200, 700.0, 90.0).box, m) }
        picture("scan") { ScannerLayout(ScanView(1080, 1920, seen, searching = true, found = listOf(1, 4, 5)), shelf, 100, false, {}, {}) {} }
        compose.onNodeWithText("Found: Factfulness").assertExists()
        save("scan")
    }
}
