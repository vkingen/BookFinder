package dk.magicfinder

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dk.magicfinder.core.Bogbasen
import dk.magicfinder.core.Cache
import dk.magicfinder.core.Kind
import dk.magicfinder.core.Record
import dk.magicfinder.core.median
import dk.magicfinder.core.rankListings
import dk.magicfinder.core.ratio
import dk.magicfinder.core.slugify
import dk.magicfinder.core.surnames
import dk.magicfinder.core.tokenSetRatio
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.io.File
import java.util.zip.GZIPInputStream

/** One listing of a book on Bogbasen, already checked to be by the right author. */
data class Listing(val id: Long, val title: String, val author: String, val year: String?, val price: Int?) {
    val url get() = "${Bogbasen.BASE}/showBook?id=$id"
}

enum class Section { OVER, NO_PRICE, OTHER }

data class Book(
    val id: Long, val title: String, val author: String?, val people: List<String>, val sure: Boolean, val isbn: String?,
    val scannedAt: Long, val done: Boolean, val checked: Set<Long>, val notified: Boolean, val listings: List<Listing>,
    val evidence: Evidence = Evidence(), val hidden: Boolean = false, val kind: Kind = Kind.BOOK,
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

    fun sameAs(r: Record) = kind == r.kind && surnames(people).let { mine ->
        val theirs = surnames(r.people)
        (mine.any { it in theirs } || mine.isEmpty() && theirs.isEmpty()) &&
            tokenSetRatio(slugify(title).replace('-', ' '), slugify(r.title).replace('-', ' ')) > 85
    }
}

/** The text a book was recognised by. Tells whether two finds are the same physical book. */
data class Evidence(val title: Set<String> = emptySet(), val other: Set<String> = emptySet(), val score: Double = 0.0) {
    private fun Set<String>.like(b: Set<String>) = isNotEmpty() && all { x -> b.any { x == it || minOf(x.length, it.length) > 4 && ratio(x, it) >= 85 } }
    fun sameTitleText(o: Evidence) = title.like(o.title) || o.title.like(title)

    /** What this find took for a title is the author's name on the other one. */
    fun mistookNameFor(o: Evidence) = title.like(o.other) && !title.like(o.title)
}

/** A picture taken in the scanner. [note] is the text read on it when no item was recognised. */
data class Photo(val id: Long, val path: String, val takenAt: Long, val state: State, val note: String, val kind: Kind?) {
    enum class State { WAITING, UNSORTED }
}

/** [again]: this book was scanned before. */
data class Added(val book: Book, val again: Boolean)

/** Scanned books and remembered answers. */
class Store(context: Context) : Cache {
    private val db = object : SQLiteOpenHelper(context, "books.db", null, 3) {
        override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE book(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, author TEXT, people TEXT NOT NULL, sure INTEGER NOT NULL, " +
                    "isbn TEXT, scanned INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, checked TEXT NOT NULL DEFAULT '', notified INTEGER NOT NULL DEFAULT 0)",
            )
            addMemory(db)
            addPhotos(db)
            db.execSQL("CREATE TABLE hit(book INTEGER NOT NULL, listing INTEGER NOT NULL, PRIMARY KEY(book, listing))")
            db.execSQL("CREATE TABLE page(id INTEGER PRIMARY KEY, title TEXT, author TEXT, year TEXT, price INTEGER, fetched INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE answer(query TEXT PRIMARY KEY, records TEXT NOT NULL, fetched INTEGER NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
            if (from < 2) addMemory(db)
            if (from < 3) addPhotos(db)
        }
        private fun addPhotos(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE book ADD COLUMN kind TEXT NOT NULL DEFAULT 'BOOK'")
            db.execSQL("CREATE TABLE photo(id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL, taken INTEGER NOT NULL, state TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', kind TEXT)")
        }
        private fun addMemory(db: SQLiteDatabase) = listOf("titletext TEXT NOT NULL DEFAULT ''", "othertext TEXT NOT NULL DEFAULT ''", "score REAL NOT NULL DEFAULT 0", "hidden INTEGER NOT NULL DEFAULT 0")
            .forEach { db.execSQL("ALTER TABLE book ADD COLUMN $it") }
    }.writableDatabase

    /** Every book ever scanned, also those removed from the list. */
    @Volatile private var memory = load()
    private val state = MutableStateFlow(memory.filter { !it.hidden })
    val books: StateFlow<List<Book>> = state

    /** For recognising books scanned before without a lookup. */
    val known get() = memory.filter { it.kind == Kind.BOOK }.map { Record(it.title, null, it.author, it.people, null) }

    private fun load(): List<Book> {
        val hits = db.rawQuery("SELECT h.book, p.id, p.title, p.author, p.year, p.price FROM hit h JOIN page p ON p.id = h.listing ORDER BY h.rowid", null)
            .list { getLong(0) to Listing(getLong(1), text(2).orEmpty(), text(3).orEmpty(), text(4), if (isNull(5)) null else getInt(5)) }
            .groupBy({ it.first }, { it.second })
        return db.rawQuery("SELECT id, title, author, people, sure, isbn, scanned, done, checked, notified, titletext, othertext, score, hidden, kind FROM book ORDER BY scanned DESC, id DESC", null).list {
            val people = JSONArray(getString(3))
            Book(
                getLong(0), getString(1), text(2), (0 until people.length()).map(people::getString), getInt(4) == 1, text(5), getLong(6),
                getInt(7) == 1, getString(8).split(",").mapNotNull { it.toLongOrNull() }.toSet(), getInt(9) == 1, hits[getLong(0)].orEmpty(),
                Evidence(texts(10), texts(11), getDouble(12)), getInt(13) == 1, Kind.valueOf(getString(14)),
            )
        }
    }

    private fun Cursor.texts(i: Int) = getString(i).split("|").filter { it.isNotEmpty() }.toSet()

    private fun refresh() {
        memory = load()
        state.value = memory.filter { !it.hidden }
    }

    /** Adds a find, or returns the entry it belongs to. A better reading of the same book corrects that entry. */
    @Synchronized
    fun add(record: Record, sure: Boolean, isbn: String? = null, evidence: Evidence = Evidence()): Added {
        val matches = memory.filter { isSame(it, record, sure, isbn, evidence) }
        // Two sure finds by the same text are kept apart only when title and author both differ
        val old = matches.firstOrNull { it.sameAs(record) } ?: matches.firstOrNull()
        if (old == null) {
            val id = db.insertOrThrow("book", null, values(record, sure, isbn, evidence))
            refresh()
            return Added(book(id)!!, false)
        }
        val better = isbn != null && old.isbn == null || isbn == null && old.isbn == null &&
            (sure && !old.sure || old.evidence.mistookNameFor(evidence) || sure == old.sure && evidence.score > old.evidence.score + 2)
        val sameBook = slugify(old.title) == slugify(record.title) && surnames(old.people) == surnames(record.people)
        val stale = old.scannedAt < ago(30)
        if (better) update(old.id) { putAll(values(record, sure, isbn ?: old.isbn, evidence)) }
        if (better && !sameBook || stale) { // other title or old prices: look them up again
            update(old.id) { put("done", 0); put("checked", ""); put("notified", 0) }
            db.delete("hit", "book=?", arrayOf("${old.id}"))
        }
        update(old.id) { put("hidden", 0); put("scanned", System.currentTimeMillis()) }
        // The better reading may show that several entries were one book
        for (extra in matches) if (extra.id != old.id && better) forget(extra.id)
        refresh()
        return Added(book(old.id)!!, true)
    }

    private fun isSame(old: Book, r: Record, sure: Boolean, isbn: String?, e: Evidence): Boolean {
        if (isbn != null && old.isbn != null) return isbn == old.isbn
        if (old.kind != r.kind) return false
        if (old.sameAs(r)) return true
        if (old.evidence.mistookNameFor(e) || e.mistookNameFor(old.evidence)) return true
        val sharedAuthor = surnames(old.people).any { it in surnames(r.people) }
        return old.evidence.sameTitleText(e) && (sharedAuthor || !sure || !old.sure)
    }

    private fun values(r: Record, sure: Boolean, isbn: String?, e: Evidence) = ContentValues().apply {
        put("title", r.title)
        put("kind", r.kind.name)
        put("author", r.author)
        put("people", JSONArray(r.people).toString())
        put("sure", if (sure) 1 else 0)
        put("isbn", isbn)
        put("scanned", System.currentTimeMillis())
        put("titletext", e.title.joinToString("|"))
        put("othertext", e.other.joinToString("|"))
        put("score", e.score)
    }

    private fun forget(id: Long) {
        db.delete("hit", "book=?", arrayOf("$id"))
        db.delete("book", "id=?", arrayOf("$id"))
    }

    // ---- photos waiting to be read, and those nothing was recognised on

    private val photoState = MutableStateFlow(loadPhotos())
    val photos: StateFlow<List<Photo>> = photoState

    private fun loadPhotos() = db.rawQuery("SELECT id, path, taken, state, note, kind FROM photo ORDER BY id", null)
        .list { Photo(getLong(0), getString(1), getLong(2), Photo.State.valueOf(getString(3)), getString(4), text(5)?.let(Kind::valueOf)) }

    @Synchronized
    fun addPhoto(path: String) {
        db.insertOrThrow("photo", null, ContentValues().apply { put("path", path); put("taken", System.currentTimeMillis()); put("state", Photo.State.WAITING.name) })
        photoState.value = loadPhotos()
    }

    fun nextPhoto() = photoState.value.firstOrNull { it.state == Photo.State.WAITING }
    fun waitingPhotos() = photoState.value.count { it.state == Photo.State.WAITING }

    @Synchronized
    fun setPhoto(id: Long, state: Photo.State, note: String = "", kind: Kind? = null) {
        db.update("photo", ContentValues().apply { put("state", state.name); put("note", note); put("kind", kind?.name) }, "id=?", arrayOf("$id"))
        photoState.value = loadPhotos()
    }

    /** The picture is deleted too. */
    @Synchronized
    fun removePhoto(p: Photo) {
        db.delete("photo", "id=?", arrayOf("${p.id}"))
        File(p.path).delete()
        photoState.value = loadPhotos()
    }

    /** What the user typed is right. Prices are looked up again. */
    @Synchronized
    fun correct(id: Long, record: Record) {
        update(id) { putAll(values(record, true, book(id)?.isbn, book(id)?.evidence ?: Evidence())); put("done", 0); put("checked", ""); put("notified", 0) }
        db.delete("hit", "book=?", arrayOf("$id"))
        refresh()
    }

    fun book(id: Long) = state.value.firstOrNull { it.id == id }

    /** Takes books off the list. They are still remembered, with their prices. */
    @Synchronized
    fun remove(ids: Collection<Long>) {
        for (id in ids) update(id) { put("hidden", 1) }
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
