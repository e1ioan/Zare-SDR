package dev.carpathian.sdr

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.*
import dev.carpathian.sdr.core.*
import java.util.Locale
import kotlin.math.abs

/** A single thin track and round knob; no endpoint dot or vertical Material thumb. */
@Composable
internal fun ReceiverSlider(
    value: Float,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    range: ClosedFloatingPointRange<Float> = 0f..1f,
    label: String,
    onFinish: () -> Unit = {},
    enabled: Boolean = true,
) {
    val trackColor = receiverChrome(Color(0xFF40515E))
    val fillColor = receiverChrome(Color(0xFF4DD3E4))
    val knobColor = receiverChrome(Color(0xFF8BE9EC))
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    val finish by rememberUpdatedState(onFinish)
    val padding = with(LocalDensity.current) { 9.dp.toPx() }
    Canvas(
        modifier
            .heightIn(min = 44.dp)
            .semantics {
                contentDescription = label
                if (!enabled) disabled()
                progressBarRangeInfo = ProgressBarRangeInfo(value, range)
                setProgress {
                    if (!enabled) return@setProgress false
                    change(it.coerceIn(range.start, range.endInclusive))
                    finish()
                    true
                }
            }
            .focusable(enabled)
            .pointerInput(range, enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { p ->
                    change(
                        (range.start +
                                ((p.x - padding) / (size.width - 2 * padding).coerceAtLeast(1f))
                                    .coerceIn(0f, 1f) * (range.endInclusive - range.start))
                            .coerceIn(range.start, range.endInclusive)
                    )
                    finish()
                }
            }
            .pointerInput(range, enabled) {
                if (!enabled) return@pointerInput
                var dragValue = current
                detectDragGestures(
                    onDragStart = { dragValue = current },
                    onDragEnd = { finish() },
                    onDragCancel = { finish() },
                ) { event, delta ->
                    event.consume()
                    dragValue =
                        (dragValue +
                                delta.x / (size.width - 2 * padding).coerceAtLeast(1f) *
                                    (range.endInclusive - range.start))
                            .coerceIn(range.start, range.endInclusive)
                    change(dragValue)
                }
            }
    ) {
        val fraction = ((value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
        val end = Offset((size.width - padding).coerceAtLeast(padding), size.height / 2)
        val start = Offset(padding, size.height / 2)
        val knob = Offset(padding + (end.x - padding) * fraction, size.height / 2)
        drawLine(
            trackColor,
            start,
            end,
            4.dp.toPx(),
            androidx.compose.ui.graphics.StrokeCap.Round,
        )
        drawLine(
            fillColor,
            start,
            knob,
            4.dp.toPx(),
            androidx.compose.ui.graphics.StrokeCap.Round,
        )
        drawCircle(knobColor, 7.dp.toPx(), knob)
    }
}

@Composable
internal fun DigitFrequency(
    hz: Long,
    centered: Boolean,
    enabled: Boolean,
    onEntry: () -> Unit,
    onDigit: (Long) -> Unit,
) {
    val text = "%.6f".format(Locale.US, hz / 1e6)
    val whole = text.substringBefore('.')
    val decimals = text.substringAfter('.')
    val sequence = whole + "." + decimals.take(3) + " " + decimals.takeLast(3)
    val density = LocalDensity.current
    val quantum = with(density) { 18.dp.toPx() }
    val callback by rememberUpdatedState(onDigit)
    Row(
        verticalAlignment = Alignment.Bottom,
        modifier =
            Modifier.clickable(enabled = enabled, onClick = onEntry).semantics(
                mergeDescendants = true
            ) {
                contentDescription =
                    "${text} MHz. Tap to enter frequency; swipe a digit up or down to tune its place."
            },
    ) {
        var index = 0
        sequence.forEach { char ->
            if (char == ' ') {
                Spacer(Modifier.width(5.dp))
                return@forEach
            }
            val isDigit = char.isDigit()
            val digit = if (isDigit) index++ else -1
            val power =
                if (isDigit) Math.pow(10.0, (whole.length + 5 - digit).toDouble()).toLong() else 0L
            val fine = isDigit && power < 1000
            Text(
                char.toString(),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = receiverChrome(Color(0xFFF0F4FA)),
                fontSize =
                    (if (centered) {
                            if (fine) 20 else 29
                        } else {
                            if (fine) 16 else 22
                        })
                        .sp,
                modifier =
                    if (isDigit && enabled)
                        Modifier.pointerInput(power, quantum) {
                                var pixels = 0f
                                detectVerticalDragGestures(onDragStart = { pixels = 0f }) {
                                    change,
                                    amount ->
                                    change.consume()
                                    pixels -= amount
                                    val steps = (pixels / quantum).toInt()
                                    if (steps != 0) {
                                        callback(TuningGrid.digitDelta(power, steps))
                                        pixels -= steps * quantum
                                    }
                                }
                            }
                            .semantics {
                                customActions =
                                    listOf(
                                        CustomAccessibilityAction("Increase ${power} Hz") {
                                            callback(power)
                                            true
                                        },
                                        CustomAccessibilityAction("Decrease ${power} Hz") {
                                            callback(-power)
                                            true
                                        },
                                    )
                            }
                    else Modifier,
            )
        }
    }
}
