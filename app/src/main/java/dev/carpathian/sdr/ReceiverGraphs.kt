@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import dev.carpathian.sdr.channels.AppTabs
import dev.carpathian.sdr.core.BandShortcut
import dev.carpathian.sdr.core.Channel
import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.DisplayLevels
import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.KnownBands
import dev.carpathian.sdr.core.PeakBins
import dev.carpathian.sdr.core.PlotRegion
import dev.carpathian.sdr.core.ProjectedSpectrum
import dev.carpathian.sdr.core.RdsAvailability
import dev.carpathian.sdr.core.RfInterval
import dev.carpathian.sdr.core.SpectrumGuide
import dev.carpathian.sdr.core.TuningGrid
import dev.carpathian.sdr.core.WaterfallHistory
import dev.carpathian.sdr.core.WavPhase
import dev.carpathian.sdr.core.WavPlaybackState
import java.util.Locale
import kotlin.math.roundToInt

private val Cyan = Color(0xFF4DD3E4)
private val Gold = Color(0xFFE7B35B)
private val Graph = Color(0xFF07111C)

private fun isSeam(p: FrequencyProjection, hz: Double) =
    p.flankSeams.any { kotlin.math.abs(it.rf.highHz - hz) < 1e-6 }

private fun graphTicks(
    state: RadioState,
    projection: FrequencyProjection,
    step: Long,
    count: Int,
    band: BandShortcut?,
): List<Double> {
    val focus = projection.focus
    val origin = TuningGrid.origin(step, state.receiver.mode, band)
    val ticks =
        SpectrumGuide.ticks(focus.lowHz, focus.highHz, step, count, origin).map(Long::toDouble)
    if (!projection.hasFlanks) return ticks
    val edges =
        listOf(projection.visible.lowHz, projection.visible.highHz) +
            projection.flankSeams.map { it.rf.highHz }
    return (edges + ticks.filter { hz -> edges.none { kotlin.math.abs(it - hz) < 1 } }).sorted()
}

@Composable
internal fun Spectrum(
    state: RadioState,
    levels: DisplayLevels,
    viewport: FrequencyViewport,
    smoothing: Boolean,
    modifier: Modifier,
    onTransform: (Float, Float) -> Unit,
    onTune: (Int) -> Unit,
    stations: List<Channel>,
    step: Long,
    onGestureStart: () -> Unit,
    onInspect: (Float, Float) -> Unit,
    onMenu: (Float) -> Unit,
    splitFraction: Float = ReceiverPlotScale.DEFAULT_SPECTRUM,
    targeting: Boolean = false,
    currentBand: BandShortcut? = null,
    focusActions: FocusGraphActions? = null,
    projection: FrequencyProjection? = null,
    onRecallStation: ((String) -> Unit)? = null,
) {
    val guideBands =
        remember(BandDisplayState.bands, currentBand) {
            BandDisplayState.bands.sortedWith(
                compareBy<BandShortcut> { it.band.low }.thenBy { it.id != currentBand?.id }
            )
        }
    val visibleRange = ReceiverPlotScale.spectrumRange(levels.rangeDb, splitFraction)
    val gridStep = levels.rangeDb / 5f
    val chrome = receiverChrome(Cyan)
    val marker = receiverChrome(Gold)
    val background = receiverSurface(Graph, Color.Black)
    val horizontalGrid = receiverChrome(Color(0xFF283746))
    val verticalGrid = receiverChrome(Color(0xFF344957))
    val bandText = receiverChrome(Color(0xFF9AAFBF))
    val scaleText = receiverChrome(Color(0xFFA9BDCA))
    val trace = Color(LocalGraphColors.current.trace.argb)
    val currentRate by rememberUpdatedState(state.config.sampleRate)
    val currentView by rememberUpdatedState(viewport)
    val currentProjection by rememberUpdatedState(projection)
    val currentFocus by rememberUpdatedState(focusActions)
    val rfCenter by rememberUpdatedState(state.config.frequencyHz)
    val currentTransform by rememberUpdatedState(onTransform)
    val currentTune by rememberUpdatedState(onTune)
    val bins = if (smoothing) state.spectrumBins else state.bins
    val context = androidx.compose.ui.platform.LocalContext.current
    val locked by rememberUpdatedState(state.tuningLocked)
    val inspect by rememberUpdatedState(onInspect)
    val menu by rememberUpdatedState(onMenu)
    val start by rememberUpdatedState(onGestureStart)
    var plotWidth by remember { mutableIntStateOf(1) }
    var plotHeight by remember { mutableIntStateOf(1) }
    val p =
        projection
            ?: remember(state.config.frequencyHz, state.config.sampleRate, viewport) {
                FrequencyProjection.linear(
                    state.config.frequencyHz,
                    state.config.sampleRate,
                    viewport,
                )
            }
    val markerPositions =
        remember(stations, p, plotWidth) {
            stations
                .sortedBy { it.freqHz }
                .mapNotNull { station ->
                    p.pixelAt(station.freqHz.toDouble(), plotWidth.coerceAtLeast(1).toDouble())
                        ?.let { station to it.toFloat() }
                }
        }
    val density = LocalDensity.current
    val markerY = with(density) { 20.dp.toPx() }
    val markerTapRadius = with(density) { 12.dp.toPx() }
    val recallAtDown by
        rememberUpdatedState({ x: Float, y: Float ->
            val dy = y - markerY
            if (onRecallStation == null || kotlin.math.abs(dy) > markerTapRadius) null
            else
                markerPositions
                    .minByOrNull { (_, at) -> kotlin.math.abs(x - at) }
                    ?.takeIf { (_, at) ->
                        val dx = x - at
                        dx * dx + dy * dy <= markerTapRadius * markerTapRadius
                    }
                    ?.first
                    ?.id
        })
    val recall by rememberUpdatedState(onRecallStation)
    val sourceId by rememberUpdatedState(state.sourceId)
    var mark by remember { mutableStateOf<Offset?>(null) }
    var markHz by remember { mutableStateOf<Double?>(null) }
    var markRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(markRevision) {
        if (mark != null) {
            kotlinx.coroutines.delay(2000)
            mark = null
            markHz = null
        }
    }
    val gestures = remember {
        GraphGestures(
            context,
            { locked },
            { plotWidth },
            { start() },
            { x, y ->
                markRevision++
                mark = Offset(x, y)
                markHz = null
                inspect(x / plotWidth, y / plotHeight)
            },
            { fraction ->
                val p = currentProjection
                currentTune(
                    if (p == null) ((currentView.frequency(fraction) - 0.5f) * currentRate).toInt()
                    else (p.frequencyAt(fraction.toDouble()) - rfCenter).roundToInt()
                )
            },
            { zoom, pan -> currentTransform(zoom, pan) },
            { fraction -> menu(fraction) },
            focus = {
                currentFocus
                    ?.takeUnless { targeting }
                    ?.let { actions ->
                        actions.copy(
                            inspect = { hz, x, y ->
                                markRevision++
                                mark = Offset(x, y)
                                markHz = hz
                                actions.inspect(hz, x, y)
                            }
                        )
                    }
            },
            tapActionAtDown = { event ->
                val pressedSource = sourceId
                recallAtDown(event.x, event.y)?.let { id ->
                    { if (sourceId == pressedSource) recall?.invoke(id) }
                }
            },
        )
    }
    val peakBins = remember(bins) { PeakBins(bins) }
    val spectrumPath =
        remember(p, plotWidth, bins.size) {
            ProjectedSpectrum(p, p.capture, bins.size, plotWidth.coerceAtLeast(1))
        }
    val line = remember { Path() }
    val fill = remember { Path() }
    val fillBrush =
        remember(trace) {
            Brush.verticalGradient(listOf(trace.copy(alpha = .25f), trace.copy(alpha = .03f)))
        }
    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged {
                plotWidth = it.width
                plotHeight = it.height
            }
            .semantics {
                contentDescription =
                    "Frequency spectrum. Hold for frequency actions, RF gain, squelch and display."
            }
            .pointerInteropFilter { gestures.touch(it) }
    ) {
        drawRect(background)
        val decoration = ((p.zoom - 1) / .3).coerceIn(0.0, 1.0).toFloat()
        if (p.hasFlanks)
            p.segments
                .filter { it.region != PlotRegion.FOCUS }
                .forEach { flank ->
                    drawRect(
                        chrome.copy(alpha = .045f * decoration),
                        Offset((flank.left * size.width).toFloat(), 0f),
                        androidx.compose.ui.geometry.Size(
                            ((flank.right - flank.left) * size.width).toFloat(),
                            size.height,
                        ),
                    )
                }
        mark?.let { position ->
            val markX =
                markHz?.let { p.pixelAt(it, size.width.toDouble())?.toFloat() }
                    ?: position.x.takeIf { markHz == null }
            markX?.let { drawLine(chrome, Offset(it, 0f), Offset(it, size.height)) }
            drawLine(chrome, Offset(0f, position.y), Offset(size.width, position.y))
        }
        for (i in 1..kotlin.math.ceil(visibleRange / gridStep).toInt()) {
            val y = size.height * (1f - i * gridStep / visibleRange)
            if (y <= 0f || y >= size.height) continue
            drawLine(horizontalGrid, Offset(0f, y), Offset(size.width, y))
        }
        val low = p.visible.lowHz
        val high = p.visible.highHz
        fun x(hz: Double) = p.pixelAt(hz.coerceIn(low, high), size.width.toDouble())!!.toFloat()
        val label =
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 9.sp.toPx()
                color = bandText.toArgb()
            }
        var shadedRight = 0f
        var labelRight = Float.NEGATIVE_INFINITY
        guideBands.forEach { shortcut ->
            val band = shortcut.band
            if (band.low >= high || band.high <= low) return@forEach
            val l = x(maxOf(low, band.low.toDouble()))
            val r = x(minOf(high, band.high.toDouble()))
            val left = maxOf(l, shadedRight)
            if (r > left) {
                drawRect(
                    chrome.copy(alpha = 0.12f),
                    Offset(left, 0f),
                    androidx.compose.ui.geometry.Size(r - left, 16.dp.toPx()),
                )
                shadedRight = r
            }
            if (l + 3 >= labelRight) {
                drawContext.canvas.nativeCanvas.drawText(band.label, l + 3, 11.dp.toPx(), label)
                labelRight = l + 3 + label.measureText(band.label) + 4.dp.toPx()
            }
        }
        graphTicks(
                state,
                p,
                step,
                (size.width * (if (p.hasFlanks) .7f else 1f) / maxOf(70.dp.toPx(), 64.sp.toPx()))
                    .toInt()
                    .coerceIn(2, 10),
                currentBand,
            )
            .forEach { hz ->
                if (isSeam(p, hz)) return@forEach
                val at = x(hz)
                drawLine(verticalGrid, Offset(at, 16.dp.toPx()), Offset(at, size.height))
            }
        var lastLabel = -1000f
        markerPositions.forEach { (station, at) ->
            drawLine(
                chrome.copy(alpha = 0.7f),
                Offset(at, 18.dp.toPx()),
                Offset(at, size.height),
                strokeWidth = 1.dp.toPx(),
            )
            drawCircle(chrome, 3.dp.toPx(), Offset(at, markerY))
            label.color = chrome.toArgb()
            val text = station.name.take(16)
            val left = at.coerceAtMost((size.width - label.measureText(text)).coerceAtLeast(0f))
            if (left > lastLabel + 6.dp.toPx()) {
                drawContext.canvas.nativeCanvas.drawText(text, left, 32.dp.toPx(), label)
                lastLabel = left + label.measureText(text)
            }
        }
        val tunedHz = state.config.frequencyHz.toDouble() + state.channelOffsetHz
        val channelX =
            if (projection == null) size.width / 2
            else p.pixelAt(tunedHz, size.width.toDouble())?.toFloat()
        if (!targeting) {
            val halfWidth = state.receiver.bandwidthHz / 2.0
            val side =
                if (state.receiver.mode == DemodMode.USB) 1
                else if (state.receiver.mode == DemodMode.LSB) -1 else 0
            val bandCenter = tunedHz + side * halfWidth
            RfInterval(bandCenter - halfWidth, bandCenter + halfWidth).intersect(p.visible)?.let {
                interval ->
                val l = x(interval.lowHz)
                val r = x(interval.highHz)
                drawRect(
                    marker.copy(alpha = .22f),
                    Offset(l, 0f),
                    androidx.compose.ui.geometry.Size(r - l, size.height),
                )
            }
        }
        line.reset()
        fill.reset()
        var started = false
        var firstX = 0f
        var lastX = 0f
        var lastY = 0f
        val strokeWidth = 1.dp.toPx()
        fun flush() {
            if (!started) return
            if (firstX == lastX) {
                // A finite isolated bin must remain visible even beside invalid measurements.
                drawCircle(trace, strokeWidth / 2, Offset(lastX, lastY))
            } else {
                fill.lineTo(lastX, size.height)
                fill.lineTo(firstX, size.height)
                fill.close()
                drawPath(fill, fillBrush)
                drawPath(
                    line,
                    trace,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = strokeWidth),
                )
            }
            line.reset()
            fill.reset()
            started = false
        }
        for (i in 0 until spectrumPath.size) {
            val db = spectrumPath.levelAt(peakBins, i)
            if (!db.isFinite()) {
                flush()
                continue
            }
            val at = spectrumPath.xAt(i) * size.width
            val y = (1 - (db - levels.floorDb) / visibleRange).coerceIn(0f, 1f) * size.height
            if (!started) {
                line.moveTo(at, y)
                fill.moveTo(at, y)
                firstX = at
                started = true
            } else {
                line.lineTo(at, y)
                fill.lineTo(at, y)
            }
            lastX = at
            lastY = y
        }
        flush()
        if (p.hasFlanks)
            p.flankSeams.forEach { segment ->
                val at = (segment.right * size.width).toFloat()
                drawLine(
                    chrome.copy(alpha = .45f * decoration),
                    Offset(at, 0f),
                    Offset(at, size.height),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        // Opaque label backing keeps the trace/fill away from the dB readout.
        label.color = scaleText.toArgb()
        label.textSize = 9.sp.toPx()
        for (i in 1..kotlin.math.ceil(visibleRange / gridStep).toInt()) {
            val y = size.height * (1f - i * gridStep / visibleRange)
            if (y <= 0f || y >= size.height) continue
            val text = "%.0f".format(Locale.US, levels.floorDb + gridStep * i)
            val w = label.measureText(text) + 6.dp.toPx()
            drawRect(
                background.copy(alpha = .9f),
                Offset(0f, y - 10.sp.toPx()),
                androidx.compose.ui.geometry.Size(w, 12.sp.toPx()),
            )
            drawContext.canvas.nativeCanvas.drawText(text, 2.dp.toPx(), y - 1.dp.toPx(), label)
        }
        if (!targeting && channelX != null)
            drawLine(
                marker,
                Offset(channelX, 0f),
                Offset(channelX, size.height),
                strokeWidth = 1.dp.toPx(),
            )
    }
}

/** Separate measured strip below the graph floor: the trace cannot cover these labels. */
@Composable
internal fun SpectrumAxis(
    state: RadioState,
    viewport: FrequencyViewport,
    step: Long,
    modifier: Modifier,
    currentBand: BandShortcut? = null,
    projection: FrequencyProjection? = null,
) {
    val background = receiverSurface(Graph, Color.Black)
    val grid = receiverChrome(Color(0xFF344957))
    val textColor = receiverChrome(Color(0xFFB9CAD6))
    Canvas(modifier.clipToBounds()) {
        drawRect(background)

        val p =
            projection
                ?: FrequencyProjection.linear(
                    state.config.frequencyHz,
                    state.config.sampleRate,
                    viewport,
                )
        val center = (p.focus.lowHz + p.focus.highHz) / 2
        val span = p.focus.widthHz
        val paint =
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 10.sp.toPx()
                color = textColor.toArgb()
            }
        var previousRight = -1000f
        graphTicks(
                state,
                p,
                step,
                (size.width * (if (p.hasFlanks) .7f else 1f) / maxOf(70.dp.toPx(), 64.sp.toPx()))
                    .toInt()
                    .coerceIn(2, 10),
                currentBand,
            )
            .forEach { hz ->
                val at = p.pixelAt(hz, size.width.toDouble())!!.toFloat()
                val fade =
                    if (isSeam(p, hz)) ((p.zoom - 1) / .3).coerceIn(0.0, 1.0).toFloat() else 1f
                drawLine(grid.copy(alpha = fade), Offset(at, 0f), Offset(at, 4.dp.toPx()))
                val text =
                    (if (state.receiver.mode == DemodMode.NFM && center in 446000000.0..446200000.0)
                            "%.5f"
                        else if (span < 10000) "%.6f" else "%.3f")
                        .format(Locale.US, hz / 1e6)
                val left =
                    (at - paint.measureText(text) / 2).coerceIn(
                        0f,
                        (size.width - paint.measureText(text)).coerceAtLeast(0f),
                    )
                if (left >= previousRight + 4.dp.toPx()) {
                    paint.alpha = (255 * fade).toInt()
                    drawContext.canvas.nativeCanvas.drawText(
                        text,
                        left,
                        5.dp.toPx() - paint.fontMetrics.ascent,
                        paint,
                    )
                    previousRight = left + paint.measureText(text)
                }
            }
    }
}
