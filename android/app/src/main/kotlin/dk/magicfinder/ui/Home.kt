package dk.magicfinder.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dk.magicfinder.Book
import dk.magicfinder.Photo
import dk.magicfinder.PhotoReader
import dk.magicfinder.Section
import dk.magicfinder.core.Kind
import dk.magicfinder.core.Record
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFF5FD39B), onPrimary = Color(0xFF00391F), secondaryContainer = Color(0xFF254B39), onSecondaryContainer = Color(0xFFD5F5E3), background = Color(0xFF121614), surface = Color(0xFF121614))
    } else {
        lightColorScheme(primary = Color(0xFF0B6E44), onPrimary = Color.White, secondaryContainer = Color(0xFFCFEBDC), onSecondaryContainer = Color(0xFF0A3321), background = Color(0xFFF7F9F7), surface = Color(0xFFF7F9F7))
    }
    MaterialTheme(colors, content = content)
}

fun Section.label(benchmark: Int) = when (this) {
    Section.OVER -> "$benchmark kr or more"
    Section.NO_PRICE -> "No price found"
    Section.OTHER -> "Other"
}

fun Book.status(): String = when {
    price != null && !done -> "Checking more prices"
    kind != Kind.BOOK -> "No price source for this yet. Use the links"
    !done -> "Checking price"
    price == null -> "No listing by this author on Bogbasen"
    listings.count { it.price != null } == 1 -> "1 asking price"
    else -> "Middle of ${listings.count { it.price != null }} asking prices"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    books: List<Book>, photos: List<Photo>, benchmark: Int, ready: Boolean,
    onBenchmark: (Int) -> Unit, onScan: () -> Unit, onRemove: (List<Book>) -> Unit,
    onCorrect: (Book, Record) -> Unit, onName: (Photo, Record) -> Unit, onRetry: (Photo) -> Unit, onDelete: (Photo) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf<Long?>(null) }
    var filter by rememberSaveable { mutableStateOf<String?>(null) } // a Kind, "UNSORTED", or null for everything
    var editBook by remember { mutableStateOf<Book?>(null) }
    var editPhoto by remember { mutableStateOf<Photo?>(null) }
    val unsorted = photos.filter { it.state == Photo.State.UNSORTED }
    val waiting = photos.size - unsorted.size
    var askClear by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("MagicFinder") }, actions = {
                if (books.isNotEmpty()) TextButton({ askClear = true }) { Text("Clear list") }
            })
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Button(onScan, Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).heightIn(min = 56.dp)) {
                    Text("Scan", style = MaterialTheme.typography.titleMedium)
                }
            }
        },
    ) { inner ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = inner) {
            item {
                BenchmarkField(benchmark, onBenchmark)
                if (!ready) Note("Preparing the list of Bogbasen listings. This happens once and takes a moment. You can scan meanwhile.")
                if (books.isEmpty() && photos.isEmpty()) Note("Photograph a shelf, a pile, a cover or a barcode. What you scan is listed here, with prices as they are found.")
                if (waiting > 0) Note(if (waiting == 1) "Reading 1 photo" else "Reading $waiting photos")
                val choices = listOf<Pair<String?, String>>(null to "All") +
                    Kind.entries.mapNotNull { k -> books.count { it.kind == k }.takeIf { it > 0 }?.let { k.name to "${k.plural} ($it)" } } +
                    if (unsorted.isEmpty()) emptyList() else listOf("UNSORTED" to "Unsorted (${unsorted.size})")
                if (choices.none { it.first == filter }) filter = null
                if (choices.size > 2) Row(Modifier.horizontalScroll(rememberScrollState()).padding(16.dp, 4.dp), Arrangement.spacedBy(8.dp)) {
                    for ((key, name) in choices) FilterChip(filter == key, { filter = key }, { Text(name) })
                }
            }
            val sections = books.filter { filter == null || it.kind.name == filter }.groupBy { it.section(benchmark) }
            for (section in Section.entries) {
                val group = sections[section].orEmpty().let { g -> if (section == Section.NO_PRICE) g else g.sortedByDescending { it.price ?: -1 } }
                if (group.isEmpty()) continue
                item(section.name) {
                    Text(
                        "${section.label(benchmark)} (${group.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        color = if (section == Section.OVER) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(16.dp, 20.dp, 16.dp, 4.dp).semantics { heading() },
                    )
                }
                items(group, key = { it.id }) { book ->
                    BookRow(book, section == Section.OVER, open == book.id, { open = if (open == book.id) null else book.id }, { onRemove(listOf(book)) }, { editBook = book })
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
            }
            if (unsorted.isNotEmpty() && (filter == null || filter == "UNSORTED")) {
                item("unsorted") {
                    Text("Unsorted (${unsorted.size})", Modifier.padding(16.dp, 20.dp, 16.dp, 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                items(unsorted, key = { "photo${it.id}" }) { p ->
                    PhotoRow(p, { editPhoto = p }, { onRetry(p) }, { onDelete(p) })
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
    editBook?.let { b -> EditDialog(b.title, b.authorName.orEmpty(), b.kind, { editBook = null }) { onCorrect(b, it); editBook = null } }
    editPhoto?.let { p -> EditDialog(p.note, "", p.kind ?: Kind.BOOK, { editPhoto = null }) { onName(p, it); editPhoto = null } }
    if (askClear) {
        AlertDialog(
            onDismissRequest = { askClear = false }, title = { Text("Clear the list?") },
            text = { Text("All ${books.size} items are taken off the list. The app still remembers them if you scan them again. Unsorted photos stay.") },
            confirmButton = { TextButton({ askClear = false; onRemove(books) }) { Text("Clear list") } },
            dismissButton = { TextButton({ askClear = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun BenchmarkField(benchmark: Int, onChange: (Int) -> Unit) {
    var text by rememberSaveable { mutableStateOf("$benchmark") }
    OutlinedTextField(
        text, { new ->
            text = new.filter(Char::isDigit).take(5)
            text.toIntOrNull()?.let(onChange)
        },
        Modifier.fillMaxWidth().padding(16.dp, 8.dp), label = { Text("Notify me from") }, suffix = { Text("kr") }, singleLine = true,
        isError = text.isEmpty(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
private fun Note(text: String) = Text(text, Modifier.padding(16.dp, 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BookRow(book: Book, over: Boolean, open: Boolean, onToggle: () -> Unit, onRemove: () -> Unit, onEdit: () -> Unit) {
    val browser = LocalUriHandler.current
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Hide listings" else "Show listings", onClick = onToggle).padding(16.dp, 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(book.title, style = MaterialTheme.typography.titleMedium)
                book.authorName?.let { Text(it) }
                Text(if (book.kind == Kind.BOOK) book.status() else "${book.kind.label}. ${book.status()}", style = MaterialTheme.typography.bodyMedium, color = soft)
                if (!book.sure) Text("Found from the title alone. Check that it is right.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            book.price?.let {
                Text("$it kr", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = if (over) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
        }
        if (!open) return@Column
        for (l in book.listings) {
            TextButton({ browser.openUri(l.url) }, contentPadding = PaddingValues(0.dp, 8.dp)) {
                Text("${l.price?.let { "$it kr" } ?: "No price"}: ${l.title}, ${l.author}${l.year?.let { " ($it)" }.orEmpty()}", Modifier.fillMaxWidth())
            }
        }
        Text("Search", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = soft)
        val title = URLEncoder.encode(book.title, "UTF-8")
        val both = URLEncoder.encode(listOfNotNull(book.title, book.authorName).joinToString(" "), "UTF-8")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((name, url) in listOfNotNull(
                if (book.kind != Kind.BOOK) null else "Bogbasen" to "https://bogbasen.dk/search?metode=salg&titel=$title&forfatter=&isbn=&kategori=&forhandler=&soeg=true",
                "DBA" to "https://www.dba.dk/recommerce/forsale/search?q=$both",
                "eBay" to "https://www.ebay.de/sch/i.html?_nkw=$both",
                if (book.kind == Kind.MUSIC) "Discogs" to "https://www.discogs.com/search/?q=$both" else null,
                if (book.kind == Kind.GAME) "PriceCharting" to "https://www.pricecharting.com/search-products?type=prices&q=$title" else null,
                "Google" to "https://www.google.com/search?q=$both",
            )) OutlinedButton({ browser.openUri(url) }) { Text(name) }
        }
        Row(Modifier.align(Alignment.End)) {
            TextButton(onEdit) { Text("Correct") }
            TextButton(onRemove) { Text("Remove", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun PhotoRow(photo: Photo, onName: () -> Unit, onRetry: () -> Unit, onDelete: () -> Unit) {
    val picture by produceState<ImageBitmap?>(null, photo.path) {
        value = withContext(Dispatchers.IO) { runCatching { PhotoReader.upright(File(photo.path), 600).asImageBitmap() }.getOrNull() }
    }
    Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp), Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(96.dp, 128.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
            picture?.let { Image(it, "Photo of an item that was not recognised", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
        Column(Modifier.weight(1f)) {
            Text(photo.note.ifEmpty { "No text could be read" }, style = MaterialTheme.typography.titleMedium)
            Text(photo.kind?.let { "Looks like: ${it.label}" } ?: "Not recognised", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onName, contentPadding = PaddingValues(0.dp, 8.dp)) { Text("Name it yourself") }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TextButton(onRetry, contentPadding = PaddingValues(0.dp, 8.dp)) { Text("Try again") }
                TextButton(onDelete, contentPadding = PaddingValues(0.dp, 8.dp)) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditDialog(title: String, by: String, kind: Kind, onClose: () -> Unit, onSave: (Record) -> Unit) {
    var name by rememberSaveable { mutableStateOf(title) }
    var maker by rememberSaveable { mutableStateOf(by) }
    var sort by rememberSaveable { mutableStateOf(kind) }
    AlertDialog(
        onDismissRequest = onClose, title = { Text("What is it?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Title") })
                OutlinedTextField(maker, { maker = it }, label = { Text(if (sort == Kind.BOOK) "Author, needed for a price" else "Artist or maker") })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (k in Kind.entries) FilterChip(sort == k, { sort = k }, { Text(k.label) }) }
            }
        },
        confirmButton = {
            TextButton({ maker.trim().ifEmpty { null }.let { m -> onSave(Record(name.trim(), null, m, listOfNotNull(m), null, sort)) } }, enabled = name.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
