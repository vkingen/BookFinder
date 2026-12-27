package dk.magicfinder.core

import java.text.Normalizer
import java.util.Locale

private val MARKS = Regex("[^\\x00-\\x7F]")
private val GAPS = Regex("[^a-z0-9]+")
private val WORD = Regex("[\\p{L}\\p{N}]+")

fun ascii(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKD).replace(MARKS, "")

/** Same style as Bogbasen's own links: ae for æ, o for ø, a for å. */
fun slugify(text: String): String {
    val t = text.lowercase(Locale.ROOT).replace("æ", "ae").replace("ø", "o").replace("å", "a").replace("ß", "ss")
    return ascii(t).replace(GAPS, "-").trim('-')
}

fun words(text: String): List<String> = WORD.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()

/** 0..100, by the longest common subsequence. Equal to rapidfuzz's fuzz.ratio. */
fun ratio(a: String, b: String): Double {
    if (a.isEmpty() && b.isEmpty()) return 100.0
    val row = IntArray(b.length + 1)
    for (x in a) {
        var diagonal = 0
        for (j in b.indices) {
            val above = row[j + 1]
            row[j + 1] = if (x == b[j]) diagonal + 1 else maxOf(above, row[j])
            diagonal = above
        }
    }
    return 200.0 * row[b.length] / (a.length + b.length)
}

/** Equal to rapidfuzz's fuzz.token_set_ratio: 100 when one title's words are all in the other. */
fun tokenSetRatio(a: String, b: String): Double {
    val x = a.split(' ').filter { it.isNotEmpty() }.toSortedSet()
    val y = b.split(' ').filter { it.isNotEmpty() }.toSortedSet()
    if (x.isEmpty() || y.isEmpty()) return 0.0
    val both = x.intersect(y).joinToString(" ")
    val onlyX = (x - y).joinToString(" ")
    val onlyY = (y - x).joinToString(" ")
    if (both.isNotEmpty() && (onlyX.isEmpty() || onlyY.isEmpty())) return 100.0
    val withX = "$both $onlyX".trim()
    val withY = "$both $onlyY".trim()
    val whole = ratio(withX, withY)
    return if (both.isEmpty()) whole else maxOf(whole, ratio(both, withX), ratio(both, withY))
}
