package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.FileInputStream

/** Host-only replay of copied sparse batches produced by ism_capture_pool.cpp. */
fun main(args: Array<String>) {
    require(args.size in 2..3)
    val rate = args[1].toInt()
    val clock = IqClock("capture", "one", rate, args.getOrNull(2)?.toLong() ?: 433920000)
    val engine = IsmIqEngine()
    var reports = 0
    var events = 0L
    var through = 0L
    fun printReading(e: IsmEvent.Reading) {
        val r = e.reading
        reports++
        println(
            listOf(
                    r.model,
                    r.deviceId,
                    r.channel,
                    r.temperatureCelsius,
                    r.humidityPercent,
                    r.batteryOk,
                    r.integrity,
                    r.repetitions,
                    r.bits.hex,
                    e.observedSample,
                    e.signalSampleTwice,
                    r.windAverageMps,
                    r.windGustMps,
                    r.windDirectionDegrees,
                    r.rainTotalMm,
                    r.rainRateMmPerHour,
                    r.pressureHpa,
                    r.soilMoisturePercent,
                    r.batteryVolts,
                    r.channelCenterHz,
                    r.sensorType,
                )
                .joinToString("\t")
        )
    }
    DataInputStream(BufferedInputStream(FileInputStream(args[0]))).use { input ->
        fun int() = Integer.reverseBytes(input.readInt())
        fun long() = java.lang.Long.reverseBytes(input.readLong())
        fun double() = Double.fromBits(long())
        val batch = IsmPulseBatch()
        val fsk = IsmFskBatch()
        while (input.available() > 0) {
            val first = long()
            val count = int()
            batch.count = int()
            require(first == through && batch.count in 0..IsmPulseBatch.CAPACITY)
            events += batch.count
            for (i in 0 until batch.count) {
                batch.types[i] = int()
                batch.highs[i] = double()
                batch.gaps[i] = double()
                batch.offsets[i] = int()
            }
            for (i in fsk.meta.indices) fsk.meta[i] = int()
            for (i in fsk.centers.indices) fsk.centers[i] = long()
            for (c in 0 until fsk.meta[0]) for (i in 0 until fsk.meta[1]) fsk.values[
                    c * IsmFskBatch.CAPACITY + i] = java.lang.Short.reverseBytes(input.readShort())
            for (e in engine.processPulses(batch, count, first, clock, fsk)) {
                if (e is IsmEvent.Reading) printReading(e)
            }
            through += count
        }
    }
    val tail = engine.finish()
    tail.filterIsInstance<IsmEvent.Reading>().forEach(::printReading)
    check((tail.last() as IsmEvent.End).nextSample == through)
    System.err.println(
        "reports=$reports pulses=$events samples=$through fskBursts=${engine.fskBursts} fskOverlong=${engine.fskDiscardedLong}"
    )
}
