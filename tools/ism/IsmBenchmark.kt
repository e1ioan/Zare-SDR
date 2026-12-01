package dev.carpathian.sdr.core.decoders.ism
import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
/** Bounded streamed host benchmark, repeated real-capture samples, no giant file. */
fun main() {
    val names=listOf("nexus","rubicson","bresser","wh2","wh2a")
    val fixtures=names.map{File("core/src/test/resources/decoders/ism/$it-1024000.cu8").readBytes()}
    val rate=1024000;val source=IqClock("benchmark","0",rate,433920000)
    val e=IsmIqEngine();val table=IsmSensorTable();var sample=0L;var reports=0
    val started=System.nanoTime()
    repeat(40) {
        for(b in fixtures) {
            var at=0
            while(at<b.size/2){val n=minOf(16384,b.size/2-at)
                for(event in e.process(b.copyOfRange(at*2,(at+n)*2),n,sample,source))when(event) {
                    is IsmEvent.Reading->{reports++;table.accept(event)}
                    is IsmEvent.Gap->table.gap()
                    else->Unit
                }
                sample+=n;at+=n
            }
        }
    }
    e.finish();val seconds=(System.nanoTime()-started)/1e9
    println("{\"sourceSeconds\":${sample.toDouble()/rate},\"hostSeconds\":$seconds,\"reports\":$reports,\"expectedReports\":200,\"sensors\":${table.snapshot().size},\"sourceComplexSamples\":$sample}")
    check(reports==200);check(table.snapshot().size==5)
    val worker=IsmIqWorker();val b=ByteArray(32768);worker.offer(b,16384,0,source)
    val stop=System.nanoTime();worker.close();check(worker.awaitClosed(1000));println("cancelHostMillis=${(System.nanoTime()-stop)/1e6}")
}
