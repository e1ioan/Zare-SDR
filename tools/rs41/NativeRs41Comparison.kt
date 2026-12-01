package dev.carpathian.sdr.core.decoders.rs41.validation

import dev.carpathian.sdr.core.decoders.rs41.*

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.math.abs

private fun describe(event:Rs41Event):String=when(event) {
    is Rs41Event.Frame -> with(event) {
        "frame:$observedSample:$signalSampleTwice:${source.utcMillis(signalSampleTwice/2)}:"+
            frame.copyReceivedBytes().joinToString(",")+":"+frame.copyCorrectedBytes().joinToString(",")+":"+
            frame.correctedPositions+":"+frame.headerCorrectedBits+":"+frame.serial+":"+frame.frameNumber+":"+
            frame.position+":"+frame.blocks.joinToString{it.crcValid.toString()}
    }
    is Rs41Event.Gap -> "gap:${event.reason}"
    is Rs41Event.End -> "end:${event.nextSample}:${event.source}"
}
fun main() {
    val root=File("core/src/test/resources/decoders/rs41")
    for(file in root.listFiles()!!.filter{it.extension=="cu8"}.sortedBy{it.name}) {
        val rate=if(file.name.contains("2048000"))2048000 else 1024000
        val source=IqClock("native-comparison","segment",rate,402000000,123456789)
        val input=file.readBytes()
        fun decode(mode:Int,gap:Boolean=false,irregular:Boolean=true):Pair<List<String>,Long> {
            val old=if(mode==0)Rs41IqEngine0362Reference() else null
            val engine=if(mode==0)null else Rs41IqEngine(if(mode==2)::NativeRs41Frontend else null)
            val result=mutableListOf<String>();var at=0;var chunk=0
            val chunks=if(irregular)listOf(16384,257,3,8191) else listOf(16384)
            try {
                while(at<input.size/2) {
                    val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                    val first=at.toLong()+if(gap && at>=input.size/4)12345L else 0L
                    val block=input.copyOfRange(at*2,(at+count)*2)
                    val events=old?.process(block,count,first,source) ?: engine!!.process(block,count,first,source)
                    result+=events.map(::describe);at+=count
                }
                result+=(old?.finish() ?: engine!!.finish()).map(::describe)
                return result to (engine?.rejectedCandidates ?: 0)
            } finally {old?.close();engine?.close()}
        }
        val reference=decode(0)
        check(reference.first.count{it.startsWith("frame:")}==2)
        check(reference.first==decode(1).first){"Portable refactor mismatch: ${file.name}"}
        check(decode(1)==decode(2)){"Native frame/counter/clock mismatch: ${file.name}"}
        check(decode(0,true).first==decode(1,true).first)
        check(decode(1,true)==decode(2,true)){"Native gap reset mismatch"}
        // Independent low-level check catches changes even outside valid packets.
        var maximumError=0.0
        PortableRs41Frontend(rate).use{portable->NativeRs41Frontend(source).use{native->
            var at=0;var chunk=0;val chunks=listOf(1,3,257,16384,8191)
            while(at<input.size/2) {
                val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                val block=input.copyOfRange(at*2,(at+count)*2)
                val a=portable.process(block,count);val b=native.process(block,count)
                check(a.count==b.count)
                for(i in 0 until a.count) {
                    check(a.offsets[i]==b.offsets[i]);val error=abs(a.samples[i]-b.samples[i])
                    check(error<=1e-12){"FM discriminator mismatch $error"};maximumError=maxOf(maximumError,error)
                }
                at+=count
            }
        }}
        val processed=java.util.concurrent.Semaphore(0)
        val worker=Rs41IqWorker(frontendFactory=::NativeRs41Frontend,beforePublish={processed.release()})
        try {
            var at=0
            while(at<input.size/2) {
                val count=minOf(16384,input.size/2-at)
                check(worker.offer(input.copyOfRange(at*2,(at+count)*2),count,at.toLong(),source))
                check(processed.tryAcquire(5,java.util.concurrent.TimeUnit.SECONDS));at+=count
            }
            worker.finish();check(worker.awaitClosed(5000));check(worker.failure==null)
            val events=worker.drain().filter{it !is Rs41Event.Gap}.map(::describe)
            check(events==decode(2,irregular=false).first.filter{!it.startsWith("gap:")})
            check(worker.telemetry.snapshot().samples==input.size/2L)
            check(worker.droppedBlocks==0L)
        } finally {worker.close();check(worker.awaitClosed(5000))}
        println("PASS native worker drain/EOF/telemetry: ${file.name}")
        val cpu=ManagementFactory.getThreadMXBean();val times=Array(3){mutableListOf<Long>()}
        repeat(5){round->for(mode in if(round%2==0)listOf(0,1,2) else listOf(2,1,0)) {
            val start=cpu.currentThreadCpuTime;decode(mode,irregular=false)
            if(round>0)times[mode].add(cpu.currentThreadCpuTime-start)
        }}
        val referenceCpu=times[0].sorted().let{(it[1]+it[2])/2.0}/1e9
        val portable=times[1].sorted().let{(it[1]+it[2])/2.0}/1e9
        val native=times[2].sorted().let{(it[1]+it[2])/2.0}/1e9
        println("PASS ${file.name} exactReceivedCorrectedBytesOrderClocksUtcCrcFlagsAndGapReset=true maxFmError=$maximumError frozen0362Cpu=$referenceCpu portableCpu=$portable nativeCpu=$native speedup=${portable/native}")
    }
    val source=IqClock("lifecycle","segment",1024000,402000000)
    val native=NativeRs41Frontend(source)
    check(runCatching{native.process(ByteArray(4),3)}.isFailure)
    native.close();native.close()
    check(runCatching{native.process(ByteArray(4),2)}.isFailure)
    println("PASS native input bounds and idempotent close")
}
