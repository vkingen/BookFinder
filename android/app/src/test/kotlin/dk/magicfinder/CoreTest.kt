package dk.magicfinder

import androidx.test.ext.junit.runners.AndroidJUnit4
import dk.magicfinder.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

private fun unzip(file: File) = GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }
private fun <T> JSONArray.each(f: (JSONObject) -> T) = (0 until length()).map { f(getJSONObject(it)) }

class Memory(val map: MutableMap<String, String> = HashMap()) : Cache {
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
}

@RunWith(AndroidJUnit4::class)
class CoreTest {
    private val spelling = Spelling(unzip(File("src/main/assets/words.gzip")))
    private val offline: (String) -> String = { throw IOException("offline") }

    private fun flat(text: String, x: Int, y: Int, w: Int, h: Int) =
        Line(text, listOf(x to y, x + w to y, x + w to y + h, x to y + h).map { Point(it.first.toDouble(), it.second.toDouble()) })

    /** Replays the photos through the recorded catalogue answers of the PC version. */
    @Test
    fun findsTheSameBooksAsThePcVersion() {
        val p = JSONObject(unzip(File("src/test/resources/parity.gzip")))
        p.getJSONObject("slugs").let { o -> o.keys().forEach { assertEquals(o.getString(it), slugify(it)) } }
        p.getJSONObject("spellings").let { o -> o.keys().forEach { assertEquals(it, o.getJSONArray(it).toString(), JSONArray(spelling.of(it)).toString()) } }
        p.getJSONArray("ratios").let { a ->
            for (n in 0 until a.length()) a.getJSONArray(n).let { r ->
                assertEquals(r.getDouble(2), ratio(r.getString(0), r.getString(1)), 1e-6)
                assertEquals(r.getDouble(3), tokenSetRatio(r.getString(0), r.getString(1) + " " + r.getString(0)), 1e-6)
            }
        }
        val answers = p.getJSONObject("answers")
        val cache = Memory().apply { answers.keys().forEach { map[it] = answers.getJSONArray(it).toString() } }
        val problems = mutableListOf<String>()
        var books = 0
        p.getJSONArray("cases").each { c ->
            val lines = c.getJSONArray("lines").each { l ->
                val box = l.getJSONArray("box")
                Line(l.getString("text"), (0..3).map { Point(box.getJSONArray(it).getDouble(0), box.getJSONArray(it).getDouble(1)) }, l.getString("alt"))
            }
            val want = c.getJSONArray("books").each { "${it.getString("title")} | ${it.optString("author")} | ${it.getBoolean("sure")}" }.toSet()
            val asked = mutableListOf<String>()
            val result = Identifier(Catalogue(cache) { asked += it; offline(it) }, spelling).identify(lines)
            val got = result.books.map { "${it.record.title} | ${it.record.author} | ${it.sure}" }.toSet()
            books += want.size
            if (asked.isNotEmpty()) problems += "${c.getString("name")}: ${asked.size} different questions, e.g. ${asked[0].takeLast(200)}"
            if (want != got) problems += "${c.getString("name")}: missing ${want - got}, extra ${got - want}"
        }
        println("PARITY books=$books problems=${problems.size}\n" + problems.joinToString("\n"))
        assertTrue(problems.joinToString("\n"), problems.isEmpty() && books > 60)
    }

    @Test
    fun printedIsbns() {
        for (t in listOf("ISBN: 978-87-87698-33-7", "1SBN 978 87 87698 33 7", "9788787698337")) assertEquals(listOf("9788787698337"), isbns(listOf(t)))
        assertEquals(emptyList<String>(), isbns(listOf("5701234567890", "tlf 12 34 56 78")))
    }

    @Test
    fun explainedLinesAreNotLookedUpAgain() {
        val asked = mutableListOf<String>()
        val id = Identifier(Catalogue(Memory()) { asked += it; offline(it) }, spelling)
        id.identify(listOf(flat("Ude for uden", 0, 300, 250, 50), flat("Niels Krause-Kjær", 0, 0, 250, 50)), skip = setOf(0, 1))
        assertTrue(asked.isEmpty())
        assertFalse(id.identify(listOf(flat("Ude for uden", 0, 300, 250, 50))).healthy)
    }

    @Test
    fun bogbasenPage() {
        val page = """<a>Lars</a><p>Senest opdateret 25. oktober</p><h1>Helten &amp;#039;s</h1><i>Af</i><b>Kidde, Harald</b>
            5.<i>udgave fra</i><b>1949</b><i>p&aring; forlaget</i><b>Gyldendal</b><i>pris:</i><b>1.060 kr</b><p>Senest opdateret 1. maj</p><i>pris:</i><b>5 kr</b>"""
        assertEquals(Bogbasen.Page("Helten 's", "Kidde, Harald", "1949", "Gyldendal", 1060), Bogbasen.parsePage(page))
        assertNull(Bogbasen.parsePage("<p>gone</p>").price)
    }

    @Test
    fun authorsAndListings() {
        assertTrue(authorSeen("Harald Kidde", listOf("Kidde, Harald")) && authorSeen("Henrik Mahncke, Meik Wiking", listOf("Wiking, Meik")))
        assertFalse(authorSeen("Hvass, Hans", listOf("Skov, Hans")) || authorSeen(null, listOf("Skov, Hans")))
        val found = listOf(1L to "storken", 2L to "storken", 3L to "storken", 4L to "storken-en-kulturhistorie", 5L to "stork-og-ko")
        assertEquals(listOf(3L, 4L, 2L, 1L), rankListings("Storken", found, 8).map { it.first })
        assertEquals(200, median(listOf(60, 200, 210)))
    }

    @Test
    fun marcRecords() {
        fun rec(leader: String, title: String) = """<record xmlns="http://www.loc.gov/MARC21/slim"><leader>$leader</leader><datafield tag="100"><subfield code="a">Ravn, Malene</subfield>
            </datafield><datafield tag="245"><subfield code="a">$title :</subfield></datafield></record>"""
        val found = Catalogue.parseMarc("<r>${rec("00000nam", "I dine øjne")}${rec("00000nab", "En anmeldelse")}</r>")
        assertEquals(listOf(Record("I dine øjne", null, "Ravn, Malene", listOf("Ravn, Malene"), null)), found)
    }
}
