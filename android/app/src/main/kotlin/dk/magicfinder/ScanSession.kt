package dk.magicfinder

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dk.magicfinder.core.Found
import dk.magicfinder.core.Line
import dk.magicfinder.core.Point
import dk.magicfinder.core.Record
import dk.magicfinder.core.content
import dk.magicfinder.core.isbns
import dk.magicfinder.core.products
import dk.magicfinder.core.ratio
import dk.magicfinder.core.slugify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class Mark { READ, SEARCHING, FOUND }
class Seen(val box: List<Point>, val mark: Mark)

data class ScanView(
    val width: Int = 0, val height: Int = 0, val seen: List<Seen> = emptyList(), val searching: Boolean = false,
    val offline: Boolean = false, val message: String? = null, val found: List<Long> = emptyList(),
    val again: Set<Long> = emptySet(), val speed: String = "",
)

/** What a camera picture says. [fresh]: lines read just now; the rest are from the last second. */
class Frame(val width: Int, val height: Int, val lines: List<Line>, val barcodes: List<String>, val fresh: Set<Int> = lines.indices.toSet())

/**
 * Reads camera pictures on the phone. Text lies along the picture, or sideways on book spines.
 * Reading all directions takes three times as long, so each picture is read in one: mostly the
 * direction that has text, with a regular look at the others.
 */
class FrameReader(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private class Reading(val lines: List<Line>, val at: Long)

    private val text by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val codes by lazy { BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_EAN_13, Barcode.FORMAT_UPC_A).build()) }
    private val readings = HashMap<Int, Reading>()
    private var count = 0

    /** [rotation] is how far the camera's picture must be turned to be upright. */
    fun read(picture: Image, rotation: Int): Frame {
        val turn = nextTurn()
        val sideways = rotation % 180 != 0
        val w = if (sideways) picture.height else picture.width
        val h = if (sideways) picture.width else picture.height
        val found = Tasks.await(text.process(turned(picture, (rotation + turn) % 360)))
        val lines = linesFrom(found, turn, w, h)
        val barcodes = if (count % 3 == 0) Tasks.await(codes.process(turned(picture, rotation))).mapNotNull { it.rawValue } else emptyList()
        return combine(turn, lines, w, h, barcodes)
    }

    /** A still photo: every direction, since there is no next picture. */
    fun readAll(photo: Bitmap): Frame {
        val w = photo.width
        val h = photo.height
        val barcodes = Tasks.await(codes.process(InputImage.fromBitmap(photo, 0))).mapNotNull { it.rawValue }
        return Frame(w, h, TURNS.flatMap { turn -> linesFrom(Tasks.await(text.process(InputImage.fromBitmap(turned(photo, turn), 0))), turn, w, h) }, barcodes)
    }

    private fun linesFrom(found: Text, turn: Int, w: Int, h: Int) = found.textBlocks.flatMap { it.lines }.mapNotNull { l ->
        val c = l.cornerPoints?.map { Point(it.x.toDouble(), it.y.toDouble()) } ?: return@mapNotNull null
        // Upright this way round? If not, another turn reads it better
        val dx = c[1].x - c[0].x
        if (l.text.isBlank() || dx <= 0 || abs(c[1].y - c[0].y) > dx) null else Line(l.text.trim(), c.map { turnBack(it, turn, w.toDouble(), h.toDouble()) })
    }

    fun nextTurn(): Int {
        val main = TURNS.maxBy { t -> readings[t]?.lines?.sumOf { it.text.length } ?: 0 }
        val others = TURNS.filter { it != main }
        // Nothing to read yet: look every way in turn
        if (readings.values.all { it.lines.isEmpty() }) return TURNS[count++ % 3]
        return (if (count % 3 == 2) others[count / 3 % 2] else main).also { count++ }
    }

    fun combine(turn: Int, lines: List<Line>, w: Int, h: Int, barcodes: List<String>): Frame {
        val now = clock()
        readings[turn] = Reading(lines, now)
        val older = readings.filter { it.key != turn && now - it.value.at < 2_500 }.flatMap { it.value.lines }
        return Frame(w, h, lines + older, barcodes, lines.indices.toSet())
    }

    companion object {
        private val TURNS = listOf(0, 90, 270)

        // The text reader ignores the rotation it is told about (seen on the Redmi 14C, PhoneTest checks it).
        // Text on its side then stays unread, so the pixels themselves are turned.

        private fun turned(photo: Bitmap, degrees: Int) = if (degrees == 0) photo else
            Bitmap.createBitmap(photo, 0, 0, photo.width, photo.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

        /** Brightness only: that is all reading needs, and much quicker than a colour picture. */
        private fun turned(picture: Image, degrees: Int): InputImage {
            val plane = picture.planes[0]
            val source = ByteArray(plane.buffer.apply { rewind() }.remaining()).also(plane.buffer::get)
            val w = picture.width
            val h = picture.height
            val out = turnedGrey(source, plane.rowStride, w, h, degrees)
            return if (degrees % 180 == 0) InputImage.fromByteArray(out, w, h, 0, InputImage.IMAGE_FORMAT_NV21)
            else InputImage.fromByteArray(out, h, w, 0, InputImage.IMAGE_FORMAT_NV21)
        }

        /** Turned clockwise, with the neutral colour part that the NV21 format wants after it. */
        fun turnedGrey(source: ByteArray, stride: Int, w: Int, h: Int, degrees: Int): ByteArray {
            val out = ByteArray(w * h * 3 / 2)
            out.fill(-128, w * h)
            // Where pixel (0, 0) goes, and how far one step right or down moves in the result
            val (start, right, down) = when (degrees) {
                90 -> Triple(h - 1, h, -1)
                180 -> Triple(w * h - 1, -1, -w)
                270 -> Triple((w - 1) * h, -h, 1)
                else -> Triple(0, 1, w)
            }
            for (y in 0 until h) {
                var from = y * stride
                var to = start + y * down
                for (x in 0 until w) { out[to] = source[from++]; to += right }
            }
            return out
        }

        /** From coordinates in the turned picture to the original one. */
        fun turnBack(p: Point, turn: Int, w: Double, h: Double) = when (turn) {
            90 -> Point(p.y, h - p.x)
            270 -> Point(w - p.y, p.x)
            else -> p
        }
    }
}

/** Decides what to look up while the camera runs, and adds the books it finds to the list. */
class ScanSession(private val app: App) {
    val view = MutableStateFlow(ScanView())
    private val memory = SceneMemory()
    private val askedIsbns = HashSet<String>()

    private var lookups = 0
    private var lastFrame = 0L
    private var pace = 0.0
    private var lookupTime = 0.0

    /** Called on the camera's analysis thread, one picture at a time. */
    fun onFrame(frame: Frame) {
        for (isbn in isbns(frame.barcodes + frame.lines.map { it.text })) lookUpCode(isbn) { app.catalogue.byIsbn(it) }
        for (code in products(frame.barcodes)) lookUpCode(code) { app.catalogue.byBarcode(it) }
        memory.read(frame.fresh.map { frame.lines[it] })
        val scene = memory.look(frame.lines)
        val now = SystemClock.elapsedRealtime()
        if (lastFrame > 0) pace = if (pace == 0.0) (now - lastFrame).toDouble() else pace * 0.8 + (now - lastFrame) * 0.2
        lastFrame = now
        view.update { v ->
            v.copy(width = frame.width, height = frame.height, seen = frame.lines.mapIndexed { i, l ->
                Seen(l.box, if (i in scene.explained) Mark.FOUND else if (i in scene.steady) Mark.SEARCHING else Mark.READ)
            }, speed = "%.1f pictures a second".format(1000 / pace.coerceAtLeast(1.0)) + if (lookupTime > 0) ", last lookup %.1f s".format(lookupTime) else "")
        }
        if (scene.ask.isEmpty()) return
        // Two at a time, so moving on to the next book does not wait for the last one
        synchronized(this) { if (lookups >= 2) return; lookups++ }
        val keep = scene.steady.sorted()
        val lines = keep.map { frame.lines[it] }
        val skip = keep.indices.filter { keep[it] in scene.explained }.toSet()
        // A few lines a time gives quick answers. The rest of a full shelf follows right after
        val only = keep.indices.filter { keep[it] in scene.ask }
            .sortedWith(compareBy({ keep[it] !in scene.new }, { -lines[it].height })).take(10).toSet()
        val asking = only.map { lines[it] }
        memory.asked(asking, lines)
        view.update { it.copy(searching = true) }
        app.scope.launch {
            val start = SystemClock.elapsedRealtime()
            fun take(books: List<Found>) = books.forEach { b ->
                if (b.sure) memory.explain(b.lines.map { lines[it].text })
                found(b.record, b.sure, null, b.evidence(lines))
            }
            try {
                val result = app.identifier.identify(lines, skip, only, app.store.known, ::take)
                take(result.books)
                view.update { it.copy(offline = !result.healthy) }
                if (!result.healthy) { // ask again, but not in a tight loop
                    delay(RETRY)
                    memory.forget(lines)
                }
            } catch (e: Exception) {
                Log.e("MagicFinder", "identification failed", e)
            } finally {
                memory.answered(asking)
                lookupTime = (SystemClock.elapsedRealtime() - start) / 1000.0
                Log.i("MagicFinder", "lookup of ${only.size} lines took $lookupTime s, pictures every ${pace.toInt()} ms")
                val busy = synchronized(this@ScanSession) { --lookups > 0 }
                view.update { it.copy(searching = busy) }
            }
        }
    }

    private fun lookUpCode(isbn: String, find: (String) -> Record?) {
        synchronized(askedIsbns) { if (!askedIsbns.add(isbn)) return }
        app.scope.launch {
            try {
                val record = find(isbn)
                if (record != null) found(record, true, isbn) else view.update { it.copy(message = "Barcode $isbn is not in the catalogues") }
                view.update { it.copy(offline = false) }
            } catch (e: Exception) {
                Log.w("MagicFinder", "barcode lookup failed", e)
                view.update { it.copy(offline = true) }
                delay(RETRY)
                synchronized(askedIsbns) { askedIsbns.remove(isbn) }
            }
        }
    }

    @Synchronized
    private fun found(record: Record, sure: Boolean, isbn: String? = null, evidence: Evidence = Evidence()) {
        val (book, again) = app.store.add(record, sure, isbn, evidence)
        if (!book.done) PriceService.start(app)
        if (book.id in view.value.found) return // still in the picture
        view.update { it.copy(message = null, found = (listOf(book.id) + it.found).take(50), again = if (again) it.again + book.id else it.again) }
        app.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(if (sure) 120 else 40, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** A new visit to the scanner. Books scanned earlier stay in the list. */
    fun begin() {
        memory.clear()
        synchronized(askedIsbns) { askedIsbns.clear() }
        view.value = ScanView()
    }
}

private const val RETRY = 5_000L

/** Keeps track of text across pictures, so blurry one-off readings and repeats cause no lookups. */
class SceneMemory(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    class Scene(val steady: Set<Int>, val explained: Set<Int>, val ask: Set<Int>, val new: Set<Int>)
    private class Sighting(var times: Int, var last: Long, var round: Int)

    private var round = 0
    private val sightings = LinkedHashMap<String, Sighting>()
    private val explained = LinkedHashSet<String>()
    /** What stood beside a line when it was last looked up. */
    private class Asked(var times: Int, var beside: List<String>, var busy: Boolean)
    private val asked = LinkedHashMap<String, Asked>()

    private fun like(a: String, b: String) = a == b || minOf(a.length, b.length) > 4 && ratio(a, b) >= 85
    private fun slugs(lines: List<Line>) = lines.map { slugify(it.text) }

    /** One reading of the picture. Text must be read twice within a few seconds to count. */
    @Synchronized
    fun read(lines: List<Line>) {
        val now = clock()
        round++
        sightings.values.removeAll { now - it.last > 4_000 }
        for (s in slugs(lines).filter { it.isNotEmpty() }.toSet()) {
            val old = sightings[s] ?: sightings.entries.firstOrNull { like(it.key, s) }?.value
            if (old == null) sightings[s] = Sighting(1, now, round) else if (old.round != round) { old.times++; old.last = now; old.round = round }
        }
    }

    @Synchronized
    fun look(lines: List<Line>): Scene {
        val now = slugs(lines)
        val steady = now.indices.filter { i -> now[i].isNotEmpty() && (sightings[now[i]] ?: sightings.entries.firstOrNull { like(it.key, now[i]) }?.value)?.let { it.times >= 2 } == true }.toSet()
        val known = steady.filter { i -> explained.any { like(it, now[i]) } }.toSet()
        // A title is often readable before its author. So text is looked up again whenever something new
        // appears beside it, not just a fixed number of times. Answers are remembered, so that costs little.
        val beside = steady.filter { content(lines[it].text).isNotEmpty() }.map { now[it] }
        val ask = steady.filter { i ->
            if (i in known || content(lines[i].text).isEmpty()) return@filter false
            val before = asked.entries.firstOrNull { like(it.key, now[i]) }?.value ?: return@filter true
            !before.busy && before.times < MOST && beside.any { b -> before.beside.none { like(it, b) } }
        }.toSet()
        return Scene(steady, known, ask, ask.filter { i -> asked.keys.none { like(it, now[i]) } }.toSet())
    }

    /** [lines] are being looked up, with [all] as the text beside them. */
    @Synchronized
    fun asked(lines: List<Line>, all: List<Line>) {
        val beside = slugs(all)
        for (s in slugs(lines)) {
            val a = asked.entries.firstOrNull { like(it.key, s) }?.value ?: Asked(0, emptyList(), true).also { asked[s] = it }
            a.times++
            a.beside = beside
            a.busy = true
        }
    }

    @Synchronized
    fun answered(lines: List<Line>) = slugs(lines).forEach { s -> asked.entries.filter { like(it.key, s) }.forEach { it.value.busy = false } }

    @Synchronized
    fun forget(lines: List<Line>) = slugs(lines).forEach { s -> asked.keys.removeAll { like(it, s) } }

    @Synchronized
    fun explain(texts: List<String>) { explained += texts.map(::slugify) }

    @Synchronized
    fun clear() { sightings.clear(); explained.clear(); asked.clear() }

    private companion object { const val MOST = 12 }
}
