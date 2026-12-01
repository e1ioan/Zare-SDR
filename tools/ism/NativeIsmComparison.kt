package dev.carpathian.sdr.core.decoders.ism.validation

import dev.carpathian.sdr.core.decoders.ism.*
import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.lang.management.ManagementFactory

private fun describe(event:IsmEvent):String=when(event) {
    is IsmEvent.Reading->with(event.reading) {
        "reading:${event.observedSample}:${event.signalSampleTwice}:${event.source.utcMillis(event.signalSampleTwice/2)}:"+
        "$family:$model:$deviceId:$channel:$temperatureCelsius:$humidityPercent:$batteryOk:$testButton:$integrity:$repetitions:${bits.bitCount}:${bits.hex}"
    }
    is IsmEvent.Gap->"gap:${event.reason}"
    is IsmEvent.End->"end:${event.source}:${event.nextSample}"
}
fun main() {
    val files=File("core/src/test/resources/decoders/ism").listFiles()!!.filter{it.extension=="cu8"}.sortedBy{it.name}
    if (files.size != 8) {
        check(System.getenv("ISM_PHONE_CLIP") != null) { "Fetch optional ISM captures or supply ISM_PHONE_CLIP" }
        println("Optional recorded ISM fixture suite unavailable. Running the supplied synthetic phone clip.")
    }
    val cases=files.map{Triple(it.name,if(it.name.contains("2048000"))2048000 else 1024000,it.readBytes())}.toMutableList()
    System.getenv("ISM_PHONE_CLIP")?.let{path->
        java.util.zip.ZipFile(path).use{z->
            val bytes=z.getInputStream(z.getEntry("ISM-synthetic-WH2-433920kHz.iq")).readBytes()
            cases.add(Triple("synthetic-phone",1024000,bytes.copyOfRange(67,bytes.size)))
        }
    }
    for((name,rate,input) in cases) {
        val clock=IqClock("ism-comparison","0",rate,433920000,123456789)
        fun decode(mode:Int,gap:Boolean=false,irregular:Boolean=true):List<String> {
            val old=if(mode==0)IsmIqEngine0363Reference() else null
            val engine=if(mode==0)null else IsmIqEngine(if(mode==2)::NativeIsmFrontend else null)
            try {
                val out=mutableListOf<String>();var at=0;var chunk=0
                val chunks=if(irregular)listOf(16384,257,3,8191) else listOf(16384)
                while(at<input.size/2) {
                    val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                    val first=at.toLong()+if(gap && at>=input.size/4)12345L else 0L
                    val block=input.copyOfRange(at*2,(at+count)*2)
                    out+=(old?.process(block,count,first,clock) ?: engine!!.process(block,count,first,clock)).map(::describe)
                    at+=count
                }
                out+=(old?.finish() ?: engine!!.finish()).map(::describe)
                return out
            }finally{old?.close();engine?.close()}
        }
        val expected=decode(0)
        check(expected.count{it.startsWith("reading:")}==if(name.startsWith("wh5-"))0 else 1){"Unexpected reference count ${name}"}
        if(name=="synthetic-phone")check(expected.any{it.contains(":Fineoffset-WH2:42:null:23.4:55:null:null:CRC8:1:48:")})
        check(expected==decode(1)){"Sparse portable mismatch ${name}"}
        check(expected==decode(2)){"Native mismatch ${name}"}
        check(decode(0,true)==decode(1,true));check(decode(1,true)==decode(2,true))
        var events=0
        PortableIsmFrontend(rate).use{portable->NativeIsmFrontend(clock).use{native->
            var at=0;var chunk=0;val chunks=listOf(1,3,257,16384,8191)
            while(at<input.size/2) {
                val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                val block=input.copyOfRange(at*2,(at+count)*2)
                val a=portable.process(block,count,at.toLong()+91357);val b=native.process(block,count,at.toLong()+91357)
                check(a.count==b.count){"Pulse count mismatch ${name}"}
                for(i in 0 until a.count) {
                    check(a.types[i]==b.types[i] && a.offsets[i]==b.offsets[i] && a.highs[i]==b.highs[i] && a.gaps[i]==b.gaps[i]){"Pulse timing mismatch ${name}"}
                }
                events+=a.count;at+=count
            }
        }}
        val processed=java.util.concurrent.Semaphore(0)
        val worker=IsmIqWorker(frontendFactory=::NativeIsmFrontend,beforePublish={processed.release()})
        try {
            var at=0
            while(at<input.size/2) {
                val count=minOf(16384,input.size/2-at)
                check(worker.offer(input.copyOfRange(at*2,(at+count)*2),count,at.toLong(),clock))
                check(processed.tryAcquire(5,java.util.concurrent.TimeUnit.SECONDS));at+=count
            }
            worker.finish();check(worker.awaitClosed(5000));check(worker.failure==null)
            check(worker.drain().filter{it !is IsmEvent.Gap}.map(::describe)==decode(2,irregular=false).filter{!it.startsWith("gap:")})
            check(worker.telemetry.snapshot().samples==input.size/2L);check(worker.droppedBlocks==0L)
        }finally{worker.close();check(worker.awaitClosed(5000))}
        val cpu=ManagementFactory.getThreadMXBean();val times=Array(3){mutableListOf<Long>()}
        repeat(5){round->for(mode in if(round%2==0)listOf(0,1,2) else listOf(2,1,0)) {
            val start=cpu.currentThreadCpuTime;decode(mode,irregular=false)
            if(round>0)times[mode].add(cpu.currentThreadCpuTime-start)
        }}
        fun seconds(mode:Int)=times[mode].sorted().let{(it[1]+it[2])/2.0}/1e9
        println("PASS ${name} exactFieldsBitsIntegrityRepeatsOrderClocksUtcGapAndNativePulses=true sparseEvents=$events referenceCpu=${seconds(0)} portableCpu=${seconds(1)} nativeCpu=${seconds(2)}")
    }
    for(rate in listOf(1024000,2048000)) {
        val source=IqClock("stress","0",rate,433920000)
        for(seed in 0..2) {
            val bytes=ByteArray(131072)
            if(seed==0)java.util.Random(543).nextBytes(bytes)
            else for(i in bytes.indices)bytes[i]=if(seed==1)128.toByte() else if(i/52%2==0)0 else 255.toByte()
            PortableIsmFrontend(rate).use{portable->NativeIsmFrontend(source).use{native->
                var at=0;var chunk=0
                while(at<bytes.size/2) {
                    val n=minOf(listOf(1,3,257,16384)[chunk++%4],bytes.size/2-at)
                    val block=bytes.copyOfRange(at*2,(at+n)*2)
                    val x=portable.process(block,n,1000000001L+at);val y=native.process(block,n,1000000001L+at)
                    check(x.count==y.count && x.count in 0..4096)
                    for(i in 0 until x.count)check(x.types[i]==y.types[i] && x.offsets[i]==y.offsets[i] && x.highs[i]==y.highs[i] && x.gaps[i]==y.gaps[i])
                    at+=n
                }
            }}
        }
    }
    println("PASS six random/DC/rail frontend stress cases, both rates and nonzero sample origins")
    val clock=IqClock("lifecycle","0",1024000,433920000)
    val native=NativeIsmFrontend(clock)
    check(runCatching{native.process(ByteArray(4),3,0)}.isFailure)
    native.close();native.close();check(runCatching{native.process(ByteArray(4),2,0)}.isFailure)
    println("PASS native bounds and idempotent close")
}
