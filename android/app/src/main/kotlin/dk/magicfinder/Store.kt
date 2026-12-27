package dk.magicfinder

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dk.magicfinder.core.Bogbasen
import dk.magicfinder.core.Cache
import dk.magicfinder.core.Record
import dk.magicfinder.core.median
import dk.magicfinder.core.rankListings
import dk.magicfinder.core.slugify
import dk.magicfinder.core.surnames
import dk.magicfinder.core.tokenSetRatio
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.util.zip.GZIPInputStream

/** One listing of a book on Bogbasen, already checked to be by the right author. */
data class Listing(val id: Long, val title: String, val author: String, val year: String?, val price: Int?) {
    val url get() = "${Bogbasen.BASE}/showBook?id=$id"
}

enum class Section { OVER, NO_PRICE, OTHER }

data class Book(
    val id: Long, val title: String, val author: String?, val people: List<String>, val sure: Boolean, val isbn: String?,
    val scannedAt: Long, val done: Boolean, val checked: Set<Long>, val notified: Boolean, val listings: List<Listing>,
) {
    /** Middle asking price. */
    val price: Int? = median(listings.mapNotNull { it.price })

    /** "Kidde, Harald" reads better as "Harald Kidde". */
    val authorName get() = author?.split(", ")?.takeIf { it.size == 2 }?.reversed()?.joinToString(" ") ?: author

    fun section(benchmark: Int) = when {
        price != null && price >= benchmark -> Section.OVER
        price == null && done -> Section.NO_PRICE
        else -> Section.OTHER
    }

    fun sameAs(r: Record) = surnames(people).let { mine ->
        val theirs = surnames(r.people)
        (mine.any { it in theirs } || mine.isEmpty() && theirs.isEmpty()) &&
            tokenSetRatio(slugify(title).replace('-', ' '), slugify(r.title).replace('-', ' ')) > 85
    }
}

/** Scanned books and remembered answers. */
class Store(context: Context) : Cache {
    private val db = object : SQLiteOpenHelper(context, "books.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE book(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, author TEXT, people TEXT NOT NULL, sure INTEGER NOT NULL, " +
                    "isbn TEXT, scanned INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, checked TEXT NOT NULL DEFAULT '', notified INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL("CREATE TABLE hit(book INTEGER NOT NULL, listing INTEGER NOT NULL, PRIMARY KEY(book, listing))")
            db.execSQL("CREATE TABLE page(id INTEGER PRIMARY KEY, title TEXT, author TEXT, year TEXT, price INTEGER, fetched INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE answer(query TEXT PRIMARY KEY, records TEXT NOT NULL, fetched INTEGER NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit
    }.writableDatabase

    private val state = MutableStateFlow(load())
    val books: StateFlow<List<Book>> = state

    private fun load(): List<Book> {
        val hits = db.rawQuery("SELECT h.book, p.id, p.title, p.author, p.year, p.price FROM hit h JOIN page p ON p.id = h.listing ORDER BY h.rowid", null)
            .list { getLong(0) to Listing(getLong(1), text(2).orEmpty(), text(3).orEmpty(), text(4), if (isNull(5)) null else getInt(5)) }
            .groupBy({ it.first }, { it.second })
        return db.rawQuery("SELECT id, title, author, people, sure, isbn, scanned, done, checked, notified FROM book ORDER BY scanned DESC, id DESC", null).list {
            val people = JSONArray(getString(3))
            Book(
                getLong(0), getString(1), text(2), (0 until people.length()).map(people::getString), getInt(4) == 1, text(5), getLong(6),
                getInt(7) == 1, getString(8).split(",").mapNotNull { it.toLongOrNull() }.toSet(), getInt(9) == 1, hits[getLong(0)].orEmpty(),
            )
        }
    }

    private fun refresh() { state.value = load() }

    /** Null when the book is already in the list. A sure find replaces a guess. */
    @Synchronized
    fun add(record: Record, sure: Boolean, isbn: String? = null): Book? {
        val old = state.value.firstOrNull { it.sameAs(record) || isbn != null && it.isbn == isbn }
        if (old != null) {
            if (sure && !old.sure) { update(old.id) { put("sure", 1) }; refresh() }
            return null
        }
        val id = db.insertOrThrow("book", null, ContentValues().apply {
            put("title", record.title)
            put("author", record.author)
            put("people", JSONArray(record.people).toString())
            put("sure", if (sure) 1 else 0)
            put("isbn", isbn)
            put("scanned", System.currentTimeMillis())
        })
        refresh()
        return book(id)
    }

    fun book(id: Long) = state.value.firstOrNull { it.id == id }

    @Synchronized
    fun remove(ids: Collection<Long>) {
        db.beginTransaction()
        try {
            for (id in ids) {
                db.delete("hit", "book=?", arrayOf("$id"))
                db.delete("book", "id=?", arrayOf("$id"))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refresh()
    }

    /** Next book to price: the least checked first, so every book gets one price before any gets a second. */
    fun nextPending() = state.value.filter { !it.done }.minWithOrNull(compareBy({ it.checked.size }, { -it.scannedAt }))
    fun pending() = state.value.count { !it.done }

    @Synchronized
    fun setDone(id: Long) { update(id) { put("done", 1) }; refresh() }

    @Synchronized
    fun setNotified(id: Long, on: Boolean) { update(id) { put("notified", if (on) 1 else 0) }; refresh() }

    @Synchronized
    fun setChecked(book: Long, listing: Long, isThisBook: Boolean) {
        val b = book(book) ?: return // removed meanwhile
        update(book) { put("checked", (b.checked + listing).joinToString(",")) }
        if (isThisBook) {
            db.insertWithOnConflict("hit", null, ContentValues().apply { put("book", book); put("listing", listing) }, SQLiteDatabase.CONFLICT_IGNORE)
        }
        refresh()
    }

    private fun update(id: Long, values: ContentValues.() -> Unit) = db.update("book", ContentValues().apply(values), "id=?", arrayOf("$id"))

    fun page(id: Long): Listing? = db.rawQuery("SELECT id, title, author, year, price FROM page WHERE id=? AND fetched>?", arrayOf("$id", "${ago(14)}"))
        .list { Listing(getLong(0), text(1).orEmpty(), text(2).orEmpty(), text(3), if (isNull(4)) null else getInt(4)) }.firstOrNull()

    fun savePage(id: Long, p: Bogbasen.Page): Listing {
        db.replaceOrThrow("page", null, ContentValues().apply {
            put("id", id); put("title", p.title); put("author", p.author); put("year", p.year); put("price", p.price); put("fetched", System.currentTimeMillis())
        })
        return Listing(id, p.title.orEmpty(), p.author.orEmpty(), p.year, p.price)
    }

    override fun get(key: String) = db.rawQuery("SELECT records FROM answer WHERE query=? AND fetched>?", arrayOf(key, "${ago(60)}")).list { getString(0) }.firstOrNull()

    override fun put(key: String, value: String) {
        db.replaceOrThrow("answer", null, ContentValues().apply { put("query", key); put("records", value); put("fetched", System.currentTimeMillis()) })
    }

    private fun ago(days: Int) = System.currentTimeMillis() - days * 86_400_000L
}

/** Bogbasen's published list of listings: number and title only. Searched on the phone. */
class ListingIndex(private val context: Context) {
    private val db = object : SQLiteOpenHelper(context, "listings.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }
        override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE VIRTUAL TABLE listing USING fts4(slug, tokenize=simple)") }
        override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit
    }
    private val prefs = context.getSharedPreferences("index", Context.MODE_PRIVATE)
    val ready = MutableStateFlow(prefs.getLong("made", 0) > 0)
    val ageDays get() = ((System.currentTimeMillis() / 1000 - prefs.getLong("made", 0)) / 86_400).toInt()

    /** Unpacks the copy inside the app the first time. */
    @Synchronized
    fun prepare() {
        if (ready.value) return
        context.assets.open("listings.gzip").use { raw ->
            GZIPInputStream(raw).bufferedReader().use { lines ->
                val made = lines.readLine().toLong()
                replace(made, lines.lineSequence().map { it.substringBefore(' ').toLong() to it.substringAfter(' ', "") })
            }
        }
    }

    fun replace(made: Long, rows: Sequence<Pair<Long, String>>) {
        val w = db.writableDatabase
        w.beginTransactionNonExclusive()
        try {
            w.execSQL("DELETE FROM listing")
            w.compileStatement("INSERT OR REPLACE INTO listing(docid, slug) VALUES(?, ?)").use { s ->
                for ((id, slug) in rows) {
                    s.bindLong(1, id)
                    s.bindString(2, slug)
                    s.executeInsert()
                }
            }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        prefs.edit().putLong("made", made).apply()
        ready.value = true
    }

    fun search(title: String, limit: Int): List<Pair<Long, String>> {
        val tokens = slugify(title).split("-").filter { it.length > 1 }.distinct().sortedByDescending { it.length }.take(2)
        if (tokens.isEmpty()) return emptyList()
        fun match(q: String) = db.readableDatabase.rawQuery("SELECT docid, slug FROM listing WHERE listing MATCH ?", arrayOf(q)).list { getLong(0) to getString(1) }
        return rankListings(title, match(tokens.joinToString(" ")), limit)
            .ifEmpty { rankListings(title, match(tokens[0]), limit) } // the other word may be spelled differently
    }
}

private fun Cursor.text(i: Int): String? = getString(i)
private fun <T> Cursor.list(row: Cursor.() -> T): List<T> = use { buildList { while (moveToNext()) add(row()) } }
