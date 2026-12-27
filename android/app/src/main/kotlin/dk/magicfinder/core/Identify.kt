package dk.magicfinder.core

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

private val STOP = """og i en et den det de der som af til fra for med om paa pa at er var ikke the a an of and in to on by
for with from und der die das udgave edition oplag bind forlag red redaktion roman noveller krimi""".split(Regex("\\s+")).toSet()

private val PUBLISHERS = """gyldendal gyldendals gyldendals-bogklub gyldendals-bogklubber politiken politikens-forlag
lindhardt-og-ringhof rosinante people-s-press peoples-press gad gads-forlag borgen forum munksgaard tiderne-skifter samleren
aschehoug hans-reitzel hans-reitzels-forlag cicero modtryk klim turbine carlsen samlerens-bogklub roman krimi noveller digte
bogklubben lademann fremad hoest-soen host-son jp-politikens-hus bind del""".split(Regex("\\s+")).toSet()

/** Printed on covers, but never the book: review sources and prizes. */
private val PRESS = """kristeligt-dagblad politiken berlingske jyllands-posten information weekendavisen boersen borsen
ekstra-bladet femina alt-for-damerne euroman litteratursiden fyens-stiftstidende nordjyske the-guardian
the-new-york-times new-york-times the-times sunday-times washington-post dagens-nyheter svenska-dagbladet
vinder-af-de-gyldne-laurbaer de-gyldne-laurbaer international-bestseller bestseller""".split(Regex("\\s+"))

private val NOISE = (PRESS + PUBLISHERS).filter { it.length > 4 }

fun isNoise(text: String): Boolean = slugify(text).let { slug -> NOISE.any { ratio(slug, it) >= 85 } }

fun content(text: String) = words(text).filter { w -> w.length > 2 && slugify(w).let { it !in STOP && it !in PUBLISHERS } }

/** Restores Danish letters that text recognition drops: SPORGSMAL for SPØRGSMÅL. */
class Spelling(lists: String) {
    private val danish = HashMap<String, MutableList<String>>()
    private val common: Set<String>
    private val known: Set<String>

    init {
        val (da, co, kn) = lists.split("\n")
        for (word in da.split(" ")) { // most frequent first
            val base = word.replace("ø", "o").replace("å", "a")
            for (swap in listOf("a", "e", "ae")) danish.getOrPut(base.replace("æ", swap)) { mutableListOf() }.add(word)
        }
        common = co.split(" ").toHashSet()
        known = kn.split(" ").toHashSet()
    }

    /** Most likely spelling first, three at most. */
    fun of(word: String): List<String> {
        if (word.any { it in "øæå" }) return listOf(word)
        val plain = ascii(word)
        var options = danish[plain].orEmpty().take(2)
        if (word.any { it in "äàâáö" }) options = options + word.map { if (it in "äàâá") 'å' else if (it == 'ö') 'ø' else it }.joinToString("")
        if (options.isEmpty() && 'o' in plain && plain !in known) {
            options = listOf(plain) + plain.indices.filter { plain[it] == 'o' }.take(2).map { plain.replaceRange(it, it + 1, "ø") }
        }
        // A normal word as it stands (MAND) goes first, the restored one (MÆND) second
        return (if (plain in common) listOf(plain) + options else options + plain).distinct().take(3)
    }
}

data class Found(val record: Record, val sure: Boolean, val lines: Set<Int>, val titleLines: Set<Int>)

/** Works out which books the lines of text belong to. A catalogue record only counts when its title is
 * really there, and its author too (or the title is distinctive enough to belong to one author only). */
class Identifier(private val catalogue: Catalogue, private val spelling: Spelling) {
    class Result(val books: List<Found>, val healthy: Boolean)

    private class Verdict(
        val author: Boolean, val chars: Int, val fit: Double, val cover: Double, val extra: Int,
        val titleLines: Set<Int>, val lines: Set<Int>,
    )

    private class Hit(val record: Record, val sure: Boolean, val titleLines: Set<Int>, val lines: Set<Int>, val score: Double)
    private class Job(val query: String, val scope: Set<Int>)

    /** [skip]: lines already explained by a known book. They are not looked up again. */
    fun identify(lines: List<Line>, skip: Set<Int> = emptySet()): Result {
        val rowList = rows(lines)
        val rowOf = HashMap<Int, List<Int>>().apply { rowList.forEach { r -> r.forEach { put(it, r) } } }
        val near = lines.indices.map { i -> lines.indices.filter { it != i && stacked(lines[i], lines[it]) } }
        val contents = lines.map { content(it.text) }
        val noise = lines.map { isNoise(it.text) }
        val big = lines.indices.map { prominent(lines, it) }
        val small = lines.indices.filter { i -> !lines[i].vertical && big[i].isNotEmpty() && lines[i].height < 0.35 * lines[big[i][0]].height }.toSet()

        fun surround(i: Int): Set<Int> {
            val around = LinkedHashSet(rowOf.getValue(i) + near[i])
            fun spread() = around.addAll(around.toList().flatMap { near[it] })
            if (lines[i].vertical) return around.also { spread() }
            repeat(3) { spread() } // a cover is a stack of lines
            // Small author names sit away from big titles. The catalogue decides who belongs to what.
            around.addAll(lines.indices.filter { it !in around && !lines[it].vertical && contents[it].isNotEmpty() }
                .sortedBy { distance(lines[it].centre, lines[i].centre) }.take(4))
            around.addAll(big[i].filter { contents[it].isNotEmpty() && !noise[it] }.take(6))
            return around
        }
        val around = lines.indices.map(::surround)
        val span = lines.flatMap { it.box }.maxOfOrNull { max(it.x, it.y) }?.takeIf { it > 0 } ?: 1.0

        /** An author close to the title beats the same name further away. 0 to about 1. */
        fun apart(title: Set<Int>, author: Set<Int>) =
            title.flatMap { a -> author.map { distance(lines[a].centre, lines[it].centre) / span } }.minOrNull() ?: 0.0

        /** Best first. One book per piece of text, one entry per book. */
        fun settle(found: List<Hit>): List<Hit> {
            val taken = HashSet(skip)
            val seen = mutableListOf<Pair<String, Set<String>>>()
            return found.sortedByDescending { it.score }.filter { b ->
                val title = slugify(b.record.title).replace('-', ' ')
                val people = surnames(b.record.people)
                if (b.titleLines.any { it in taken } || seen.any { (t, p) -> p.any { it in people } && tokenSetRatio(t, title) > 85 }) return@filter false
                taken += b.lines
                seen += title to people
                true
            }
        }

        var healthy = true
        fun run(jobs: List<Job>, source: (String) -> List<Record>): List<Hit> {
            // Later duplicates keep the first position but the last scope
            val unique = LinkedHashMap<String, Job>().apply { jobs.forEach { put(it.query, it) } }.values.toList()
            val answers = pool.invokeAll(unique.map { Callable { runCatching { source(it.query) } } }).map { it.get() }
            if (answers.any { it.isFailure }) healthy = false
            return unique.zip(answers).flatMap { (job, answer) ->
                val idx = job.scope.sorted()
                val texts = idx.map { "${lines[it].text} ${lines[it].alt}" }
                val judged = answer.getOrDefault(emptyList()).mapNotNull { r -> judge(r, texts)?.let { r to it } }
                var good = judged.filter { it.second.author }
                if (good.isEmpty()) {
                    // Without a visible author the title must be distinctive and have only one author
                    good = judged.filter { (_, v) -> !v.titleLines.all { idx[it] in small } && v.cover > 0.95 && (v.chars >= 12 || v.chars >= 8 && v.extra >= 10) }
                    val best = good.maxOfOrNull { it.second.chars } ?: 0
                    good = good.filter { it.second.chars == best && it.first.people.isNotEmpty() }
                    if (good.map { slugify(it.first.people[0]).substringBefore('-') }.toSet().size != 1) return@flatMap emptyList()
                }
                good.map { (r, v) ->
                    val title = v.titleLines.map { idx[it] }.toSet()
                    val used = v.lines.map { idx[it] }.toSet()
                    val score = v.fit * v.cover + (if (v.author) 8 else 0) + v.extra / 4.0 - 10 * apart(title, used - title)
                    Hit(r, v.author, title, used, score)
                }
            }
        }

        val library: (String) -> List<Record> = { catalogue.search(it) }
        val readings = lines.indices.flatMap { i -> listOf(lines[i].text, lines[i].alt).distinct().filter { it.isNotEmpty() }.map { i to it } }
            .filter { it.first !in skip }

        val first = mutableListOf<Job>()
        for ((i, text) in readings) {
            val w = content(text)
            if (w.isEmpty() || isNoise(text)) continue
            if (w.size >= 2) first += Job(any(w), around[i]) else if (w[0].length >= 10) first += Job(title(w), around[i])
            if (w.size >= 2 && w.sumOf { it.length } >= 10) first += Job(title(w), around[i])
            if (w.size <= 2) { // too common on its own, so ask for it together with each nearby name
                val large = if (lines[i].vertical) emptyList() else big[i].take(4)
                val close = (around[i] - i).filter { !noise[it] }.sorted().sortedBy { distance(lines[it].centre, lines[i].centre) }
                val prominent = large.filter { it in close }
                // Same row first, then take turns between the biggest and the closest lines
                val turns = (0 until max(prominent.size, close.size)).flatMap { listOfNotNull(prominent.getOrNull(it), close.getOrNull(it)) }
                val others = (close.filter { it in rowOf.getValue(i) } + turns).distinct()
                    .flatMap { contents[it].takeLast(2) }.filter { x -> !x.all(Char::isDigit) && x !in w }
                others.distinct().take(8).forEach { first += Job(titleAuthor(w, it), around[i]) }
            }
        }
        var found = run(first, library)
        fun known() = settle(found).filter { it.sure }.flatMap { it.lines }.toSet() + skip

        // Second try for lines still unexplained: two or three stacked lines, and tolerance for a misread word
        val second = mutableListOf<Job>()
        var done = known()
        for (i in lines.indices) {
            if (i in done || noise[i]) continue
            val w = contents[i]
            if (w.size >= 3) for (skipped in pick(w, 3)) second += Job(any(w.filter { it != skipped }, 3), around[i])
            val groups = near[i].map { setOf(i, it) } + near[i].flatMap { j -> near[j].filter { it != i }.map { setOf(i, j, it) } }
            for (g in groups) {
                val gw = g.sorted().flatMap { contents[it] }
                if (gw.size in 2..8 && g.none { it in done }) second += Job(title(gw), around[i])
            }
        }
        found = found + run(second, library)

        // Open Library covers foreign books that the Danish catalogue lacks
        val third = mutableListOf<Job>()
        done = known()
        for ((i, text) in readings) {
            val w = content(text)
            if (i in done || w.isEmpty() || isNoise(text)) continue
            val row = rowOf.getValue(i).flatMap { contents[it] }
            if (w.size >= 2) third += Job(w.take(7).joinToString(" "), around[i])
            if (row.size in 2..8) third += Job(row.joinToString(" "), around[i])
        }
        found = found + run(third.take(24), catalogue::openLibrary)

        // "Stephen Hawking" on a spine is usually its author, not a book about Hawking
        val names = found.filter { it.sure }.flatMap { it.record.people }.flatMap(::words).map(::slugify).toSet()
        found = found.filterNot { b -> words(b.record.title).all { slugify(it) in names } }
        return Result(settle(found).map { Found(it.record, it.sure, it.lines, it.titleLines) }, healthy)
    }

    // ---- queries. The catalogue mishandles brackets, so each combination is spelled out.

    private fun query(groups: List<List<String>>): String {
        var combos = listOf(0 to emptyList<String>())
        for (g in groups) combos = combos.flatMap { (n, terms) -> g.mapIndexed { k, t -> n + k to terms + t } }
        return combos.sortedBy { it.first }.take(6).joinToString(" or ") { it.second.joinToString(" and ") }
    }

    private fun field(name: String, ws: List<String>) = ws.map { w -> spelling.of(w).map { "alma.$name=\"$it\"" } }

    /** The longest words are the most telling and the fewest are needed: each may be misread. */
    private fun pick(ws: List<String>, n: Int) = ws.distinct().sortedByDescending { it.length }.take(n)
    private fun title(ws: List<String>) = query(field("title", pick(ws, 3)) + listOf(BOOK))
    private fun titleAuthor(ws: List<String>, name: String) = query(field("title", pick(ws, 3)) + listOf(listOf("alma.creator=\"$name\""), BOOK))
    private fun any(ws: List<String>, n: Int = 4) = query(field("all_for_ui", pick(ws, n)) + listOf(BOOK))

    // ---- how well does a record explain the text?

    private fun alike(a: String, b: String) = if (a.length < 4 || b.length < 4) a == b else
        ratio(a, b) >= (if (min(a.length, b.length) > 5) 80 else if (a[0] == b[0]) 75 else 88)

    private fun judge(rec: Record, lines: List<String>): Verdict? {
        val have = lines.flatMapIndexed { n, t -> words(t).map { slugify(it).replace("-", "") to n } }.filter { it.first.isNotEmpty() }
        val authorHits = HashSet<Int>()
        var seenAuthor = false
        for (person in rec.people) {
            val name = words(person.replace(Regex("\\(.*?\\)|\\d+"), "")).filter { it.length > 1 }.map(::slugify)
            if (name.isEmpty()) continue
            val last = if (',' in person) name.first() else name.last()
            if (last.length > 2 && have.any { alike(last, it.first) }) {
                seenAuthor = true
                authorHits += have.indices.filter { k -> name.any { it.length > 2 && alike(it, have[k].first) } }
            }
        }
        // Main title only: spines seldom carry the subtitle
        val main = rec.title.split(MAIN_TITLE, 2)[0].ifEmpty { rec.title }
        val parts = words(main).map(::slugify).filter { it.isNotEmpty() }
        val need = parts.filter { it !in STOP }.ifEmpty { parts }
        if (need.isEmpty()) return null
        val used = HashSet<Int>()
        var got = 0
        var lead = 0
        var fit = 0.0
        var unbroken = true
        val joined = have.joinToString("") { it.first }
        for (p in need) {
            val k = have.indices.firstOrNull { it !in authorHits && it !in used && alike(p, have[it].first) }
            if (k != null) {
                used += k
                got += p.length
                if (unbroken) lead += p.length
                fit += min(p.length, have[k].first.length) * ratio(p, have[k].first) / 100 // so Prins beats the Finnish Prinssi
            } else if (p.length > 7 && p in joined) { // ERHVERVS / JURA over two lines
                fit += p.length
                got += p.length
                used += have.indices.filter { have[it].first.length > 3 && have[it].first in p }
            } else {
                unbroken = false
            }
        }
        val cover = got.toDouble() / need.sumOf { it.length }
        // With the author there, part of the title is enough: spines shorten long titles, and
        // "Huckleberry Finn" is "The Adventures of Huckleberry Finn"
        val partial = seenAuthor && got >= 10 && used.size >= 2 && (lead == got || cover >= 0.55)
        if (used.isEmpty() || got < 4 || !(cover >= 0.8 || partial)) return null
        val extra = words(rec.subtitle.orEmpty()).map(::slugify).filter { p -> p.length > 3 && have.any { alike(p, it.first) } }.sumOf { it.length }
        return Verdict(seenAuthor, got, fit, cover, extra, used.map { have[it].second }.toSet(), (used + authorHits).map { have[it].second }.toSet())
    }

    /** Lines on the same cover judging by size, largest first. The title and author are set in big
     * letters and may be at opposite ends of the cover. */
    private fun prominent(lines: List<Line>, i: Int) = lines.indices.filter { j ->
        j != i && !lines[j].vertical && lines[j].height >= 0.35 * lines[i].height &&
            distance(lines[i].centre, lines[j].centre) <= 9 * max(lines[i].height, lines[j].height)
    }.sortedByDescending { lines[it].height }

    private companion object {
        val BOOK = listOf("alma.mms_material_type=\"BK\"")
        val MAIN_TITLE = Regex("\\s[:=–-]\\s|[.:;]\\s|\\s*[\\[(/]")
        val pool = Executors.newFixedThreadPool(4) { Thread(it).apply { isDaemon = true } }
    }
}
