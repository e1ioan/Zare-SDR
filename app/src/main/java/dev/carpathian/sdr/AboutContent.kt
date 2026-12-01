package dev.carpathian.sdr

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val projectAddress = "github.com/e1ioan/Zare-SDR"

@Composable
internal fun AboutContent(fullscreen: Boolean = false) {
    val context = LocalContext.current
    var licences by rememberSaveable { mutableStateOf(false) }
    var document by rememberSaveable { mutableStateOf<String?>(null) }
    var issue by remember { mutableStateOf("") }

    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("Zare") }
            append(" ${BuildConfig.VERSION_NAME}")
        },
        style = MaterialTheme.typography.titleLarge,
    )
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append("ZAH-reh, /ˈza.re/") }
            append(": Romanian for ")
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("horizon") }
            append(
                ", the far line where the sky meets the land, and everything that lies just beyond it."
            )
        }
    )
    Text("A software-defined radio receiver for Android.")
    Column {
        Text("© 2026 Ioan Ghip")
        Text("Free software under GPL-3.0-or-later.")
    }
    TextButton(
        onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, "https://$projectAddress".toUri()))
                issue = ""
            } catch (_: ActivityNotFoundException) {
                issue = "Open $projectAddress in your browser."
            }
        }
    ) {
        Text(
            buildAnnotatedString {
                append("Source code and other builds:\n")
                withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) {
                    append(projectAddress)
                }
            }
        )
    }
    if (issue.isNotEmpty()) Text(issue)
    TextButton(onClick = { licences = true }) { Text("Third-party licences ›") }
    TextButton(onClick = { document = "privacy.txt" }) { Text("Privacy policy ›") }

    val path = document
    when {
        path != null -> {
            val pages by
                produceState<List<String>?>(null, path) {
                    value =
                        withContext(Dispatchers.IO) {
                            context.assets.open(path).bufferedReader().useLines { lines ->
                                lines.chunked(20).map { it.joinToString("\n") }.toList()
                            }
                        }
                }
            ReceiverPanel(
                if (licences) path.substringAfterLast('/') else "Privacy policy",
                fullscreen,
                { document = null },
                scrollable = false,
                fullWindow = true,
                dismissLabel = if (licences) "Back" else "Close",
            ) {
                SelectionContainer {
                    LazyColumn(Modifier.fillMaxSize()) {
                        val content = pages
                        if (content == null) item { Text("Loading…") }
                        else items(content) { Text(it) }
                    }
                }
            }
        }
        licences -> {
            val files = remember {
                context.assets.list("licenses").orEmpty().sortedBy { it.lowercase() }
            }
            ReceiverPanel(
                "Third-party licences",
                fullscreen,
                { licences = false },
                scrollable = false,
                fullWindow = true,
            ) {
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        TextButton(onClick = { document = "licenses/NOTICE.md" }) {
                            Text("Third-party notices")
                        }
                    }
                    items(files.filter { it != "NOTICE.md" }) { name ->
                        TextButton(onClick = { document = "licenses/$name" }) { Text(name) }
                    }
                }
            }
        }
    }
}
