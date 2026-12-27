package dk.magicfinder.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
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
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import dk.magicfinder.ScanSession
import dk.magicfinder.ScanView
import dk.magicfinder.Section
import java.util.concurrent.Executors

private fun Context.may(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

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
            Text("Pictures are read on the phone and are not saved or sent.", color = MaterialTheme.colorScheme.onBackground)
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
    val controller = remember { LifecycleCameraController(context) }
    DisposableEffect(owner) {
        val thread = Executors.newSingleThreadExecutor()
        val reader = FrameReader()
        val shape = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO))
        controller.cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
        controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
        controller.previewResolutionSelector = shape.build()
        controller.imageAnalysisResolutionSelector = shape // small print needs detail
            .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        controller.imageAnalysisOutputImageFormat = ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888
        controller.setImageAnalysisAnalyzer(thread) { image ->
            try {
                session.onFrame(reader.read(image.use { it.upright() }))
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
    val view by session.view.collectAsStateWithLifecycle()
    ScannerLayout(view, books, benchmark, light, { light = !light; controller.enableTorch(light) }, onClose) {
        AndroidView({ PreviewView(it).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; this.controller = controller } }, Modifier.fillMaxSize())
    }
}

private fun ImageProxy.upright(): Bitmap {
    val picture = toBitmap()
    val turn = imageInfo.rotationDegrees
    if (turn == 0) return picture
    return Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
}

@Composable
fun ScannerLayout(view: ScanView, books: List<Book>, benchmark: Int, light: Boolean, onLight: () -> Unit, onClose: () -> Unit, camera: @Composable () -> Unit) {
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
            FilledTonalButton(onLight) { Text(if (light) "Light off" else "Light on") }
        }
        Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)) {
            Column(Modifier.navigationBarsPadding().padding(16.dp), Arrangement.spacedBy(8.dp)) {
                val found = view.found.mapNotNull { id -> books.firstOrNull { it.id == id } }
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(8.dp)) {
                    for (b in found.take(3)) FoundRow(b, benchmark)
                }
                val status = when {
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
            }
        }
    }
}

@Composable
private fun FoundRow(book: Book, benchmark: Int) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
        Text((if (book.sure) "Found: " else "Maybe: ") + book.title, fontWeight = FontWeight.Bold, maxLines = 2)
        book.authorName?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1) }
    }
    val over = book.section(benchmark) == Section.OVER
    Text(
        book.price?.let { "$it kr" } ?: if (book.done) "No price" else "Checking", fontWeight = if (over) FontWeight.Bold else FontWeight.Normal,
        color = if (over) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
