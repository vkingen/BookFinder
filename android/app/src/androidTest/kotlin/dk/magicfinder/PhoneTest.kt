package dk.magicfinder

import android.graphics.*
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.util.Log
import android.util.Size
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Runs on the phone: plays photos to the scanner as if the camera saw them. */
@RunWith(AndroidJUnit4::class)
class PhoneTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as App
    private fun say(s: String) = s.chunked(3000).forEach { Log.i("PROBE", it) }

    /** The photo as the sensor delivers it: 1920x1080, lying on its side. */
    private fun sensor(photo: Bitmap): Bitmap {
        val up = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val k = minOf(1080f / photo.width, 1920f / photo.height)
        Canvas(up).drawBitmap(photo, Matrix().apply { postScale(k, k); postTranslate((1080 - photo.width * k) / 2, (1920 - photo.height * k) / 2) }, Paint(Paint.FILTER_BITMAP_FLAG))
        return Bitmap.createBitmap(up, 0, 0, 1080, 1920, Matrix().apply { postRotate(-90f) }, true)
    }

    private class Feed(b: Bitmap) {
        val w = b.width; val h = b.height
        val reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3)
        val writer = ImageWriter.newInstance(reader.surface, 2)
        val px = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }
        fun next(): Image {
            val i = writer.dequeueInputImage()
            for ((n, p) in i.planes.withIndex()) {
                val step = if (n == 0) 1 else 2
                for (y in 0 until h / step) for (x in 0 until w / step) {
                    val c = px[y * step * w + x * step]; val r = c shr 16 and 255; val g = c shr 8 and 255; val bl = c and 255
                    val v = when (n) { 0 -> (0.299 * r + 0.587 * g + 0.114 * bl); 1 -> 128 - 0.169 * r - 0.331 * g + 0.5 * bl; else -> 128 + 0.5 * r - 0.419 * g - 0.081 * bl }
                    p.buffer.put(y * p.rowStride + x * p.pixelStride, v.toInt().coerceIn(0, 255).toByte())
                }
            }
            writer.queueInputImage(i)
            var got = reader.acquireNextImage()
            while (got == null) { Thread.sleep(5); got = reader.acquireNextImage() }
            return got
        }
        fun close() { writer.close(); reader.close() }
    }

    @Test
    fun live() {
        for (n in (InstrumentationRegistry.getArguments().getString("photos") ?: "19").split(",")) {
            val feed = Feed(sensor(BitmapFactory.decodeFile(File(app.filesDir, "$n.jpg").path)))
            val reader = FrameReader()
            app.scan.begin()
            val start = System.currentTimeMillis()
            val image = feed.next()
            var k = 0
            while (System.currentTimeMillis() - start < 15_000) {
                val f = reader.read(image, 90)
                app.scan.onFrame(f)
                if (k++ in listOf(0, 1, 2, 5)) say("$n frame $k ${System.currentTimeMillis() - start} ms: " + f.lines.joinToString { "${it.text}@${it.centre.x.toInt()},${it.centre.y.toInt()}h${it.height.toInt()}" })
                Thread.sleep(30)
            }
            image.close(); feed.close()
            say("$n RESULT frames $k ${app.scan.view.value.speed} books " + app.scan.view.value.found.map { app.store.book(it)?.let { b -> b.title + " | " + b.author } })
        }
    }

    /** Photo mode, start to finish. */
    @Test
    fun photos() = kotlinx.coroutines.runBlocking {
        for (n in (InstrumentationRegistry.getArguments().getString("photos") ?: "19").split(",")) {
            val copy = File(app.cacheDir, "$n.jpg").also { File(app.filesDir, "$n.jpg").copyTo(it, true) }
            val before = System.currentTimeMillis()
            app.store.addPhoto(copy.path)
            app.photos.run {}
            say("$n PHOTO ${System.currentTimeMillis() - before} ms: " + app.store.books.value.filter { it.scannedAt >= before }.map { "${it.title} | ${it.author} | ${it.sure}" } + " unsorted " + app.store.photos.value.map { it.note })
        }
    }

    /** Which photo size the camera library picks. The lifecycle never starts, so the camera stays closed. */
    @Test
    fun photoSize() {
        val provider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(app).get()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val owner = object : androidx.lifecycle.LifecycleOwner {
                override val lifecycle = androidx.lifecycle.LifecycleRegistry(this).apply { currentState = androidx.lifecycle.Lifecycle.State.CREATED }
            }
            val wide = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build()
            val bound = ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy(Size(4096, 3072), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            for ((name, selector) in listOf(
                "now" to bound.build(),
                "highest" to ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).build(),
                "highest, slow allowed" to ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE).build(),
            )) {
                provider.unbindAll()
                val shot = ImageCapture.Builder().setResolutionSelector(selector).build()
                val sizes = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, Preview.Builder().setResolutionSelector(wide).build(), shot)
                say("SIZE $name: ${shot.resolutionInfo?.resolution} $sizes".take(120))
            }
            provider.unbindAll()
        }
    }
}
