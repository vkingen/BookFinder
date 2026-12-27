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

data class Found(val record: Record, val sure: Boolean, val lines: Set<Int>, val titleLines: Set<Int>, val score: Double)

/** Works out which books the lines of text belong to. A catalogue record only counts when its title is
 * really there, and its author too (or the title is distinctive enough to belong to one author only). */
class Identifier(private val catalogue: Catalogue, private val spelling: Spelling) {
    class Result(val books: List<Found>, val healthy: Boolean)

    private class Verdict(
        val author: Boolean, val chars: Int, val fit: Double, val cover: Double, val extra: Int,
        val titleLines: Set<Int>, val lines: Set<Int>,
    )

    private class Hit(val record: Record, val sure: Boolean, val titleLines: Set<Int>, val lines: Set<Int>, val score: Double)
    private class Job(val query: String, val scope: Set<Int>, val limit: Int = 25)

    /**
     * [skip]: lines already explained by a known book. They are not looked up again.
     * [only]: lines to look up now. The others still count as text beside them.
     * [known]: books scanned earlier, recognised without asking anyone.
     * [onFound]: called with sure finds as soon as they are known, before the slower lookups.
     */
    fun identify(
        lines: List<Line>, skip: Set<Int> = emptySet(), only: Set<Int> = lines.indices.toSet(),
        known: List<Record> = emptyList(), onFound: (List<Found>) -> Unit = {},
    ): Result {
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
        fun weigh(records: List<Record>, scope: Set<Int>): List<Hit> {
            val idx = scope.sorted()
            val have = textOf(idx.map { "${lines[it].text} ${lines[it].alt}" })
            val judged = records.mapNotNull { r -> judge(r, have)?.let { r to it } }
            var good = judged.filter { it.second.author }
            if (good.isEmpty()) {
                // Without a visible author the title must be distinctive and have only one author
                good = judged.filter { (_, v) -> !v.titleLines.all { idx[it] in small } && v.cover > 0.95 && (v.chars >= 12 || v.chars >= 8 && v.extra >= 10) }
                val best = good.maxOfOrNull { it.second.chars } ?: 0
                good = good.filter { it.second.chars == best && it.first.people.isNotEmpty() }
                if (good.map { slugify(it.first.people[0]).substringBefore('-') }.toSet().size != 1) return emptyList()
            }
            return good.map { (r, v) ->
                val title = v.titleLines.map { idx[it] }.toSet()
                val used = v.lines.map { idx[it] }.toSet()
                val score = v.fit * v.cover + (if (v.author) 8 else 0) + v.extra / 4.0 - 10 * apart(title, used - title)
                Hit(r, v.author, title, used, score)
            }
        }

        fun run(jobs: List<Job>, source: (Job) -> List<Record> = { catalogue.search(it.query, it.limit) }): List<Hit> {
            // Duplicates keep the first position but the last scope
            val unique = LinkedHashMap<String, Job>().apply { jobs.forEach { put(it.query, it) } }.values.toList()
            val answers = pool.invokeAll(unique.map { Callable { runCatching { source(it) } } }).map { it.get() }
            if (answers.any { it.isFailure }) healthy = false
            return unique.zip(answers).flatMap { (job, answer) -> weigh(answer.getOrDefault(emptyList()), job.scope) }
        }

        var found = emptyList<Hit>()
        fun publish(b: Hit) = Found(b.record, b.sure, b.lines, b.titleLines, b.score)

        // "Stephen Hawking" on a spine is usually its author, not a book about Hawking
        fun books(): List<Hit> {
            val names = found.filter { it.sure }.flatMap { it.record.people }.flatMap(::words).map(::slugify).toSet()
            return settle(found.filterNot { b -> words(b.record.title).all { slugify(it) in names } })
        }
        fun explained() = books().filter { it.sure }.flatMap { it.lines }.toSet() + skip

        // Books scanned before need no lookup
        val all = textOf(lines.map { it.text }).map { it.first }.distinct()
        val maybe = known.filter { r -> words(r.title).map(::slugify).maxByOrNull { it.length }?.let { w -> all.any { alike(w, it) } } == true }
        if (maybe.isNotEmpty()) {
            found = lines.indices.filter { it !in skip }.flatMap { weigh(maybe, around[it]) }.filter { it.sure }
            books().takeIf { it.isNotEmpty() }?.let { b -> onFound(b.map(::publish)) }
        }

        /** Names printed near line i: same row first, then in turns the biggest and the closest text. */
        fun namesBeside(i: Int, not: List<String>): List<String> {
            val large = if (lines[i].vertical) emptyList() else big[i].take(4)
            val close = (around[i] - i).filter { !noise[it] }.sorted().sortedBy { distance(lines[it].centre, lines[i].centre) }
            val prominent = large.filter { it in close }
            val turns = (0 until max(prominent.size, close.size)).flatMap { listOfNotNull(prominent.getOrNull(it), close.getOrNull(it)) }
            return (close.filter { it in rowOf.getValue(i) } + turns).distinct()
                .flatMap { contents[it].takeLast(2) }.filter { x -> !x.all(Char::isDigit) && x !in not }.distinct().take(10)
        }

        fun lookUp(i: Int): List<Job> = listOf(lines[i].text, lines[i].alt).distinct().filter { it.isNotEmpty() && !isNoise(it) }.flatMap { text ->
            val w = content(text)
            if (w.isEmpty()) return@flatMap emptyList()
            val names = namesBeside(i, w)
            listOfNotNull(
                // The line is the title and a name nearby is the author
                if (w.size <= 3 && names.isNotEmpty()) Job(titleAuthor(w, names), around[i]) else null,
                // Title and author on the same line
                if (w.size == 2) Job(either(w[0], w[1]), around[i], 15) else null,
                if (w.size >= 3) Job(any(w), around[i], 15) else null,
                // The line is a distinctive title
                if (w.sumOf { it.length } >= 10) Job(title(w), around[i]) else null,
            )
        }

        // First the text most likely to be a title or author, then small print
        var left = only - explained()
        found = found + run(left.filter { it !in small }.flatMap(::lookUp))
        books().filter { it.sure }.takeIf { it.isNotEmpty() }?.let { b -> onFound(b.map(::publish)) }

        // Second try for lines still unexplained: two or three stacked lines, and tolerance for a misread word
        left = only - explained()
        val done = explained()
        found = found + run(left.filter { it in small }.flatMap(::lookUp) + left.filter { !noise[it] }.flatMap { i ->
            val w = contents[i]
            val groups = near[i].map { setOf(i, it) } + near[i].flatMap { j -> near[j].filter { it != i }.map { setOf(i, j, it) } }
            val stacks = groups.distinct().filter { g -> g.none { it in done } }.map { g -> g.sorted().flatMap { contents[it] } }.filter { it.size in 2..8 }
            listOfNotNull(
                // Everything by this author: finds the book even when its title is badly misread
                listOf(w, content(lines[i].alt)).firstOrNull { it.size in 2..3 }?.let { name -> Job(query(pick(name, 2).map { listOf("alma.creator=\"$it\"") } + listOf(BOOK)), around[i], 50) },
                if (w.size >= 3) Job(oneOf(pick(w, 3).map { skipped -> any(w.filter { it != skipped }, 3, 1) }), around[i], 15) else null,
            ) + stacks.map { title(it, 2) }.distinct().chunked(6).map { Job(oneOf(it), around[i], 40) }
        })
        books().filter { it.sure }.takeIf { it.isNotEmpty() }?.let { b -> onFound(b.map(::publish)) }

        // Open Library covers foreign books that the Danish catalogue lacks. It is slower, so only prominent text
        left = only - explained() - small
        found = found + run(
            left.sortedByDescending { lines[it].height }.filter { contents[it].isNotEmpty() && !noise[it] }.flatMap { i ->
                val row = rowOf.getValue(i).flatMap { contents[it] }
                listOf(content(lines[i].alt), contents[i], row).filter { it.size in 2..8 }.distinct().map { Job(it.joinToString(" "), around[i]) }
            }.distinctBy { it.query }.take(12),
        ) { catalogue.openLibrary(it.query) }
        return Result(books().map(::publish), healthy)
    }

    // ---- queries. The catalogue mishandles brackets, so each combination is spelled out.

    private fun query(groups: List<List<String>>, most: Int = 4): String {
        var combos = listOf(0 to emptyList<String>())
        for (g in groups) combos = combos.flatMap { (n, terms) -> g.mapIndexed { k, t -> n + k to terms + t } }
        return oneOf(combos.sortedBy { it.first }.take(most).map { it.second.joinToString(" and ") })
    }

    private fun oneOf(queries: List<String>) = queries.distinct().joinToString(" or ")

    private fun field(name: String, ws: List<String>) = ws.map { w -> spelling.of(w).map { "alma.$name=\"$it\"" } }

    /** The longest words are the most telling and the fewest are needed: each may be misread. */
    private fun pick(ws: List<String>, n: Int) = ws.distinct().sortedByDescending { it.length }.take(n)
    private fun title(ws: List<String>, most: Int = 4) = query(field("title", pick(ws, 3)) + listOf(BOOK), most)

    /** Many possible authors in one question: it takes the catalogue no longer than asking about one. */
    private fun titleAuthor(ws: List<String>, names: List<String>) =
        query(field("title", pick(ws, 3)) + listOf(names.map { "alma.creator=\"$it\"" }, BOOK), 16)

    private fun either(a: String, b: String) = oneOf(listOf(titleAuthor(listOf(a), listOf(b)), titleAuthor(listOf(b), listOf(a))))
    private fun any(ws: List<String>, n: Int = 4, most: Int = 4) = query(field("all_for_ui", pick(ws, n)) + listOf(BOOK), most)

    // ---- how well does a record explain the text?

    private fun alike(a: String, b: String) = if (a.length < 4 || b.length < 4) a == b else
        ratio(a, b) >= (if (min(a.length, b.length) > 5) 80 else if (a[0] == b[0]) 75 else 88)

    /** Every word and the line it is on. */
    private fun textOf(lines: List<String>) =
        lines.flatMapIndexed { n, t -> words(t).map { slugify(it).replace("-", "") to n } }.filter { it.first.isNotEmpty() }

    private fun judge(rec: Record, have: List<Pair<String, Int>>): Verdict? {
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
        val pool = Executors.newFixedThreadPool(10) { Thread(it).apply { isDaemon = true } }
    }
}
