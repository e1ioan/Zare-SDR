package dev.carpathian.sdr.core.decoders.adsb
import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
import java.lang.management.ManagementFactory
/** Sustained host-only throughput and bounded state measurement, no giant file. */
fun main() {
    val fixture=File("core/src/test/resources/decoders/adsb/impaired-2048000.cu8").readBytes()
    val block=ByteArray(65536){127};fixture.copyInto(block)
    val source=IqClock("benchmark","0",2048000,1090000000)
    val e=AdsbIqEngine();val table=AdsbAircraftTable();var frames=0L;var maxAircraft=0
    var sample=0L;val count=source.sampleRate*120L/32768
    val mx=ManagementFactory.getThreadMXBean()
    val cpuStart=if(mx.isCurrentThreadCpuTimeSupported) mx.currentThreadCpuTime else null
    val started=System.nanoTime()
    repeat(count.toInt()) {
        for(event in e.process(block,32768,sample,source))when(event) {
            is AdsbEvent.Frame->{frames++;table.accept(event)}
            is AdsbEvent.Gap->table.gap()
            else->Unit
        }
        maxAircraft=maxOf(maxAircraft,table.snapshot().size);sample+=32768
    }
    e.finish()
    val elapsed=(System.nanoTime()-started)/1e9
    val cpu=cpuStart?.let{(mx.currentThreadCpuTime-it)/1e9}
    val duration=sample.toDouble()/source.sampleRate
    println("{\"sourceSeconds\":${sample.toDouble()/source.sampleRate},\"hostSeconds\":$elapsed,\"cpuSeconds\":$cpu,\"wallInputRatio\":${elapsed/duration},\"cpuInputRatio\":${cpu?.div(duration)},\"frames\":$frames,\"expectedFrames\":${count*5},\"aircraft\":$maxAircraft,\"ringSamples\":1024,\"sourceComplexSamples\":$sample}")
    check(frames==count*5)
}
