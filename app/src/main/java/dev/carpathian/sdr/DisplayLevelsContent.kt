package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import java.util.Locale

@Composable
internal fun DisplayLevelsContent(
    automatic: Boolean,
    currentFloor: Float,
    currentTop: Float,
    floor: Float,
    range: Float,
    snap: Boolean,
    onAuto: (Boolean) -> Unit,
    onFloor: (Float) -> Unit,
    onFloorFinished: () -> Unit,
    onRange: (Float) -> Unit,
    onRangeFinished: () -> Unit,
    onSnap: (Boolean) -> Unit,
    onFocusContextChange: (Boolean) -> Unit,
    initialColors: Boolean = false,
) {
    var colorsTab by rememberSaveable(initialColors) { mutableStateOf(initialColors) }
    TabRow(selectedTabIndex = if (colorsTab) 1 else 0) {
        Tab(selected = !colorsTab, onClick = { colorsTab = false }, text = { Text("Levels") })
        Tab(selected = colorsTab, onClick = { colorsTab = true }, text = { Text("Colors") })
    }
    if (colorsTab) {
        DisplayThemeSettings()
        GraphColorSettings()
        return
    }
    DisplayPlotProportion()
    DisplayFocusContext(onFocusContextChange)
    DisplaySnapToSignal()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(automatic, onCheckedChange = onAuto)
        Text("Automatic levels")
    }
    Text("%.1f to %.1f dBFS".format(Locale.US, currentFloor, currentTop), fontSize = 12.sp)
    if (!automatic) {
        Text("Floor ${floor.toInt()} dBFS")
        ReceiverSlider(
            floor,
            onFloor,
            Modifier.fillMaxWidth(),
            range = -130f..-40f,
            label = "Display floor",
            onFinish = onFloorFinished,
        )
        Text("Range ${range.toInt()} dB")
        ReceiverSlider(
            range,
            onRange,
            Modifier.fillMaxWidth(),
            range = 20f..90f,
            label = "Display range",
            onFinish = onRangeFinished,
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(snap, onCheckedChange = onSnap)
        Text("Snap graph tuning to steps")
    }
}
