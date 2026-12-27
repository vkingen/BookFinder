package dk.magicfinder.core

import kotlin.math.round

/** Bogbasen asks for 10 seconds between requests and no use of its search page. Both are respected:
 * every request goes through [get], and searches are only opened by the user in a browser. */
object Bogbasen {
    const val BASE = "https://bogbasen.dk"
    private const val DELAY = 10_000L
    private var last = 0L

    @Synchronized
    fun get(path: String): String {
        val wait = last + DELAY - now()
        if (last != 0L && wait > 0) Thread.sleep(wait)
        try {
            return httpGet(BASE + path)
        } finally {
            last = now()
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    data class Page(val title: String?, val author: String?, val year: String?, val publisher: String?, val price: Int?)

    fun sitemaps(xml: String) = Regex("<loc>https?://[^/]+(/sitemap\\d+\\.xml)").findAll(xml).map { it.groupValues[1] }.toList()

    fun parseSitemap(xml: String) =
        Regex("showBook\\?id=(\\d+)-([^<]*)</loc>").findAll(xml).map { it.groupValues[1].toLong() to it.groupValues[2] }

    /** The main listing on a page. Other books are linked above it, so start at "Senest opdateret". */
    fun parsePage(source: String): Page {
        val none = Page(null, null, null, null, null)
        val text = source.replace(Regex("(?s)<(script|style).*?</\\1>"), "").replace(Regex("<[^>]+>"), "\n")
        val lines = unescape(text).split("\n").map { it.trim(' ', '\t', '\r', '\u00a0') }.filter { it.isNotEmpty() }
        val start = lines.indexOfFirst { it.startsWith("Senest opdateret") }
        if (start < 0) return none
        val block = lines.drop(start + 1).takeWhile { !it.startsWith("Senest opdateret") }
        if (block.isEmpty()) return none
        fun after(label: String) = block.dropLast(1).indexOfFirst { it.lowercase() == label }.takeIf { it >= 0 }?.let { block[it + 1] }
        val price = Regex("^([\\d.]+)(?:,\\d+)?\\s*kr").find(after("pris:").orEmpty())?.groupValues?.get(1)?.replace(".", "")
        return Page(block[0], after("af"), after("udgave fra")?.takeIf { Regex("\\d{4}").matches(it) }, after("på forlaget"), price?.toIntOrNull())
    }

    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "aelig" to "æ", "oslash" to "ø",
        "aring" to "å", "AElig" to "Æ", "Oslash" to "Ø", "Aring" to "Å", "eacute" to "é", "ouml" to "ö", "auml" to "ä", "uuml" to "ü",
        "ndash" to "–", "mdash" to "—", "hellip" to "…", "rsquo" to "’", "lsquo" to "‘", "rdquo" to "”", "ldquo" to "“", "raquo" to "»", "laquo" to "«",
    )

    /** Twice, because some listing titles are stored already escaped. */
    fun unescape(s: String) = unescapeOnce(unescapeOnce(s))

    private fun unescapeOnce(s: String) = Regex("&(#x?[0-9a-fA-F]+|\\w+);").replace(s) { m ->
        val e = m.groupValues[1]
        val code = if (e.startsWith("#x")) e.drop(2).toIntOrNull(16) else if (e.startsWith("#")) e.drop(1).toIntOrNull() else null
        if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else NAMED[e] ?: m.value
    }
}

/** "Kidde, Harald" and "Harald Kidde" both give kidde. */
fun surnames(people: List<String>): Set<String> = people.flatMap { person ->
    val name = person.replace(Regex("\\(.*?\\)|\\[.*?\\]"), "")
    val parts = slugify(name.substringBefore(',')).split("-")
    if (',' !in name && parts.size > 4) parts else listOf(parts.last()) // "photos by Per Kjærbye ..."
}.filter { it.length > 2 }.toSet()

/** Is the listing's author one of these people? First names alone never count. */
fun authorSeen(author: String?, people: List<String>): Boolean {
    if (author.isNullOrBlank()) return false
    val have = surnames(people)
    return author.replace(Regex("\\(.*?\\)"), "").split(Regex("\\s*(?:;|&| og |/|,)\\s*"))
        .map { slugify(it).substringAfterLast('-') }
        .any { s -> s.length > 2 && have.any { ratio(s, it) >= (if (s.length > 4) 85 else 100) } }
}

/** How well a listing's link text fits a title, 0..100. A listing may carry a subtitle. */
fun titleFit(title: String, listing: String): Double {
    val n = title.split("-").size
    val parts = listing.split("-")
    val whole = ratio(title, listing)
    return if (parts.size > n) maxOf(whole, ratio(title, parts.take(n).joinToString("-")) - 1) else whole
}

/** Listings to open for a title: newest first, one per distinct title before seconds, because a
 * common title such as "Storken" covers several different books. */
fun rankListings(title: String, found: List<Pair<Long, String>>, limit: Int): List<Pair<Long, String>> {
    val q = slugify(title)
    val best = found.groupBy({ it.second.replace(Regex("-+"), "-").trim('-') }, { it })
        .map { (slug, items) -> Triple(slug, titleFit(q, slug), items.sortedByDescending { it.first }) }
        .filter { it.second >= 88 }.sortedWith(compareBy({ -it.second }, { it.first.length })).take(8)
    return (0 until limit).flatMap { n -> best.mapNotNull { it.third.getOrNull(n) } }.take(limit)
}

fun median(prices: List<Int>): Int? {
    if (prices.isEmpty()) return null
    val s = prices.sorted()
    val m = s.size / 2
    return if (s.size % 2 == 1) s[m] else round((s[m - 1] + s[m]) / 2.0).toInt()
}
