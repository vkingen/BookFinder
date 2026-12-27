package dk.magicfinder.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dk.magicfinder.Book
import dk.magicfinder.FrameReader
import dk.magicfinder.Mark
import dk.magicfinder.Photo
import dk.magicfinder.PriceService
import dk.magicfinder.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.io.File
import dk.magicfinder.ScanSession
import dk.magicfinder.ScanView
import dk.magicfinder.Section
import java.util.concurrent.Executors

private fun Context.may(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

@OptIn(ExperimentalGetImage::class) // the camera's own picture, without a slow conversion
@Composable
fun ScannerScreen(session: ScanSession, books: List<Book>, benchmark: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(context.may(Manifest.permission.CAMERA)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = context.may(Manifest.permission.CAMERA) }
    LaunchedEffect(Unit) {
        session.begin()
        val wanted = listOfNotNull(Manifest.permission.CAMERA, if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null)
        wanted.filterNot(context::may).takeIf { it.isNotEmpty() }?.let { ask.launch(it.toTypedArray()) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = context.may(Manifest.permission.CAMERA) } // back from Settings
    if (!allowed) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding().padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            Text("The scanner needs the camera", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground)
            Text("Pictures are read on the phone and never sent. Photos are deleted once their items are found.", color = MaterialTheme.colorScheme.onBackground)
            Button({
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }) { Text("Open app settings") }
            TextButton(onClose) { Text("Back") }
        }
        return
    }

    val activity = LocalActivity.current as? ComponentActivity
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val owner = LocalLifecycleOwner.current
    var light by remember { mutableStateOf(false) }
    val app = context.app
    var live by rememberSaveable { mutableStateOf(app.live) }
    var taking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val since = rememberSaveable { System.currentTimeMillis() }
    val photos by app.store.photos.collectAsStateWithLifecycle()
    val controller = remember { LifecycleCameraController(context) }
    DisposableEffect(owner) {
        val thread = Executors.newSingleThreadExecutor()
        val reader = FrameReader()
        controller.imageCaptureResolutionSelector = ResolutionSelector.Builder() // small print needs detail
            .setResolutionStrategy(ResolutionStrategy(Size(4096, 3072), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
        val shape = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO))
        controller.cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
        controller.previewResolutionSelector = shape.build()
        controller.imageAnalysisResolutionSelector = shape // small print needs detail
            .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        controller.setImageAnalysisAnalyzer(thread) { image ->
            try {
                image.use { session.onFrame(reader.read(it.image!!, it.imageInfo.rotationDegrees)) }
            } catch (e: Exception) {
                Log.e("MagicFinder", "could not read a picture", e)
            }
        }
        controller.bindToLifecycle(owner)
        onDispose {
            controller.unbind()
            controller.clearImageAnalysisAnalyzer()
            thread.shutdown()
        }
    }
    LaunchedEffect(live) {
        controller.setEnabledUseCases(if (live) CameraController.IMAGE_ANALYSIS else CameraController.IMAGE_CAPTURE)
        session.begin()
    }
    fun take() {
        taking = true
        failed = false
        val file = File(File(context.filesDir, "photos").apply { mkdirs() }, "${System.currentTimeMillis()}.jpg")
        controller.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), Dispatchers.IO.asExecutor(), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                app.store.addPhoto(file.path)
                PriceService.start(app)
                taking = false
            }
            override fun onError(e: ImageCaptureException) {
                Log.e("MagicFinder", "no photo", e)
                file.delete()
                taking = false
                failed = true
            }
        })
    }
    val view by session.view.collectAsStateWithLifecycle()
    val shots = Shots(photos.count { it.state == Photo.State.WAITING }, photos.count { it.state == Photo.State.UNSORTED && it.takenAt >= since }, taking, failed)
    // Newest first: what the photos of this visit gave
    val shown = if (live) view else ScanView(found = books.filter { it.scannedAt >= since }.map { it.id })
    ScannerLayout(shown, books, benchmark, live, { live = it; app.live = it }, shots, ::take, light, { light = !light; controller.enableTorch(light) }, onClose) {
        AndroidView({ PreviewView(it).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; this.controller = controller } }, Modifier.fillMaxSize())
    }
}

/** Photos still to be read, those nothing was found on, and the shutter. */
data class Shots(val waiting: Int = 0, val unsorted: Int = 0, val taking: Boolean = false, val failed: Boolean = false)

@Composable
fun ScannerLayout(
    view: ScanView, books: List<Book>, benchmark: Int, live: Boolean, onLive: (Boolean) -> Unit, shots: Shots, onShot: () -> Unit, light: Boolean, onLight: () -> Unit, onClose: () -> Unit, camera: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        camera()
        Canvas(Modifier.fillMaxSize()) {
            if (view.width == 0) return@Canvas
            // Same fit as the preview: fills the screen, centred
            val k = maxOf(size.width / view.width, size.height / view.height)
            val left = (size.width - view.width * k) / 2
            val top = (size.height - view.height * k) / 2
            for (s in view.seen) {
                val path = Path()
                s.box.forEachIndexed { i, p ->
                    val x = left + p.x.toFloat() * k
                    val y = top + p.y.toFloat() * k
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                val color = when (s.mark) { Mark.FOUND -> Color(0xFF3DDC84); Mark.SEARCHING -> Color(0xFFFFC24B); Mark.READ -> Color.White.copy(alpha = 0.5f) }
                drawPath(path, color, style = Stroke((if (s.mark == Mark.FOUND) 4 else 2).dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth().safeDrawingPadding().padding(12.dp), Arrangement.SpaceBetween) {
            FilledTonalButton(onClose) { Text("Done") }
            Surface(shape = RoundedCornerShape(24.dp)) {
                Row(Modifier.padding(horizontal = 8.dp), Arrangement.spacedBy(8.dp)) {
                    FilterChip(!live, { onLive(false) }, { Text("Photos") })
                    FilterChip(live, { onLive(true) }, { Text("Live") })
                }
            }
            FilledTonalButton(onLight, colors = if (light) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(), modifier = Modifier.semantics { stateDescription = if (light) "On" else "Off" }) { Text("Light") }
        }
        Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)) {
            Column(Modifier.navigationBarsPadding().padding(16.dp), Arrangement.spacedBy(8.dp)) {
                val found = view.found.mapNotNull { id -> books.firstOrNull { it.id == id } }
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(8.dp)) {
                    for (b in found.take(3)) FoundRow(b, benchmark, b.id in view.again)
                }
                val status = if (!live) listOfNotNull(
                    if (shots.failed) "The photo was not taken. Try again." else null,
                    if (shots.waiting > 0) "Reading ${shots.waiting} ${if (shots.waiting == 1) "photo" else "photos"}. You can take more" else null,
                    if (shots.unsorted > 0) "${shots.unsorted} not recognised, saved under Unsorted" else null,
                ).joinToString("\n").ifEmpty { "Photograph covers, shelves or barcodes. They are read while you go on" } else when {
                    view.offline -> "No answer from the book catalogues. Check your connection."
                    view.message != null -> view.message
                    view.searching -> "Looking up the text"
                    view.seen.isEmpty() -> "Point the camera at spines, covers or a barcode"
                    else -> "Hold steady. Move closer if a book is not found"
                }
                Text(
                    if (found.size > 3) "$status\n${found.size} books found this time" else status, style = MaterialTheme.typography.bodyMedium,
                    color = if (view.offline) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (view.speed.isNotEmpty()) Text(view.speed, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!live) Button(onShot, Modifier.fillMaxWidth().heightIn(min = 64.dp), enabled = !shots.taking) {
                    Text(if (shots.taking) "Hold still" else "Take photo", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun FoundRow(book: Book, benchmark: Int, again: Boolean) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
        Text((if (again) "Scanned before: " else if (book.sure) "${book.kind.label}: " else "Maybe: ") + book.title, fontWeight = FontWeight.Bold, maxLines = 2)
        book.authorName?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1) }
    }
    val over = book.section(benchmark) == Section.OVER
    Text(
        book.price?.let { "$it kr" } ?: if (book.done) "No price" else "Checking", fontWeight = if (over) FontWeight.Bold else FontWeight.Normal,
        color = if (over) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
