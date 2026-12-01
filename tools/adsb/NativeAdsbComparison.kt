package dev.carpathian.sdr.core.decoders.adsb.validation

import dev.carpathian.sdr.core.decoders.adsb.*
import dev.carpathian.sdr.core.decoders.*
import java.io.File

private val factory: AdsbFrontendFactory = { clock, first, accept -> NativeAdsbFrontend(clock, first, accept) }
private fun fingerprint(e: AdsbEvent) = when (e) {
    is AdsbEvent.Frame -> "${e.preambleSample}:${e.observedSample}:${e.source.utcMillis(e.observedSample)}:${e.decoded.frame.hex}:${e.decoded.icao}:${e.decoded.parity}:${e.decoded.report}"
    is AdsbEvent.Gap -> "gap:${e.reason}"
    is AdsbEvent.End -> "end:${e.source}:${e.nextSample}"
}
private data class Result(val events: List<String>, val counters: List<Long>)
private fun decode(bytes: ByteArray, rate: Int, origin: Long = 0, chunk: Int = 16384): Result =
    AdsbIqEngine().use { engine ->
        val out = mutableListOf<String>()
        val clock = IqClock("comparison", "first", rate, 1090000000, 123456789)
        var at = 0
        while (at < bytes.size / 2) {
            val count = minOf(chunk, bytes.size / 2 - at)
            out += engine.process(bytes.copyOfRange(at*2, (at+count)*2), count, origin+at, clock).map(::fingerprint)
            at += count
        }
        out += engine.finish().map(::fingerprint)
        Result(out, listOf(engine.candidates,engine.frames,engine.crcFailures,engine.unverifiedParity,engine.unsupported))
    }

fun main(args: Array<String>) {
    require(args.isEmpty()) { "Legacy export/comparison retired. Unified expectations are checked in." }
    val root = File("core/src/test/resources/decoders/adsb")
    val expectedRows = root.resolve("unified-pool-goldens.tsv").readLines().map { it.split('\t', limit=3) }.groupBy { it[0] }
    val cases = root.listFiles()!!.filter { it.extension == "cu8" }.sortedBy { it.name }.map {
        Triple(it.name.removeSuffix(".cu8"), if (it.name.contains("2000000")) 2000000 else 2048000, it.readBytes())
    }.toMutableList()
    cases += supplementalCu8Cases(root)
    for ((name,rate,bytes) in cases) {
        val expected = decode(bytes,rate)
        val gold = expectedRows.getValue(name)
        check(expected.counters.joinToString(",") == gold.single { it[1]=="counters" }[2]) { name }
        check(expected.events.filter { !it.startsWith("gap:") && !it.startsWith("end:") } == gold.filter { it[1]=="frame" }.map { it[2] }) { name }
        for (origin in listOf(0L,(1L shl 32)+511,(1L shl 49)+64))
            check(decode(bytes,rate,origin) == decode(bytes,rate,origin,127)) { "$name origin=$origin" }
        val processed=java.util.concurrent.Semaphore(0)
        val worker=AdsbIqWorker(frontendFactory=factory,beforePublish={processed.release()})
        try {
            var at=0
            val source=IqClock("comparison","first",rate,1090000000,123456789)
            while(at<bytes.size/2) {
                val count=minOf(16384,bytes.size/2-at)
                check(worker.offer(bytes.copyOfRange(at*2,(at+count)*2),count,at.toLong(),source))
                check(processed.tryAcquire(5,java.util.concurrent.TimeUnit.SECONDS));at+=count
            }
            worker.finish();check(worker.awaitClosed(5000));check(worker.failure==null)
            check(worker.drain().filter{it !is AdsbEvent.Gap}.map(::fingerprint)==expected.events.filter{!it.startsWith("gap:")})
            check(worker.telemetry.snapshot().samples==bytes.size/2L);check(worker.droppedBlocks==0L)
        }finally{worker.close();check(worker.awaitClosed(5000))}
        println("PASS $name exactFrameOrderClocksReportsCrcParityUnsupportedCandidates=true counters=${expected.counters}")
    }
    val fixture = root.resolve("impaired-2048000.cu8").readBytes()
    val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
    val retired=AdsbIqWorker(2,frontendFactory=factory,beforePublish={entered.countDown();release.await(3,java.util.concurrent.TimeUnit.SECONDS)})
    try {
        check(retired.offer(fixture,fixture.size/2,0,IqClock("old","0",2048000,1090000000)))
        check(entered.await(3,java.util.concurrent.TimeUnit.SECONDS));retired.reset("Retune")
        release.countDown();retired.finish();check(retired.awaitClosed(5000));check(retired.failure==null)
        check(retired.drain().none{it is AdsbEvent.Frame})
    }finally{release.countDown();retired.close();check(retired.awaitClosed(5000))}
    println("PASS native worker drains/EOF and stale publication rejection")
    val c=IqClock("callback","0",2048000,1090000000)
    val direct=NativeAdsbFrontend(c,0){_,_,_->error("callback-test")}
    check(runCatching{direct.process(fixture,fixture.size/2)}.exceptionOrNull()?.message=="callback-test")
    direct.close();direct.close();check(runCatching{direct.process(ByteArray(2),1)}.isFailure)
    println("PASS callback exception propagation and idempotent close")
}
