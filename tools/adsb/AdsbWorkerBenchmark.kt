package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.locks.LockSupport

/** Paced host worker, live 16384-complex blocks. No Android/USB/AAudio claim. */
fun main() {
    val rate=2048000; val count=16384; val blocks=375 // exactly three source seconds
    val mx=ManagementFactory.getThreadMXBean()
    val burst=ByteArray(count*2){127}
    File("core/src/test/resources/decoders/adsb/impaired-2048000.cu8").readBytes().copyInto(burst)
    for(scene in listOf("quiet","known-bursts")) {
        val telemetry=IqTelemetry(object:IqWorkerRuntime {
            override fun cpuNanos():Long?=if(mx.isCurrentThreadCpuTimeSupported) mx.currentThreadCpuTime.takeIf{it>=0} else null
        })
        val worker=AdsbIqWorker(telemetry=telemetry)
        val clock=IqClock("host-benchmark",scene,rate,1090000000)
        val iq=if(scene=="quiet")ByteArray(count*2){127} else burst
        val expectedHex=File("core/src/test/resources/decoders/adsb/published.hex").readLines().sorted()
        val received=ArrayList<String>()
        fun drain(){for(e in worker.drain())if(e is AdsbEvent.Frame) received.add(e.decoded.frame.hex)}
        val start=System.nanoTime()
        try {
            repeat(blocks) { b ->
                val deadline=start+b*8_000_000L
                while(true){val remaining=deadline-System.nanoTime();if(remaining<=0)break;LockSupport.parkNanos(remaining)}
                check(worker.offer(iq,count,b.toLong()*count,clock)){"Paced $scene input refused"}
                drain()
            }
            worker.finish();check(worker.awaitClosed(3000));check(worker.failure==null);drain()
            val s=telemetry.snapshot();val expected=if(scene=="quiet")emptyList() else List(blocks){expectedHex}.flatten()
            check(received.sorted()==expected.sorted()){"$scene frames ${received.size} expected ${expected.size}"}
            check(worker.droppedBlocks==0L && worker.evictedEvents==0L && s.discardedQueued==0L)
            check(s.samples==blocks.toLong()*count && s.blocks==blocks.toLong())
            println("ADSB_WORKER scene=$scene sourceSeconds=3.0 frames=${received.size} blocks=${s.blocks} cpuSeconds=${s.cpuNanos/1e9} engineWallSeconds=${s.wallNanos/1e9} cpuInputRatio=${if(s.cpuInputNanos>0)s.cpuNanos.toDouble()/s.cpuInputNanos else null} wallInputRatio=${s.wallNanos.toDouble()/s.inputNanos} queueWaitAvgMs=${s.waitNanos/1e6/s.blocks} queueWaitMaxMs=${s.maxWaitNanos/1e6} highWater=${s.highWater}/${s.capacity} drops=${worker.droppedBlocks} discardedQueued=${s.discardedQueued} engineResets=${s.engineResets} crcFailures=${s.crcFailures}")
        } finally {worker.close();check(worker.awaitClosed(3000))}
    }
}
