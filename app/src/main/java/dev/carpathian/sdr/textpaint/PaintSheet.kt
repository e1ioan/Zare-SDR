package dev.carpathian.sdr.textpaint

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.SpectrogramHelpMenu
import dev.carpathian.sdr.core.textpaint.*
import dev.carpathian.sdr.library.LibraryRepository
import java.util.Locale
import kotlinx.coroutines.*

private data class DrawnText(
    val text: String,
    val style: TextStyle,
    val spec: PaintSpec,
    val result: Result<TextBitmap>,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PaintSheet(
    repository: LibraryRepository,
    listeningHz: Long,
    close: () -> Unit,
    inspect: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var target by rememberSaveable { mutableStateOf(PaintTarget.WAV) }
    var style by rememberSaveable { mutableStateOf(TextStyle.BLOCK) }
    var center by rememberSaveable {
        mutableStateOf(listeningHz.takeIf { it > 0 }?.toString() ?: "")
    }
    var seconds by rememberSaveable { mutableIntStateOf(15) }
    var snr by rememberSaveable { mutableStateOf<Int?>(null) }
    var percent by remember { mutableIntStateOf(-1) }
    var saved by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    fun dismiss() {
        job?.cancel()
        close()
    }
    val spec = target.preset(style == TextStyle.SCRIPT)
    var drawn by remember { mutableStateOf<DrawnText?>(null) }
    LaunchedEffect(text, style, spec) {
        // Capture the edit before suspending. The last completed bitmap stays on screen.
        val input = text
        val inputStyle = style
        if (input.isBlank()) {
            drawn = null
        } else {
            delay(100)
            val result =
                withContext(Dispatchers.Default) {
                    try {
                        Result.success(TextRasterizer.render(input, inputStyle, spec))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
            drawn = DrawnText(input, inputStyle, spec, result)
        }
    }
    val preview = drawn?.takeIf { text.isNotBlank() && it.style == style && it.spec == spec }
    val current = preview?.takeIf { it.text == text }
    val plan =
        remember(preview, target, seconds) {
            preview?.result?.getOrNull()?.let { PaintPlan(it, target, spec, seconds) }
        }
    ModalBottomSheet(
        onDismissRequest = ::dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth()
                .height(600.dp)
                .testTag("spectrogram-text-sheet")
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Create spectrogram text",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                )
                SpectrogramHelpMenu()
            }
            if (saved != null) {
                Text("Saved to Library")
                Row {
                    Button(onClick = { inspect(checkNotNull(saved)) }) { Text("View spectrogram") }
                    TextButton(onClick = close) { Text("Done") }
                }
            } else if (percent >= 0) {
                Text("Generating · $percent%")
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = ::dismiss) { Text("Cancel") }
            } else {
                OutlinedTextField(
                    text,
                    { if (it.codePointCount(0, it.length) <= 200) text = it },
                    singleLine = true,
                    label = { Text("Text (up to 200 characters)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow {
                    for (t in PaintTarget.entries) FilterChip(
                        selected = t == target,
                        onClick = { target = t },
                        label = { Text(t.title) },
                    )
                }
                FlowRow {
                    for (s in TextStyle.entries) FilterChip(
                        selected = s == style,
                        onClick = { style = s },
                        label = { Text(if (s == TextStyle.BLOCK) "Block" else "Script") },
                    )
                }
                Preview(
                    if (text.isBlank()) null else drawn?.result?.getOrNull(),
                    current?.result?.exceptionOrNull()?.message,
                )
                if (target != PaintTarget.WAV) {
                    OutlinedTextField(
                        center,
                        { center = it },
                        singleLine = true,
                        label = { Text("IQ center (Hz)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    Text("Duration · $seconds s")
                    Slider(
                        seconds.toFloat(),
                        { seconds = Math.round(it) },
                        valueRange = 2f..60f,
                        steps = 57,
                    )
                    Text(
                        if (target == PaintTarget.RF) "Active-burst power / noise in 20 kHz"
                        else "Carrier power / noise in 20 kHz"
                    )
                    FlowRow {
                        for (db in listOf(null, 20, 12, 6, 0)) FilterChip(
                            selected = snr == db,
                            onClick = { snr = db },
                            label = {
                                Text(
                                    db?.let { if (it > 0) "+$it dB" else "0 dB" }
                                        ?: "Clean (+50 dB)"
                                )
                            },
                        )
                    }
                }
                Text(
                    if (plan != null)
                        "%.3f s · about %.2f MB · %d piece%s"
                            .format(
                                Locale.US,
                                plan.frames.toDouble() / target.rate,
                                plan.estimatedBytes / 1e6,
                                plan.pieces.size,
                                if (plan.pieces.size == 1) "" else "s",
                            )
                    else if (text.isNotBlank() && current == null) "Updating preview…" else ""
                )
                if (plan != null && target != PaintTarget.WAV && seconds < plan.minimumSeconds)
                    Text(
                        if (plan.minimumSeconds > 60)
                            "Shorten the text. It needs ${plan.minimumSeconds} s."
                        else "Choose at least ${plan.minimumSeconds} s for every piece.",
                        color = MaterialTheme.colorScheme.error,
                    )
                val hz = center.toLongOrNull()
                val validCenter = hz != null && hz in 1..1_000_000_000_000L
                if (!validCenter && target != PaintTarget.WAV)
                    Text("Enter a center frequency from 1 Hz to 1 THz.")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                FlowRow {
                    Button(
                        enabled =
                            current != null &&
                                plan != null &&
                                (target == PaintTarget.WAV ||
                                    validCenter && seconds >= plan.minimumSeconds),
                        onClick = {
                            if (job?.isActive == true || saved != null) return@Button
                            val p = plan ?: return@Button
                            val ready = current ?: return@Button
                            if (ready.text != text || ready.style != style || p.target != target)
                                return@Button
                            percent = 0
                            error = null
                            job =
                                scope.launch {
                                    try {
                                        saved =
                                            repository.savePainting(p, hz ?: 0, snr, ready.text) {
                                                percent = it
                                            }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: "Cannot save recording."
                                    } finally {
                                        percent = -1
                                    }
                                }
                        },
                    ) {
                        Text("Save")
                    }
                    TextButton(onClick = ::dismiss) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
private fun Preview(bitmap: TextBitmap?, error: String?) {
    val colors = MaterialTheme.colorScheme
    val tile = 64
    val cell = 4.dp
    Box(
        Modifier.fillMaxWidth()
            .height(88.dp)
            .background(colors.surfaceVariant)
            .testTag("spectrogram-text-preview"),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (error != null) {
            Text(error, modifier = Modifier.padding(horizontal = 8.dp), color = colors.error)
        } else if (bitmap != null) {
            LazyRow(Modifier.fillMaxWidth().testTag("spectrogram-text-ink")) {
                items((bitmap.columns + tile - 1) / tile) { index ->
                    val left = index * tile
                    val count = minOf(tile, bitmap.columns - left)
                    Canvas(Modifier.size(cell * count, cell * bitmap.rows)) {
                        val w = size.width / count
                        val h = size.height / bitmap.rows
                        for (r in 0 until bitmap.rows) for (c in 0 until count) {
                            val opacity = bitmap[r, left + c]
                            if (opacity > 0f)
                                drawRect(
                                    colors.onSurface.copy(alpha = opacity),
                                    Offset(c * w, r * h),
                                    Size(w, h),
                                )
                        }
                    }
                }
            }
        }
    }
}
