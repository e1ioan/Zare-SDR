package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.core.decoders.ism.IsmSensor
import java.util.Locale

/** The table clears history on gaps; never connect separate source segments. */
@Composable
internal fun SensorHistory(sensor: IsmSensor?) {
    if (sensor == null) {
        Text("Select a received sensor to see its measurements and temperature history.")
        return
    }
    Text("${sensor.model} · ID ${sensor.displayId}" + (sensor.channel?.let { " · CH $it" } ?: ""))
    Text(sensorText(sensor))
    Text(
        "Heard sample ${sensor.lastHeard.sample} / ${sensor.lastHeard.source.sampleRate}\n" +
            listOf(
                    "Temperature" to sensor.temperatureCelsius,
                    "Humidity" to sensor.humidityPercent,
                    "Battery" to sensor.batteryOk,
                    "Wind" to sensor.windAverageMps,
                    "Gust" to sensor.windGustMps,
                    "Direction" to sensor.windDirectionDegrees,
                    "Rain total" to sensor.rainTotalMm,
                    "Rain rate" to sensor.rainRateMmPerHour,
                    "Pressure" to sensor.pressureHpa,
                    "Soil moisture" to sensor.soilMoisturePercent,
                    "Battery voltage" to sensor.batteryVolts,
                )
                .mapNotNull { (label, field) ->
                    field?.let {
                        "$label sample ${it.sample} / ${it.source.sampleRate} · ${it.source.sourceId}/${it.source.segmentId}"
                    }
                }
                .joinToString("\n"),
        fontSize = 12.sp,
    )
    Text(
        "${sensor.observations} observations · last 64 temperatures · current continuous segment",
        fontSize = 11.sp,
    )
    val points = sensor.history
    if (points.isEmpty()) {
        Text(
            if (sensor.temperatureCelsius == null)
                "No temperature measurement received for this sensor."
            else "No continuous temperature history after the latest source gap."
        )
        return
    }
    val low = points.minOf { it.value } - 0.5
    val high = points.maxOf { it.value } + 0.5
    Text("%.1f–%.1f °C".format(Locale.US, low, high), fontSize = 11.sp)
    val lineColor = receiverChrome(Color(0xFF4DD3E4))
    val pointColor = receiverChrome(Color(0xFFE7B35B))
    Canvas(Modifier.fillMaxWidth().height(150.dp)) {
        val first = points.first().sample
        val span = (points.last().sample - first).coerceAtLeast(1)
        fun point(i: Int) =
            Offset(
                ((points[i].sample - first).toDouble() / span * size.width).toFloat(),
                ((high - points[i].value) / (high - low) * size.height).toFloat(),
            )
        for (i in 1 until points.size) if (points[i].source == points[i - 1].source)
            drawLine(lineColor, point(i - 1), point(i), 2.dp.toPx())
        points.indices.forEach { drawCircle(pointColor, 2.dp.toPx(), point(it)) }
    }
    points.asReversed().forEach {
        Text(
            "%.1f °C · sample %d / %d".format(Locale.US, it.value, it.sample, it.source.sampleRate),
            fontSize = 11.sp,
        )
    }
}
