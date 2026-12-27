package dk.magicfinder.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Point(val x: Double, val y: Double)

/** One line of text. [box] has four corners, the first edge along the reading direction. */
class Line(val text: String, val box: List<Point>, val alt: String = "") {
    val centre = Point(box.sumOf { it.x } / 4, box.sumOf { it.y } / 4)
    val axis: Point
    val length: Double
    val height: Double

    init {
        val e1 = Point(box[1].x - box[0].x, box[1].y - box[0].y)
        val e2 = Point(box[3].x - box[0].x, box[3].y - box[0].y)
        val a = hypot(e1.x, e1.y)
        val b = hypot(e2.x, e2.y)
        val long = if (a >= b) e1 else e2
        length = max(a, b)
        height = min(a, b)
        val n = if (length == 0.0) 1.0 else length
        axis = Point(long.x / n, long.y / n)
    }

    val vertical get() = abs(axis.y) > abs(axis.x)
}

fun distance(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

/** Position of b relative to a, along and across a's reading axis. */
private fun offsets(a: Line, b: Line): Pair<Double, Double> {
    val dx = b.centre.x - a.centre.x
    val dy = b.centre.y - a.centre.y
    return dx * a.axis.x + dy * a.axis.y to dx * a.axis.y - dy * a.axis.x
}

private fun sameRow(a: Line, b: Line): Boolean {
    if (a.vertical != b.vertical) return false
    val (along, across) = if (a.length >= b.length) offsets(a, b) else offsets(b, a)
    val big = max(a.height, b.height)
    return abs(across) < 0.6 * big && abs(along) - (a.length + b.length) / 2 < 9 * big
}

/** True for neighbouring parallel lines, such as a title split over two lines. */
fun stacked(a: Line, b: Line): Boolean {
    if (a.vertical != b.vertical) return false
    val (along, across) = if (a.length >= b.length) offsets(a, b) else offsets(b, a)
    val overlap = (a.length + b.length) / 2 - abs(along)
    return abs(across) < (if (a.vertical) 0.75 else 1.1) * (a.height + b.height) &&
        overlap > 0.4 * min(a.length, b.length) &&
        max(a.height, b.height) < 2.5 * min(a.height, b.height)
}

/** Lines that continue each other: one spine, or one line of a cover. */
fun rows(lines: List<Line>): List<List<Int>> {
    val parent = IntArray(lines.size) { it }
    fun root(start: Int): Int {
        var i = start
        while (parent[i] != i) i = parent[i]
        return i
    }
    for (i in lines.indices) for (j in 0 until i) if (sameRow(lines[i], lines[j])) parent[root(i)] = root(j)
    return lines.indices.groupBy { root(it) }.values.toList()
}

private val ISBN_LABEL = Regex("[I1l]SBN", RegexOption.IGNORE_CASE)
private val ISBN_DIGITS = Regex("(?:97[89][-–—. ]{0,3})?(?:\\d[-–—. ]{0,3}){9}[\\dXx]")

fun isbnOk(s: String) = when {
    Regex("97[89]\\d{10}").matches(s) -> s.mapIndexed { i, c -> (c - '0') * (if (i % 2 == 1) 3 else 1) }.sum() % 10 == 0
    Regex("\\d{9}[\\dX]").matches(s) -> s.mapIndexed { i, c -> (if (c == 'X') 10 else c - '0') * (10 - i) }.sum() % 11 == 0
    else -> false
}

/** Valid ISBNs in printed text or barcode contents. */
fun isbns(texts: List<String>): List<String> = texts.flatMap { raw ->
    val text = if (!ISBN_LABEL.containsMatchIn(raw)) raw else // digits misread as letters
        raw.replace(ISBN_LABEL, " ").replace('O', '0').replace('o', '0').replace('l', '1').replace('I', '1')
    ISBN_DIGITS.findAll(text).map { it.value.uppercase().filter { c -> c.isDigit() || c == 'X' } }.toList()
}.filter(::isbnOk).distinct()

/** Product barcodes that are not ISBNs: films, music, games. */
fun products(barcodes: List<String>) = barcodes.map { if (it.length == 12) "0$it" else it }
    .filter { b -> b.length == 13 && b.all(Char::isDigit) && !b.startsWith("978") && !b.startsWith("979") && !b.startsWith("2") &&
        b.mapIndexed { i, c -> (c - '0') * (if (i % 2 == 1) 3 else 1) }.sum() % 10 == 0 }.distinct()

private val MARKS = listOf(
    Kind.GAME to Regex("\\b(ps[1-5]|playstation|xbox|nintendo|wii|gamecube|pegi|game ?boy|sega|pc[ -](cd|dvd)(-?rom)?)\\b", RegexOption.IGNORE_CASE),
    Kind.FILM to Regex("\\b(dvd|blu-?ray|vhs|dolby digital|danske undertekster|widescreen)\\b", RegexOption.IGNORE_CASE),
    Kind.MUSIC to Regex("\\b(compact ?disc|digital audio|stereo|cd)\\b", RegexOption.IGNORE_CASE),
)

/** Guess from words printed on the case, such as "DVD" or "PEGI". Null when nothing tells. */
fun kindFrom(lines: List<Line>): Kind? = MARKS.firstOrNull { (_, mark) -> lines.any { mark.containsMatchIn(it.text) } }?.first

/** The biggest text on a case that is not itself such a word. */
fun biggestText(lines: List<Line>): String? = lines.filter { l -> content(l.text).isNotEmpty() && MARKS.none { it.second.containsMatchIn(l.text) } }.maxByOrNull { it.height }?.text
