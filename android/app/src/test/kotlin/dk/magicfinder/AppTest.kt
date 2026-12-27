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
import dk.magicfinder.core.Catalogue
import dk.magicfinder.core.HttpError
import dk.magicfinder.core.Kind
import dk.magicfinder.core.kindFrom
import dk.magicfinder.core.products
import dk.magicfinder.core.Line
import dk.magicfinder.core.Point
import dk.magicfinder.core.Record
import dk.magicfinder.ui.AppTheme
import dk.magicfinder.ui.HomeScreen
import dk.magicfinder.ui.ScannerLayout
import dk.magicfinder.ui.Shots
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
        val a = store.add(rec("Storken", "Skov, Hans"), true).book
        assertTrue(store.add(rec("Storken", "Hans Skov"), true).let { it.again && it.book.id == a.id }) // same book scanned twice
        assertEquals(1, store.books.value.size)
        val b = store.add(rec("Factfulness", "Rosling, Hans"), false).book
        val c = store.add(rec("Ude for uden", "Krause-Kjær, Niels"), true).book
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
        val back = again.add(rec("Storken", "Skov, Hans"), true) // taken off the list, but remembered with its price
        assertTrue(back.again && back.book.price == 60 && back.book.done && again.books.value.size == 3)
    }

    private fun seen(title: String, vararg other: String, score: Double = 10.0) = Evidence(setOf(title), other.toSet(), score)

    @Test
    fun oneBookGivesOneEntry() {
        val store = Store(context)
        fun titles() = store.books.value.map { it.title }.sorted()
        // First only the author was readable and was taken for a title, then both were
        store.add(rec("Stephen Hawking", "White, Michael"), false, null, seen("stephen-hawking"))
        store.add(rec("A brief history of time", "Hawking, Stephen"), true, null, seen("brief-history-of-time", "stephen-hawking", score = 30.0))
        assertEquals(listOf("A brief history of time"), titles())
        store.add(rec("Stephen Hawking", "White, Michael"), false, null, seen("stephen-hawking"))
        assertEquals(listOf("A brief history of time"), titles())
        // A guess from the title, then the right author
        store.add(rec("Mennesker og typer", "En, Anden"), false, null, seen("mennesker-og-typer"))
        store.add(rec("Mennesker og typer", "Helweg, Hjalmar"), true, null, seen("mennesker-og-typer", "hjalmar-helweg", score = 25.0))
        assertEquals("Hjalmar Helweg", store.books.value.single { it.title == "Mennesker og typer" }.authorName)
        // Another edition of the same text
        store.add(rec("Prinssi", "Michael, Ib"), true, null, seen("ib-michael-prins", score = 12.0))
        store.add(rec("Prins", "Michael, Ib"), true, null, seen("ib-michael-prins", score = 15.0))
        assertEquals(listOf("A brief history of time", "Mennesker og typer", "Prins"), titles())
        // Really different books stay apart
        store.add(rec("Storken", "Skov, Hans"), true, null, seen("storken", "hans-skov"))
        store.add(rec("Storken", "Hvass, Hans"), true, null, seen("storken", "hans-hvass"))
        store.add(rec("Mesterværket", "Hawking, Stephen"), true, null, seen("mestervaerket", "stephen-hawking"))
        assertEquals(6, titles().size)
    }

    @Test
    fun updatingKeepsTheOldList() {
        context.openOrCreateDatabase("books.db", 0, null).use { db ->
            db.execSQL("CREATE TABLE book(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, author TEXT, people TEXT NOT NULL, sure INTEGER NOT NULL, isbn TEXT, scanned INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, checked TEXT NOT NULL DEFAULT '', notified INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE hit(book INTEGER NOT NULL, listing INTEGER NOT NULL, PRIMARY KEY(book, listing))")
            db.execSQL("CREATE TABLE page(id INTEGER PRIMARY KEY, title TEXT, author TEXT, year TEXT, price INTEGER, fetched INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE answer(query TEXT PRIMARY KEY, records TEXT NOT NULL, fetched INTEGER NOT NULL)")
            db.execSQL("INSERT INTO book(title, author, people, sure, scanned, done) VALUES('Prins', 'Michael, Ib', '[\"Michael, Ib\"]', 1, ${System.currentTimeMillis()}, 1)")
            db.version = 1
        }
        val store = Store(context)
        assertEquals("Ib Michael", store.books.value.single().authorName)
        assertTrue(store.add(rec("Prins", "Michael, Ib"), true).again)
    }

    @Test
    fun eachPictureIsReadInOneDirection() {
        var now = 0L
        val r = FrameReader { now }
        assertEquals(setOf(0, 90, 270), (1..3).map { r.nextTurn() }.toSet()) // nothing seen yet: every way
        r.combine(90, listOf(line("Spine", 0.0, 0.0, 9.0, 90.0)), 100, 200, emptyList())
        val turns = (1..12).map { r.nextTurn() }
        assertTrue(turns.count { it == 90 } == 8 && 0 in turns && 270 in turns)
        now = 1000
        val f = r.combine(0, listOf(line("Cover", 0.0, 0.0, 90.0, 9.0)), 100, 200, emptyList())
        assertEquals(listOf("Cover", "Spine"), f.lines.map { it.text })
        assertEquals(setOf(0), f.fresh)
        now = 9000
        assertEquals(emptyList<Line>(), r.combine(270, emptyList(), 100, 200, emptyList()).lines)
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
        var now = 0L
        val m = SceneMemory { now }
        fun see(lines: List<Line>): SceneMemory.Scene { now += 300; m.read(lines); return m.look(lines) }
        val shelf = listOf(line("Bargums synder", 0.0, 0.0, 200.0, 30.0), line("SOFIE MALMBORG", 0.0, 50.0, 200.0, 20.0))
        assertTrue(see(shelf).ask.isEmpty()) // first sight may be a blur
        assertTrue(m.look(shelf).ask.isEmpty()) // looking again at the same reading proves nothing
        assertEquals(setOf(0, 1), see(shelf).ask)
        m.asked(shelf, shelf)
        m.answered(shelf)
        assertTrue(see(shelf).ask.isEmpty()) // nothing new to ask
        val more = shelf + line("Factfulness", 0.0, 90.0, 200.0, 30.0)
        see(more)
        assertEquals(setOf(0, 1, 2), see(more).ask) // new text may be the missing author
        m.asked(more, more)
        assertTrue(see(more + line("Hans Rosling", 0.0, 130.0, 200.0, 30.0)).ask.isEmpty()) // still waiting for the answer
        m.explain(listOf("Factfulness"))
        assertTrue(see(more).let { it.explained == setOf(2) && it.ask.isEmpty() })
    }

    @Test
    fun picturesAreTurned() {
        // 3 wide, 2 high, with one byte of padding on each row
        val p = byteArrayOf(1, 2, 3, 0, 4, 5, 6, 0)
        fun turn(d: Int) = FrameReader.turnedGrey(p, 4, 3, 2, d).take(6).map { it.toInt() }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), turn(0))
        assertEquals(listOf(4, 1, 5, 2, 6, 3), turn(90))
        assertEquals(listOf(6, 5, 4, 3, 2, 1), turn(180))
        assertEquals(listOf(3, 6, 2, 5, 1, 4), turn(270))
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
        picture("home") { HomeScreen(shelf, listOf(Photo(1, "x", 0, Photo.State.UNSORTED, "GASOLIN", Kind.MUSIC), Photo(2, "y", 0, Photo.State.WAITING, "", null)), 100, true, { benchmark = it }, {}, {}, { _, _ -> }, { _, _ -> }, {}, {}) }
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
        picture("scan") { ScannerLayout(ScanView(1080, 1920, seen, searching = true, found = listOf(1, 4, 5), again = setOf(4), speed = "3.1 pictures a second, last lookup 1.2 s"), shelf, 100, true, {}, Shots(), {}, false, {}, {}) {} }
        compose.onNodeWithText("Book: Factfulness").assertExists()
        save("scan")
    }

    @Test
    fun photoScreen() {
        picture("photos") { ScannerLayout(ScanView(found = listOf(1, 4)), shelf, 100, false, {}, Shots(3, 1), {}, false, {}, {}) {} }
        compose.onNodeWithText("Take photo").assertExists()
        save("photos")
    }

    /** Barcode answers are made up here; LiveTest asks the real services. */
    @Test
    @Config(application = App::class)
    fun photosAreSortedByThemselves() {
        val marc = { type: Char, title: String -> "<r xmlns=\"http://www.loc.gov/MARC21/slim\"><record><leader>00000n${type}m a22</leader><datafield tag=\"245\"><subfield code=\"a\">$title</subfield></datafield></record></r>" }
        assertEquals(listOf(Kind.MUSIC, Kind.FILM, Kind.GAME, Kind.BOOK), "jgma".map { Catalogue.parseMarc(marc(it, "x"))[0].kind })
        assertEquals(listOf("0886975775729"), products(listOf("886975775729", "9788787698337", "2000000000008", "123")))
        assertEquals(Kind.GAME, kindFrom(listOf(line("PlayStation 2", 0.0, 0.0, 9.0, 9.0), line("DVD", 0.0, 0.0, 9.0, 9.0))))
        assertNull(kindFrom(listOf(line("Abcd stereotyper", 0.0, 0.0, 9.0, 9.0))))

        val app = ApplicationProvider.getApplicationContext<App>()
        val store = app.store
        for (n in 1..2) store.addPhoto(java.io.File(context.cacheDir, "$n.jpg").apply { writeText("x") }.path)
        app.store.put("ean|0886975775729", Catalogue.toJson(listOf(Record("100 movie hits", null, null, emptyList(), null, Kind.MUSIC))))
        val frames = ArrayDeque(listOf(Frame(100, 100, emptyList(), listOf("886975775729")), Frame(100, 100, emptyList(), emptyList())))
        kotlinx.coroutines.runBlocking { PhotoReader(app) { frames.removeFirst() }.run {} }
        assertEquals(listOf("100 movie hits" to Kind.MUSIC), store.books.value.map { it.title to it.kind })
        assertEquals(listOf(Photo.State.UNSORTED), store.photos.value.map { it.state })
        assertFalse(java.io.File(context.cacheDir, "1.jpg").exists()) // sorted, so not kept
        store.removePhoto(store.photos.value[0])
        assertFalse(java.io.File(context.cacheDir, "2.jpg").exists())
        store.correct(store.books.value[0].id, Record("Factfulness", null, "Hans Rosling", listOf("Hans Rosling"), null))
        assertEquals(Kind.BOOK, store.books.value.single().kind)
    }
}
