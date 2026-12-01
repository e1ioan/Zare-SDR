package dev.carpathian.sdr

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.core.foxhunt.*
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal class FoxActions(
    val back: () -> Unit,
    val start: () -> Unit,
    val mark: () -> Unit,
    val map: () -> Unit,
    val newSweep: () -> Unit,
    val tone: () -> Unit,
    val night: () -> Unit,
    val sniffer: () -> Unit,
    val offset: () -> Unit,
    val help: () -> Unit,
    val closeGuide: (Boolean) -> Unit,
    val stepDown: () -> Unit,
    val dismissMessage: () -> Unit,
    val place: (String) -> Unit,
    val placed: (GeoPoint) -> Unit,
    val undo: () -> Unit,
    val delete: (String) -> Unit,
    val clear: () -> Unit,
    val confirmClear: (Boolean) -> Unit,
    val newHunt: () -> Unit,
    val selectHunt: (String) -> Unit,
    val requestPrecise: () -> Unit,
    val requestApproximate: () -> Unit,
)

/** Widest level the readout shows; reserves its width so digits never shift the layout. */
private const val LEVEL_WIDEST = "-188.8"

/** Tabular figures keep every digit the same width. */
private val LEVEL_DIGITS = TextStyle(fontFeatureSettings = "tnum")

internal fun foxFrequency(hz: Long) = "%.4f MHz".format(Locale.US, hz / 1e6)

internal fun foxDistance(m: Double) =
    if (m < 1000) "${(m / 10).roundToInt() * 10} m" else "%.1f km".format(Locale.US, m / 1000)

internal fun foxFixText(fix: FixResult?, marks: Int): String =
    when (fix) {
        null -> if (marks == 0) "No marks yet" else "Marks need a location to be used on the map"
        is FixResult.Estimate ->
            (if (fix.approximate) "Two-bearing crossing" else "Estimate from ${fix.used.size} bearings") +
                " · within about ${foxDistance(fix.semiMajorM)}" +
                (if (fix.rejected.isNotEmpty()) " · ${fix.rejected.size} set aside" else "")
        is FixResult.Problem ->
            when (fix.problem) {
                FixProblem.TOO_FEW -> "Move sideways for another bearing"
                FixProblem.SAME_SITE -> "Bearings were taken from the same place — move farther"
                FixProblem.NEARLY_PARALLEL -> "Bearings are nearly parallel — move sideways"
                FixProblem.BEHIND -> "Bearings only cross behind you — check for a back lobe"
                FixProblem.INCONSISTENT -> "Bearings disagree — take another mark elsewhere"
                FixProblem.AMBIGUOUS -> "Three bearings disagree — a fourth will decide"
                FixProblem.TOO_FAR -> "Crossing is too far away to trust"
            }
    }

@Composable
private fun FoxButton(
    text: String,
    onClick: () -> Unit,
    palette: FoxPalette,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    description: String = text,
) {
    val colors =
        if (primary)
            ButtonDefaults.buttonColors(
                containerColor = palette.lit,
                contentColor = palette.background,
                disabledContainerColor = palette.muted.copy(alpha = .3f),
                disabledContentColor = palette.muted,
            )
        else
            ButtonDefaults.outlinedButtonColors(
                contentColor = palette.text,
                disabledContentColor = palette.muted,
            )
    val content: @Composable RowScope.() -> Unit = {
        Text(text, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    val m = modifier.semantics { contentDescription = description }
    // Tighter side padding so three labels fit a phone row on one line at normal text size.
    val padding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
    if (primary) Button(onClick, m, enabled, colors = colors, contentPadding = padding, content = content)
    else
        OutlinedButton(
            onClick,
            m,
            enabled,
            colors = colors,
            border = androidx.compose.foundation.BorderStroke(1.dp, if (enabled) palette.text else palette.muted),
            contentPadding = padding,
            content = content,
        )
}

@Composable
internal fun FoxHuntContent(
    view: FoxView,
    page: String,
    night: Boolean,
    toneOn: Boolean,
    sniffer: Boolean,
    offsetMode: Boolean,
    guide: Boolean,
    message: String?,
    pendingPlacement: String?,
    placingMarkId: String?,
    hunts: List<FoxHunt>,
    confirmClear: Boolean,
    actions: FoxActions,
) {
    val palette = foxPalette(night)
    LaunchedEffect(message) {
        if (message != null) {
            delay(3500)
            actions.dismissMessage()
        }
    }
    Surface(Modifier.fillMaxSize(), color = palette.background, contentColor = palette.text) {
        Column(
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            FoxHeader(view, page, night, palette, actions)
            if (page == "map") FoxMapPage(view, placingMarkId, hunts, palette, actions, Modifier.weight(1f))
            else FoxRingPage(view, sniffer, toneOn, offsetMode, pendingPlacement, palette, actions, Modifier.weight(1f))
            // Reserved slot: a message appearing or clearing never resizes the page or the ring.
            Text(
                message.orEmpty(),
                Modifier.fillMaxWidth().padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = palette.accent,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                minLines = 1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (guide) FoxGuide(palette, actions.closeGuide)
    if (confirmClear)
        AlertDialog(
            onDismissRequest = { actions.confirmClear(false) },
            title = { Text("Clear this hunt?") },
            text = { Text("All marks of this hunt are deleted from the phone.") },
            confirmButton = { TextButton(onClick = { actions.confirmClear(true) }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { actions.confirmClear(false) }) { Text("Keep") } },
        )
}

@Composable
private fun FoxHeader(
    view: FoxView,
    page: String,
    night: Boolean,
    palette: FoxPalette,
    actions: FoxActions,
) {
    val compass =
        when {
            !view.compassAvailable -> "No compass"
            view.heading == null -> "Compass waiting"
            else ->
                "Compass " +
                    when (view.heading.quality) {
                        HeadingQuality.GOOD -> "good"
                        HeadingQuality.LOW -> "low"
                        HeadingQuality.UNRELIABLE -> "unreliable"
                    } +
                    (if (view.heading.trueNorth) "" else " · magnetic")
        }
    // Row 1 keeps the frequency clear of controls; only Back, Night and Help share it. Tone lives
    // with the sweep buttons. Row 2 is a fixed two-line status at full width, so gain and compass
    // text never truncate on a phone and never change the header height while they update.
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = actions.back, modifier = Modifier.semantics { contentDescription = if (page == "map") "Back to ring" else "Close fox hunt" }) {
                Text("←", fontSize = 22.sp, color = palette.text)
            }
            Text(
                foxFrequency(view.targetHz),
                Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                // Wraps (never ellipsizes) only at the largest font scales.
                maxLines = 2,
            )
            TextButton(
                onClick = actions.night,
                modifier = Modifier.semantics { contentDescription = if (night) "Night mode on, turn off" else "Night mode off, turn on" },
            ) {
                // The red-on-black screen itself shows the state; the glyph only marks the control.
                Text(if (night) "☾ On" else "☾", fontSize = 18.sp, color = palette.text, maxLines = 1)
            }
            TextButton(onClick = actions.help, modifier = Modifier.semantics { contentDescription = "Fox hunt help" }) {
                Text("?", fontSize = 18.sp, color = palette.text)
            }
        }
        Text(
            listOf(view.gainLabel, compass + if (!view.calibrated) " · mount uncalibrated" else "").joinToString("\n"),
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FoxReadout(view: FoxView, palette: FoxPalette) {
    val level = view.levelDbfs?.let { "%.1f".format(Locale.US, it) } ?: "—"
    val change =
        view.changeDb?.let {
            when {
                it >= 0.5f -> "▲ %.0f dB".format(Locale.US, it)
                it <= -0.5f -> "▼ %.0f dB".format(Locale.US, -it)
                else -> "steady"
            }
        } ?: "change unknown"
    Column(
        Modifier.fillMaxWidth().semantics {
            contentDescription = "Level ${view.levelDbfs?.let { "${it.roundToInt()} dBFS" } ?: "unknown"}, $change over two seconds"
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Box(contentAlignment = Alignment.CenterEnd) {
                // Invisible widest value reserves the width; the live value is right-aligned in it.
                Text(LEVEL_WIDEST, fontSize = 44.sp, fontWeight = FontWeight.Bold, style = LEVEL_DIGITS, color = Color.Transparent, maxLines = 1)
                Text(level, fontSize = 44.sp, fontWeight = FontWeight.Bold, style = LEVEL_DIGITS, color = palette.text, maxLines = 1)
            }
            Text(" dBFS", fontSize = 18.sp, color = palette.muted, modifier = Modifier.padding(bottom = 8.dp))
        }
        Text("$change · 2 s", style = MaterialTheme.typography.titleMedium, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FoxSniffer(view: FoxView, palette: FoxPalette, modifier: Modifier) {
    val fraction = view.snifferFraction
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text("Sniffer", style = MaterialTheme.typography.titleMedium, color = palette.muted)
        Box(
            Modifier.fillMaxWidth()
                .height(72.dp)
                .border(2.dp, palette.text, RoundedCornerShape(8.dp))
                .padding(4.dp)
                .semantics { contentDescription = "Sniffer level ${fraction?.let { "${(it * 100).roundToInt()} percent" } ?: "unknown"}" }
        ) {
            if (fraction != null)
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceAtLeast(0.02f)).background(palette.lit, RoundedCornerShape(5.dp)))
        }
        Text(
            "Walk toward a rising bar and pitch. The scale adapts, so a full bar means the strongest recently heard.",
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
        )
    }
}

@Composable
private fun FoxRingPage(
    view: FoxView,
    sniffer: Boolean,
    toneOn: Boolean,
    offsetMode: Boolean,
    pendingPlacement: String?,
    palette: FoxPalette,
    actions: FoxActions,
    modifier: Modifier,
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val sweep = view.sweep
    val beam = sweep?.beam as? BeamResult.Beam
    val ringDescription =
        buildString {
            append("Direction ring")
            view.heading?.let { append(", antenna at ${it.azimuthDeg.roundToInt()} degrees") }
            sweep?.let { append(", ${(it.coverage * 100).roundToInt()} percent swept") }
            beam?.let { append(", strongest near ${it.azimuthDeg.roundToInt()} degrees") }
            view.estimate?.let { append(", estimate at ${it.first.roundToInt()} degrees, ${foxDistance(it.second)}") }
        }
    val visual: @Composable (Modifier) -> Unit = { m ->
        if (sniffer) FoxSniffer(view, palette, m)
        else
            FoxHuntRing(
                sweep,
                view.ghost,
                view.heading?.azimuthDeg,
                view.estimate?.first?.takeIf { view.heading != null },
                view.trueNorth,
                palette,
                ringDescription,
                m,
            )
    }
    val controls: @Composable ColumnScope.() -> Unit = {
        // Fixed slots first, so nothing above the buttons changes height while readings update.
        Text(
            view.hint.text,
            Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.titleMedium,
            color = palette.accent,
            textAlign = TextAlign.Center,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        FoxReadout(view, palette)
        val details =
            listOfNotNull(
                sweep?.let { "${(it.coverage * 100).roundToInt()}% swept" },
                beam?.let {
                    "beam ${it.azimuthDeg.roundToInt()}°${if (view.trueNorth) "" else " mag"} · ${it.widthDeg.roundToInt()}° wide" +
                        if (it.broad) " (broad)" else ""
                },
                view.lagSeconds?.let { "pairing lag ${(it * 1000).roundToInt()} ms" },
                if (offsetMode) "offset measure" else null,
            )
        Text(
            details.joinToString(" · "),
            Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
            textAlign = TextAlign.Center,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        // The estimate line is reserved for as long as the hunt has an estimate; the arrow
        // distance itself depends on a current phone fix and may come and go.
        if (view.fix is FixResult.Estimate)
            Text(
                view.estimate?.let { (bearing, distance) ->
                    "Estimate ${bearing.roundToInt()}° true · ${foxDistance(distance)}" +
                        (view.estimateRadiusM?.let { " (±${foxDistance(it)})" } ?: "") +
                        if (view.heading == null) " · compass stale" else ""
                } ?: "Estimate on the map · no current location for the arrow",
                Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (view.estimate != null) FontWeight.Bold else FontWeight.Normal,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        // Buttons in a row share one height: a wrapped label grows the row, not one button.
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FoxButton(
                "MARK",
                actions.mark,
                palette,
                Modifier.weight(1f).fillMaxHeight().heightIn(min = 72.dp),
                enabled = view.canMark,
                primary = true,
                description = if (view.canMark) "Mark the direction the antenna points" else "Mark unavailable: ${view.hint.text}",
            )
            FoxButton("MAP", actions.map, palette, Modifier.weight(1f).fillMaxHeight().heightIn(min = 72.dp), primary = true, description = "Open the map of marks")
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // Start radio takes New sweep's place: a stopped receiver has nothing to sweep.
            if (!view.running) FoxButton("Start radio", actions.start, palette, Modifier.weight(1f).fillMaxHeight())
            else FoxButton("New sweep", actions.newSweep, palette, Modifier.weight(1f).fillMaxHeight())
            FoxButton(if (sniffer) "Ring" else "Sniffer", actions.sniffer, palette, Modifier.weight(1f).fillMaxHeight())
            FoxButton(
                if (toneOn) "♪ Tone on" else "♪ Tone off",
                actions.tone,
                palette,
                Modifier.weight(1f).fillMaxHeight(),
                description = if (toneOn) "Tone on, turn off" else "Tone off, turn on",
            )
        }
        // Occasional cards go below the buttons: appearing never moves a control.
        if (view.overload != OverloadState.NONE) FoxCloseRange(view, offsetMode, palette, actions)
        if (pendingPlacement != null)
            FoxButton("Place my observation point on the map", { actions.place(pendingPlacement) }, palette, Modifier.fillMaxWidth())
        if (view.location.access != FoxLocationAccess.PRECISE)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (view.location.access == FoxLocationAccess.NONE) "Location is optional; without it, place marks by hand."
                    else "Approximate location only — marks may be too close to separate.",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                TextButton(onClick = view.location.requestPrecise) { Text("Use precise", color = palette.text) }
            }
        else
            Text(view.location.status, style = MaterialTheme.typography.bodySmall, color = palette.muted, minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (landscape)
        BoxWithConstraints(modifier.fillMaxSize()) {
            // Square ring at full height, but never so wide that the controls lose their column.
            val ring = minOf(maxHeight, maxWidth * 0.55f)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.fillMaxHeight().width(ring), contentAlignment = Alignment.Center) { visual(Modifier.size(ring)) }
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp), content = controls)
            }
        }
    else
        BoxWithConstraints(modifier.fillMaxSize()) {
            val viewport = maxHeight
            // Scrolls only when even the minimum ring and the controls cannot share the screen.
            Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                FoxFitColumn(viewport, visual, controls)
            }
        }
}

/**
 * Portrait ring page. The controls take their natural height first; the square ring gets the
 * height that is left, between [FOX_RING_MIN] and the page width. Everything fits on one screen
 * whenever that is possible, so nothing is pushed below the bottom or under the header.
 */
@Composable
private fun FoxFitColumn(
    viewport: androidx.compose.ui.unit.Dp,
    visual: @Composable (Modifier) -> Unit,
    controls: @Composable ColumnScope.() -> Unit,
) {
    androidx.compose.ui.layout.Layout(
        contents =
            listOf<@Composable () -> Unit>(
                { visual(Modifier.fillMaxSize()) },
                { Column(verticalArrangement = Arrangement.spacedBy(6.dp), content = controls) },
            )
    ) { (ringParts, controlParts), constraints ->
        val width = constraints.maxWidth
        val gap = 6.dp.roundToPx()
        val panel = controlParts.first().measure(androidx.compose.ui.unit.Constraints(minWidth = width, maxWidth = width))
        val ring =
            (viewport.roundToPx() - panel.height - gap)
                .coerceAtMost(minOf(width, FOX_RING_MAX.roundToPx()))
                .coerceAtLeast(minOf(width, FOX_RING_MIN.roundToPx()))
        val dial = ringParts.first().measure(androidx.compose.ui.unit.Constraints.fixed(ring, ring))
        layout(width, ring + gap + panel.height) {
            dial.place((width - ring) / 2, 0)
            panel.place(0, ring + gap)
        }
    }
}

private val FOX_RING_MIN = 160.dp
private val FOX_RING_MAX = 480.dp

@Composable
private fun FoxCloseRange(view: FoxView, offsetMode: Boolean, palette: FoxPalette, actions: FoxActions) {
    Column(
        Modifier.fillMaxWidth().border(1.dp, palette.accent, RoundedCornerShape(8.dp)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (val step = view.gainStep) {
            is GainStep.Unavailable -> {
                Text("Very strong signal. ${step.reason}.", color = palette.text)
                Text("Try Sniffer, measure off-channel, or add an attenuator.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
            }
            else -> {
                val label = if (step is GainStep.Indexed) step.label else (step as GainStep.Controls).label
                Text("Too strong — step down?", fontWeight = FontWeight.Bold, color = palette.text)
                FoxButton("Step down: $label", actions.stepDown, palette, Modifier.fillMaxWidth(), enabled = view.running && !view.settling)
            }
        }
        if (view.offsetAvailable || offsetMode)
            FoxButton(
                if (offsetMode) "Measure on channel" else "Measure off-channel (skirt)",
                actions.offset,
                palette,
                Modifier.fillMaxWidth(),
                description = if (offsetMode) "Measure on the channel again" else "Measure one channel width off the signal, without retuning",
            )
    }
}

@Composable
private fun FoxMapPage(
    view: FoxView,
    placingMarkId: String?,
    hunts: List<FoxHunt>,
    palette: FoxPalette,
    actions: FoxActions,
    modifier: Modifier,
) {
    val hunt = view.hunt
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            var open by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { open = true }, enabled = hunts.isNotEmpty()) {
                    Text(
                        hunt?.let { "Hunt from ${time.format(Date(it.createdUtcMillis))} · ${it.marks.size} marks" } ?: "New hunt",
                        color = palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    hunts.forEach { h ->
                        DropdownMenuItem(
                            text = { Text("${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(h.createdUtcMillis))} · ${h.marks.size} marks") },
                            onClick = {
                                open = false
                                actions.selectHunt(h.id)
                            },
                        )
                    }
                }
            }
            TextButton(onClick = actions.newHunt) { Text("New hunt", color = palette.text) }
        }
        Text(foxFixText(view.fix, hunt?.marks?.size ?: 0), style = MaterialTheme.typography.titleSmall, color = palette.accent)
        FoxHuntMap(
            hunt,
            view.fix,
            view.location.fix?.takeIf { it.current() },
            placingMarkId != null,
            actions.placed,
            Modifier.fillMaxWidth().weight(1f),
        )
        val marks = hunt?.marks.orEmpty()
        Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
            marks.forEachIndexed { i, m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "#${i + 1} ${m.bearingDeg.roundToInt()}°${if (m.trueNorth) "" else " mag"} · " +
                            (m.position?.let { if (m.manualPosition) "placed" else "±${foxDistance(m.positionAccuracyM ?: 0.0)}" } ?: "no location") +
                            " · ${time.format(Date(m.utcMillis))}",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                    )
                    if (m.trueNorth)
                        TextButton(onClick = { actions.place(m.id) }) {
                            Text(if (m.position == null) "Place" else "Move", color = palette.text)
                        }
                    TextButton(
                        onClick = { actions.delete(m.id) },
                        modifier = Modifier.semantics { contentDescription = "Delete mark ${i + 1}" },
                    ) {
                        Text("Delete", color = palette.text)
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FoxButton("Undo last", actions.undo, palette, Modifier.weight(1f), enabled = marks.isNotEmpty())
            FoxButton("Clear hunt", actions.clear, palette, Modifier.weight(1f), enabled = marks.isNotEmpty())
        }
        Text(
            "Marks and their locations stay on this phone. They are not in settings backups.",
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
        )
    }
}

private val GUIDE =
    listOf(
        "Mount the phone" to
            "Fix the phone flat, screen up, on the antenna boom with the top of the phone toward the antenna front. The needle shows where the antenna points.",
        "Sweep with steady gain" to
            "Turn slowly through a full circle at about walking pace. Keep the gain fixed during a sweep; the ring lights where the signal is strongest.",
        "Mark from two places" to
            "Hold on the strongest direction and press MARK. Then move well sideways and mark again. The map shows where the bearings cross.",
    )

@Composable
private fun FoxGuide(palette: FoxPalette, close: (Boolean) -> Unit) {
    var index by remember { mutableIntStateOf(0) }
    AlertDialog(
        onDismissRequest = { close(false) },
        title = { Text("${index + 1}/3 · ${GUIDE[index].first}") },
        text = { Text(GUIDE[index].second) },
        confirmButton = {
            TextButton(onClick = { if (index < GUIDE.lastIndex) index++ else close(true) }) {
                Text(if (index < GUIDE.lastIndex) "Next" else "Got it")
            }
        },
        dismissButton = { TextButton(onClick = { close(true) }) { Text("Don't show again") } },
        containerColor = if (palette.background == androidx.compose.ui.graphics.Color.Black) palette.background else AlertDialogDefaults.containerColor,
        titleContentColor = palette.text,
        textContentColor = palette.text,
    )
}
