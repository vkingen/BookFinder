package dk.magicfinder.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dk.magicfinder.Book
import dk.magicfinder.Section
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
    !done -> "Checking price"
    price == null -> "No listing by this author on Bogbasen"
    listings.count { it.price != null } == 1 -> "1 asking price"
    else -> "Middle of ${listings.count { it.price != null }} asking prices"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    books: List<Book>, benchmark: Int, ready: Boolean,
    onBenchmark: (Int) -> Unit, onScan: () -> Unit, onRemove: (List<Book>) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf<Long?>(null) }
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
                    Text("Scan books", style = MaterialTheme.typography.titleMedium)
                }
            }
        },
    ) { inner ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = inner) {
            item {
                BenchmarkField(benchmark, onBenchmark)
                if (!ready) Note("Preparing the list of Bogbasen listings. This happens once and takes a moment. You can scan meanwhile.")
                if (books.isEmpty()) Note("Scan a shelf, a pile or a cover. Books you scan are listed here, with prices as they are found.")
            }
            val sections = books.groupBy { it.section(benchmark) }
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
                    BookRow(book, section == Section.OVER, open == book.id, { open = if (open == book.id) null else book.id }, { onRemove(listOf(book)) })
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
    if (askClear) {
        AlertDialog(
            onDismissRequest = { askClear = false }, title = { Text("Clear the list?") },
            text = { Text("All ${books.size} scanned books are removed from the app.") },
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
private fun BookRow(book: Book, over: Boolean, open: Boolean, onToggle: () -> Unit, onRemove: () -> Unit) {
    val browser = LocalUriHandler.current
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Hide listings" else "Show listings", onClick = onToggle).padding(16.dp, 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(book.title, style = MaterialTheme.typography.titleMedium)
                book.authorName?.let { Text(it) }
                Text(book.status(), style = MaterialTheme.typography.bodyMedium, color = soft)
                if (!book.sure) Text("Found from the title alone. Check the author.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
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
            for ((name, url) in listOf(
                "Bogbasen" to "https://bogbasen.dk/search?metode=salg&titel=$title&forfatter=&isbn=&kategori=&forhandler=&soeg=true",
                "DBA" to "https://www.dba.dk/recommerce/forsale/search?q=$both",
                "eBay" to "https://www.ebay.de/sch/i.html?_nkw=$both",
                "Google" to "https://www.google.com/search?q=$both+brugt+bog",
            )) OutlinedButton({ browser.openUri(url) }) { Text(name) }
        }
        TextButton(onRemove, Modifier.align(Alignment.End)) { Text("Remove", color = MaterialTheme.colorScheme.error) }
    }
}
