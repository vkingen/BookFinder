package dk.magicfinder.core

import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Semaphore
import javax.xml.parsers.SAXParserFactory

data class Record(val title: String, val subtitle: String?, val author: String?, val people: List<String>, val year: String?, val kind: Kind = Kind.BOOK)

/** What sort of thing was scanned. Only books have a price source. */
enum class Kind(val label: String, val plural: String) {
    BOOK("Book", "Books"), MUSIC("Music", "Music"), FILM("Film", "Films"), GAME("Game", "Games"), OTHER("Other", "Other")
}

class HttpError(val code: Int) : IOException("HTTP $code")

fun httpGet(url: String): String {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15_000
    c.readTimeout = 25_000
    c.setRequestProperty("User-Agent", "BookScanner/1.0")
    if (c.responseCode != 200) {
        val code = c.responseCode
        c.disconnect()
        throw HttpError(code)
    }
    // Read to the end and not disconnected, so the next question reuses the connection
    return c.inputStream.bufferedReader().use { it.readText() }
}

/** Remembers answers so the same question is not sent twice. */
interface Cache {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/** Which book is this? The Royal Danish Library catalogue, then Open Library. */
class Catalogue(private val cache: Cache, private val get: (String) -> String = ::httpGet) {
    private val slots = Semaphore(5) // keep the load on the library low

    fun search(query: String, limit: Int = 50): List<Record> = cached("$limit|$query") {
        ask(query, limit) { it == Kind.BOOK }
    }

    private fun ask(query: String, limit: Int, want: (Kind) -> Boolean): List<Record> {
        val xml = get("$LIBRARY?version=1.2&operation=searchRetrieve&recordSchema=marcxml&maximumRecords=$limit&query=${enc(query)}")
        if ("<diagnostic" in xml) return emptyList() // refused, and asking again will not help
        return parseMarc(xml).filter { want(it.kind) }
    }

    fun openLibrary(query: String): List<Record> = cached("ol|$query") {
        val docs = JSONObject(get("$OPEN_LIBRARY?q=${enc(query)}&limit=10&fields=title,subtitle,author_name,first_publish_year")).getJSONArray("docs")
        (0 until docs.length()).map(docs::getJSONObject).mapNotNull { d ->
            val people = d.optJSONArray("author_name")?.strings().orEmpty()
            if (people.isEmpty() || !d.has("title")) return@mapNotNull null
            Record(d.getString("title"), d.text("subtitle"), people[0], people, d.optInt("first_publish_year").takeIf { it > 0 }?.toString())
        }
    }

    /** Music, films and games by the barcode on the back. The library knows most Danish releases. */
    fun byBarcode(ean: String): Record? {
        val short = ean.trimStart('0')
        val query = listOf(ean, short).distinct().joinToString(" or ") { "alma.standard_number=\"$it\"" }
        cached("ean|$ean") { ask(query, 5) { true } }.firstOrNull()?.let { return it }
        // Free and without an account, but only 100 a day and 6 a minute. Over that, the item stays unsorted
        return try { cached("upc|$ean") {
            val items = JSONObject(get("$BARCODES?upc=$ean")).optJSONArray("items") ?: return@cached emptyList()
            (0 until items.length()).map(items::getJSONObject).mapNotNull { i ->
                val title = i.text("title") ?: return@mapNotNull null
                Record(title, null, i.text("brand"), emptyList(), null, kindOf(i.optString("category")))
            }
        }.firstOrNull() } catch (e: HttpError) { null }
    }

    /** A film, game or record by the title on its front. [have]: every word that was read. */
    fun byTitle(title: String, kind: Kind, have: List<String>): Record? {
        val ws = content(title).sortedByDescending { it.length }.take(3)
        if (ws.isEmpty()) return null
        val read = have.flatMap(::words).map(::slugify)
        val query = ws.joinToString(" and ") { "alma.title=\"$it\"" }
        return cached("$kind|$query") { ask(query, 50) { it == kind } }
            .filter { r -> content(r.title).map(::slugify).let { t -> t.isNotEmpty() && t.all { w -> read.any { ratio(w, it) >= 85 } } } }
            .maxByOrNull { it.title.length }
    }

    fun byIsbn(isbn: String): Record? =
        (search("alma.isbn=$isbn", 5).ifEmpty { openLibrary("isbn:$isbn") }).firstOrNull()

    private fun cached(key: String, fetch: () -> List<Record>): List<Record> {
        cache.get(key)?.let { return recordsFrom(it) }
        slots.acquire()
        val found = try { fetch() } finally { slots.release() }
        cache.put(key, toJson(found))
        return found
    }

    companion object {
        private const val LIBRARY = "https://kbdk-kgl.alma.exlibrisgroup.com/view/sru/45KBDK_KGL"
        private const val OPEN_LIBRARY = "https://openlibrary.org/search.json"
        private const val BARCODES = "https://api.upcitemdb.com/prod/trial/lookup"
        private const val MARC = "http://www.loc.gov/MARC21/slim"
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun JSONObject.text(key: String) = if (isNull(key)) null else optString(key).ifEmpty { null }

        fun recordsFrom(json: String): List<Record> {
            val a = JSONArray(json)
            return (0 until a.length()).map(a::getJSONObject).map {
                Record(it.getString("title"), it.text("subtitle"), it.text("author"), it.getJSONArray("people").strings(), it.text("year"),
                    it.text("kind")?.let(Kind::valueOf) ?: Kind.BOOK)
            }
        }

        fun toJson(records: List<Record>) = JSONArray(records.map {
            JSONObject().put("title", it.title).put("subtitle", it.subtitle).put("author", it.author)
                .put("people", JSONArray(it.people)).put("year", it.year).also { o -> if (it.kind != Kind.BOOK) o.put("kind", it.kind.name) }
        }).toString()

        fun kindOf(category: String) = when {
            "Video Game" in category -> Kind.GAME
            "Music" in category -> Kind.MUSIC
            "DVD" in category || "Video" in category || "Film" in category -> Kind.FILM
            "Book" in category -> Kind.BOOK
            else -> Kind.OTHER
        }

        fun parseMarc(xml: String): List<Record> = MarcReader().also {
            SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().parse(xml.byteInputStream(), it)
        }.records

        private class MarcReader : DefaultHandler() {
            val records = mutableListOf<Record>()
            private val fields = HashMap<String, MutableList<String>>()
            private val text = StringBuilder()
            private var leader = ""
            private var tag = ""
            private var code = ""

            override fun startElement(uri: String, name: String, qName: String, a: Attributes) {
                text.setLength(0)
                if (uri != MARC) return
                when (name) {
                    "record" -> { fields.clear(); leader = "" }
                    "datafield" -> tag = a.getValue("tag").orEmpty()
                    "subfield" -> code = a.getValue("code").orEmpty()
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) { text.append(ch, start, length) }

            override fun endElement(uri: String, name: String, qName: String) {
                if (uri != MARC) return
                when (name) {
                    "leader" -> leader = text.toString()
                    "subfield" -> clean(text.toString())?.let { fields.getOrPut(tag + code) { mutableListOf() }.add(it) }
                    "record" -> finish()
                }
            }

            private fun subs(key: String): List<String> = fields[key].orEmpty()

            private fun finish() {
                // Leave out articles and manuscripts
                if (leader.length > 7 && leader[7] !in "ms") return
                val kind = when (leader.getOrElse(6) { 'a' }) { 'a' -> Kind.BOOK; 'j', 'i' -> Kind.MUSIC; 'g' -> Kind.FILM; 'm' -> Kind.GAME; else -> return }
                val title = subs("245a").firstOrNull() ?: return
                val people = (subs("100a") + subs("700a")).distinct()
                val credit = subs("245c")
                val year = Regex("\\d{4}").find((subs("260c") + subs("264c")).joinToString(" "))?.value
                records += Record(title, subs("245b").firstOrNull(), people.firstOrNull() ?: credit.firstOrNull(), people.ifEmpty { credit }, year, kind)
            }
        }

        private fun clean(s: String?) = s.orEmpty().replace(Regex("\\s+"), " ").trim(' ', ':', '/', ';', ',', '.', '=').ifEmpty { null }
    }
}
