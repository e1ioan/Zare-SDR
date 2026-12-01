package dev.carpathian.sdr

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun activeDecoderStatus(id: String?, radio: RadioController, rdsStatus: String): String =
    when (id) {
        null -> ""
        in digitalVoiceDecoders -> digitalVoiceStatus(id)
        "ACARS" -> radio.acars.status.collectAsStateWithLifecycle().value
        "RDS" -> rdsStatus
        "APRS" -> radio.packets.state.collectAsStateWithLifecycle().value.status
        "AIS" -> radio.ais.status.collectAsStateWithLifecycle().value
        "ADSB" -> radio.adsb.status.collectAsStateWithLifecycle().value
        "ISM" -> radio.ism.status.collectAsStateWithLifecycle().value
        "BALLOON" -> BalloonRuntime.host.state.collectAsStateWithLifecycle().value.status
        "RS41" -> radio.rs41.status.collectAsStateWithLifecycle().value
        "SSTV" -> RadioService.decoders.state.collectAsStateWithLifecycle().value.status
        else -> ""
    }
