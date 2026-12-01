package dev.carpathian.sdr.core.decoders.rs41
import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
/** Repeated synthetic IQ streaming, host-only benchmark; no whole-run buffer. */
fun main() {
    val rate=1024000;val source=IqClock("benchmark","0",rate,402000000)
    val raw=File("core/src/test/resources/decoders/rs41/impaired-1024000.cu8").readBytes()
    val engine=Rs41IqEngine();val table=Rs41SondeTable();var tick=0L;var frames=0
    val started=System.nanoTime()
    repeat(60) {
        var at=0
        while(at<raw.size/2) {
            val n=minOf(16384,raw.size/2-at)
            val events=engine.process(raw.copyOfRange(at*2,(at+n)*2),n,tick,source)
            for(e in events)when(e){is Rs41Event.Frame->{frames++;table.accept(e)};is Rs41Event.Gap->table.gap();else->Unit}
            at+=n;tick+=n
        }
    }
    engine.finish();val seconds=(System.nanoTime()-started)/1e9
    println("{\"sourceSeconds\":${tick.toDouble()/rate},\"hostSeconds\":$seconds,\"frames\":$frames,\"expectedFrames\":120,\"sondes\":${table.snapshot().size},\"complexSamples\":$tick}")
    check(frames==120);check(table.snapshot().size==2)
}
