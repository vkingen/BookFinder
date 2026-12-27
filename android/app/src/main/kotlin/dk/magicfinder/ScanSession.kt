package dk.magicfinder

import android.graphics.Bitmap
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dk.magicfinder.core.Line
import dk.magicfinder.core.Point
import dk.magicfinder.core.Record
import dk.magicfinder.core.content
import dk.magicfinder.core.isbns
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
)

/** What one camera picture says. */
class Frame(val width: Int, val height: Int, val lines: List<Line>, val barcodes: List<String>)

/** Reads camera pictures on the phone. Book spines are often sideways, so each picture is read three ways up. */
class FrameReader {
    private val text = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val codes = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_EAN_13).build())

    fun read(picture: Bitmap): Frame {
        val w = picture.width.toDouble()
        val h = picture.height.toDouble()
        val barcodes = Tasks.await(codes.process(InputImage.fromBitmap(picture, 0))).mapNotNull { it.rawValue }
        val lines = listOf(0, 90, 270).flatMap { turn ->
            Tasks.await(text.process(InputImage.fromBitmap(picture, turn))).textBlocks.flatMap { it.lines }.mapNotNull { l ->
                val c = l.cornerPoints?.map { Point(it.x.toDouble(), it.y.toDouble()) } ?: return@mapNotNull null
                // Upright this way round? If not, another turn reads it better
                val dx = c[1].x - c[0].x
                if (l.text.isBlank() || dx <= 0 || abs(c[1].y - c[0].y) > dx) null else Line(l.text.trim(), c.map { turnBack(it, turn, w, h) })
            }
        }
        return Frame(picture.width, picture.height, lines, barcodes)
    }

    companion object {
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

    /** Called on the camera's analysis thread, one picture at a time. */
    fun onFrame(frame: Frame) {
        for (isbn in isbns(frame.barcodes + frame.lines.map { it.text })) lookUpIsbn(isbn)
        val scene = memory.see(frame.lines)
        view.update { v ->
            v.copy(width = frame.width, height = frame.height, seen = frame.lines.mapIndexed { i, l ->
                Seen(l.box, if (i in scene.explained) Mark.FOUND else if (i in scene.steady) Mark.SEARCHING else Mark.READ)
            })
        }
        if (!scene.worthAsking || view.value.searching) return
        val keep = scene.steady.sorted()
        val lines = keep.map { frame.lines[it] }
        val skip = keep.indices.filter { keep[it] in scene.explained }.toSet()
        memory.asked(lines)
        view.update { it.copy(searching = true) }
        app.scope.launch {
            try {
                val result = app.identifier.identify(lines, skip)
                for (b in result.books) {
                    memory.explain(b.lines.map { lines[it].text })
                    found(b.record, b.sure)
                }
                view.update { it.copy(offline = !result.healthy) }
                if (!result.healthy) { // ask again, but not in a tight loop
                    delay(RETRY)
                    memory.forget(lines)
                }
            } catch (e: Exception) {
                Log.e("MagicFinder", "identification failed", e)
            } finally {
                view.update { it.copy(searching = false) }
            }
        }
    }

    private fun lookUpIsbn(isbn: String) {
        synchronized(askedIsbns) { if (!askedIsbns.add(isbn)) return }
        app.scope.launch {
            try {
                val record = app.catalogue.byIsbn(isbn)
                if (record != null) found(record, true, isbn) else view.update { it.copy(message = "ISBN $isbn is not in the catalogues") }
                view.update { it.copy(offline = false) }
            } catch (e: Exception) {
                Log.w("MagicFinder", "ISBN lookup failed", e)
                view.update { it.copy(offline = true) }
                delay(RETRY)
                synchronized(askedIsbns) { askedIsbns.remove(isbn) }
            }
        }
    }

    private fun found(record: Record, sure: Boolean, isbn: String? = null) {
        val book = app.store.add(record, sure, isbn)
        if (book == null) {
            view.update { it.copy(message = "Already in your list: ${record.title}") }
            return
        }
        view.update { it.copy(message = null, found = (listOf(book.id) + it.found).take(20)) }
        app.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(if (sure) 120 else 40, VibrationEffect.DEFAULT_AMPLITUDE))
        PriceService.start(app)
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
class SceneMemory {
    class Scene(val steady: Set<Int>, val explained: Set<Int>, val worthAsking: Boolean)

    private var previous = emptyList<String>()
    private val explained = LinkedHashSet<String>()
    private val asked = LinkedHashMap<String, Int>()

    private fun like(a: String, b: String) = a == b || minOf(a.length, b.length) > 4 && ratio(a, b) >= 85
    private fun slugs(lines: List<Line>) = lines.map { slugify(it.text) }

    @Synchronized
    fun see(lines: List<Line>): Scene {
        val now = slugs(lines)
        val steady = now.indices.filter { i -> now[i].isNotEmpty() && previous.any { like(it, now[i]) } }.toSet()
        val known = steady.filter { i -> explained.any { like(it, now[i]) } }.toSet()
        previous = now
        // Only text not yet asked about twice can start a lookup. The rest still goes along as context
        val fresh = steady.any { i -> i !in known && content(lines[i].text).isNotEmpty() && asked.entries.filter { like(it.key, now[i]) }.sumOf { it.value } < 2 }
        return Scene(steady, known, fresh)
    }

    @Synchronized
    fun asked(lines: List<Line>) = slugs(lines).forEach { s -> (asked.keys.firstOrNull { like(it, s) } ?: s).let { asked[it] = (asked[it] ?: 0) + 1 } }

    @Synchronized
    fun forget(lines: List<Line>) = slugs(lines).forEach { s -> asked.keys.removeAll { like(it, s) } }

    @Synchronized
    fun explain(texts: List<String>) { explained += texts.map(::slugify) }

    @Synchronized
    fun clear() { previous = emptyList(); explained.clear(); asked.clear() }
}
