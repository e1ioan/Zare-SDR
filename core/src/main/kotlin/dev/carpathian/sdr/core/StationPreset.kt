package dev.carpathian.sdr.core

import java.io.*
import java.util.Base64

data class StationPreset(
    val id: String,
    val name: String,
    val radio: RadioConfig,
    val receiver: ReceiverSettings,
    val volume: Float = .35f,
    val muted: Boolean = false,
    val zoom: Float = 1f,
    val floor: Float = -100f,
    val smoothing: Boolean = true,
    val step: Long = 100000,
    val locked: Boolean = false,
) {
    init {
        require(id.length in 1..80 && name.isNotBlank() && name.length <= 80)
        require(volume.isFinite() && volume in 0f..1f)
        require(zoom.isFinite() && zoom in 1f..16f)
        require(floor.isFinite() && floor in -130f..-40f)
        require(step in 1..1000000)
    }
}

object StationPresets {
    fun encode(stations: List<StationPreset>): String {
        require(stations.size <= 256 && stations.map { it.id }.distinct().size == stations.size)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { o ->
            o.writeInt(1)
            o.writeInt(stations.size)
            for (s in stations) {
                o.writeUTF(s.id)
                o.writeUTF(s.name)
                o.writeLong(s.radio.frequencyHz)
                o.writeInt(s.radio.sampleRate)
                o.writeInt(s.radio.gainIndex ?: -1)
                val r = s.receiver
                o.writeUTF(r.mode.name)
                o.writeInt(r.nfmBandwidthHz)
                o.writeBoolean(r.squelchEnabled)
                o.writeInt(r.squelchDbfs)
                o.writeInt(r.amBandwidthHz)
                o.writeBoolean(r.amAgc)
                o.writeInt(r.ssbBandwidthHz)
                o.writeFloat(s.volume)
                o.writeBoolean(s.muted)
                o.writeFloat(s.zoom)
                o.writeFloat(s.floor)
                o.writeBoolean(s.smoothing)
                o.writeLong(s.step)
                o.writeBoolean(s.locked)
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    fun decode(text: String): List<StationPreset> {
        require(text.length <= 200000)
        return DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(text))).use { i ->
            require(i.readInt() == 1)
            val n = i.readInt()
            require(n in 0..256)
            val list =
                List(n) {
                    val id = i.readUTF()
                    val name = i.readUTF()
                    val f = i.readLong()
                    val rate = i.readInt()
                    val gain = i.readInt()
                    require(gain >= -1)
                    val radio = RadioConfig(f, rate, gain.takeIf { it >= 0 })
                    require(f in FrequencyInput.RADIO_RANGE_HZ)
                    val receiver =
                        ReceiverSettings(
                            DemodMode.valueOf(i.readUTF()),
                            i.readInt(),
                            i.readBoolean(),
                            i.readInt(),
                            i.readInt(),
                            i.readBoolean(),
                            i.readInt(),
                        )
                    StationPreset(
                        id,
                        name,
                        radio,
                        receiver,
                        i.readFloat(),
                        i.readBoolean(),
                        i.readFloat(),
                        i.readFloat(),
                        i.readBoolean(),
                        i.readLong(),
                        i.readBoolean(),
                    )
                }
            require(i.read() == -1 && list.map { it.id }.distinct().size == n)
            list
        }
    }
}

data class FrequencyBand(val low: Long, val high: Long, val label: String)

object SpectrumGuide {
    // Receive reference: selected Portugal/Region 1 bands, not a complete allocation chart.
    val bands =
        listOf(
            FrequencyBand(87500000, 108000000, "FM broadcast"),
            FrequencyBand(117975000, 137000000, "Air voice/data"),
            FrequencyBand(144000000, 146000000, "2 m amateur"),
            FrequencyBand(156025000, 157425000, "Marine ship / mixed"),
            FrequencyBand(160625000, 162025000, "Marine shore / mixed"),
            FrequencyBand(430000000, 440000000, "70 cm amateur"),
            FrequencyBand(446000000, 446200000, "PMR446"),
        )

    fun ticks(
        low: Double,
        high: Double,
        step: Long,
        maxTicks: Int = 10,
        origin: Long = 0,
    ): List<Long> {
        require(low.isFinite() && high.isFinite() && high > low && step > 0 && maxTicks in 2..100)
        val wanted = (high - low) / maxTicks
        var spacing = step.toDouble()
        if (spacing < wanted || spacing > (high - low) / 2) {
            val power = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(wanted)))
            spacing = listOf(1.0, 2.0, 5.0, 10.0).first { it * power >= wanted } * power
        }
        val stride = spacing.toLong().coerceAtLeast(1)
        val first = kotlin.math.ceil((low - origin) / stride).toLong() * stride + origin
        return generateSequence(first) { it + stride }
            .take(maxTicks + 2)
            .takeWhile { it <= high }
            .toList()
    }
}
