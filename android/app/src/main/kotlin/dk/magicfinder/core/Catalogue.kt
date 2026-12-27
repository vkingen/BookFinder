package dk.magicfinder.core

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Semaphore
import javax.xml.parsers.DocumentBuilderFactory

data class Record(val title: String, val subtitle: String?, val author: String?, val people: List<String>, val year: String?)

class HttpError(val code: Int) : IOException("HTTP $code")

fun httpGet(url: String): String {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 15_000
        c.readTimeout = 25_000
        c.setRequestProperty("User-Agent", "BookScanner/1.0")
        if (c.responseCode != 200) throw HttpError(c.responseCode)
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

/** Remembers answers so the same question is not sent twice. */
interface Cache {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/** Which book is this? The Royal Danish Library catalogue, then Open Library. */
class Catalogue(private val cache: Cache, private val get: (String) -> String = ::httpGet) {
    private val slots = Semaphore(4) // keep the load on the library low

    fun search(query: String, limit: Int = 50): List<Record> = cached("$limit|$query") {
        val xml = get("$LIBRARY?version=1.2&operation=searchRetrieve&recordSchema=marcxml&maximumRecords=$limit&query=${enc(query)}")
        if ("<diagnostic" in xml) return@cached emptyList() // refused, and asking again will not help
        parseMarc(xml)
    }

    fun openLibrary(query: String): List<Record> = cached("ol|$query") {
        val docs = JSONObject(get("$OPEN_LIBRARY?q=${enc(query)}&limit=10&fields=title,subtitle,author_name,first_publish_year")).getJSONArray("docs")
        (0 until docs.length()).map(docs::getJSONObject).mapNotNull { d ->
            val people = d.optJSONArray("author_name")?.strings().orEmpty()
            if (people.isEmpty() || !d.has("title")) return@mapNotNull null
            Record(d.getString("title"), d.text("subtitle"), people[0], people, d.optInt("first_publish_year").takeIf { it > 0 }?.toString())
        }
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
        private const val MARC = "http://www.loc.gov/MARC21/slim"
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun JSONObject.text(key: String) = if (isNull(key)) null else optString(key).ifEmpty { null }

        fun recordsFrom(json: String): List<Record> {
            val a = JSONArray(json)
            return (0 until a.length()).map(a::getJSONObject).map {
                Record(it.getString("title"), it.text("subtitle"), it.text("author"), it.getJSONArray("people").strings(), it.text("year"))
            }
        }

        fun toJson(records: List<Record>) = JSONArray(records.map {
            JSONObject().put("title", it.title).put("subtitle", it.subtitle).put("author", it.author)
                .put("people", JSONArray(it.people)).put("year", it.year)
        }).toString()

        fun parseMarc(xml: String): List<Record> {
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(xml.byteInputStream())
            fun Element.all(tag: String) = getElementsByTagNameNS(MARC, tag).let { n -> (0 until n.length).map { n.item(it) as Element } }
            val found = doc.getElementsByTagNameNS(MARC, "record")
            return (0 until found.length).mapNotNull { n ->
                val rec = found.item(n) as Element
                val leader = rec.all("leader").firstOrNull()?.textContent.orEmpty()
                // Leave out articles, recordings and manuscripts
                if (leader.length > 7 && (leader[6] != 'a' || leader[7] !in "ms")) return@mapNotNull null
                val fields = rec.all("datafield")
                fun subs(tag: String, code: String) = fields.filter { it.getAttribute("tag") == tag }.flatMap { f ->
                    f.all("subfield").filter { it.getAttribute("code") == code }.mapNotNull { clean(it.textContent) }
                }
                val title = subs("245", "a").firstOrNull() ?: return@mapNotNull null
                val people = (subs("100", "a") + subs("700", "a")).distinct()
                val credit = subs("245", "c")
                val year = Regex("\\d{4}").find((subs("260", "c") + subs("264", "c")).joinToString(" "))?.value
                Record(title, subs("245", "b").firstOrNull(), people.firstOrNull() ?: credit.firstOrNull(), people.ifEmpty { credit }, year)
            }
        }

        private fun clean(s: String?) = s.orEmpty().replace(Regex("\\s+"), " ").trim(' ', ':', '/', ';', ',', '.', '=').ifEmpty { null }
    }
}
