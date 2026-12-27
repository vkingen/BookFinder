package dk.magicfinder

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Log
import dk.magicfinder.core.Found
import dk.magicfinder.core.HttpError
import dk.magicfinder.core.Kind
import dk.magicfinder.core.Line
import dk.magicfinder.core.Record
import dk.magicfinder.core.biggestText
import dk.magicfinder.core.isbns
import dk.magicfinder.core.kindFrom
import dk.magicfinder.core.products
import dk.magicfinder.core.slugify
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/** Text of the lines a book was recognised by, to tell later whether another find is the same copy. */
fun Found.evidence(lines: List<Line>): Evidence {
    fun texts(of: Set<Int>) = of.map { slugify(lines[it].text) }.filter { it.isNotEmpty() }.toSet()
    return Evidence(texts(titleLines), texts(this.lines - titleLines), score)
}

/** Works through the photos in the background. Without a connection they wait. */
class PhotoReader(
    private val app: App,
    private val read: (File) -> Frame = { file -> FrameReader().readAll(upright(file)) },
) {
    private val refused = HashMap<Long, Int>()

    private val busy = Mutex()

    suspend fun run(progress: (Int) -> Unit) = busy.withLock {
        while (true) {
            val photo = app.store.nextPhoto() ?: break
            progress(app.store.waitingPhotos())
            try {
                sort(photo)
            } catch (e: IOException) {
                Log.w("MagicFinder", "photo waits for a connection", e)
                // The phone is online but the catalogue refuses: do not hold up the other photos forever
                if (e is HttpError) refused[photo.id] = (refused[photo.id] ?: 0) + 1
                if ((refused[photo.id] ?: 0) >= 3) app.store.setPhoto(photo.id, Photo.State.UNSORTED)
                delay(15_000)
            } catch (e: Exception) { // one bad picture must not stop the others
                Log.e("MagicFinder", "could not read photo ${photo.id}", e)
                app.store.setPhoto(photo.id, Photo.State.UNSORTED)
            }
        }
    }

    private fun sort(photo: Photo) {
        val start = System.currentTimeMillis()
        val frame = read(File(photo.path))
        val readIn = System.currentTimeMillis() - start
        val finds = mutableListOf<Triple<Record, String?, Pair<Boolean, Evidence>>>()
        for (isbn in isbns(frame.barcodes + frame.lines.map { it.text })) app.catalogue.byIsbn(isbn)?.let { finds += Triple(it, isbn, true to Evidence()) }
        for (code in products(frame.barcodes)) app.catalogue.byBarcode(code)?.let { finds += Triple(it, code, true to Evidence()) }
        val kind = kindFrom(frame.lines)
        val title = biggestText(frame.lines)
        if (finds.isEmpty()) {
            val result = app.identifier.identify(frame.lines)
            val caseOf = kind == Kind.FILM || kind == Kind.GAME
            if (!result.healthy && result.books.isEmpty() && !caseOf) throw IOException("no answer from the catalogues")
            // On a film case one book is the novel behind the film. Several books are a shelf
            if (!caseOf || result.books.count { it.sure } > 1) result.books.forEach { finds += Triple(it.record, null, it.sure to it.evidence(frame.lines)) }
        }
        if (finds.isEmpty() && kind != null && title != null) app.catalogue.byTitle(title, kind, frame.lines.map { it.text })?.let { finds += Triple(it, null, false to Evidence()) }
        Log.i("MagicFinder", "photo ${photo.id} ${frame.width}x${frame.height}: ${frame.lines.size} lines read in $readIn ms, ${finds.size} found after ${System.currentTimeMillis() - start} ms")
        for ((record, code, how) in finds) app.store.add(record, how.first, code, how.second)
        if (finds.isEmpty()) {
            app.store.setPhoto(photo.id, Photo.State.UNSORTED, title.orEmpty(), kind)
        } else {
            app.store.removePhoto(photo)
        }
    }

    companion object {
        private const val LONGEST = 4096

        /** The picture turned the way it was taken. */
        fun upright(file: File, longest: Int = LONGEST): Bitmap {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, size)
            var step = 1
            while (maxOf(size.outWidth, size.outHeight) / step > longest) step *= 2
            val picture = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = step }) ?: throw IllegalStateException("not a picture")
            val turn = when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
            if (turn == 0) return picture
            return Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
        }
    }
}
