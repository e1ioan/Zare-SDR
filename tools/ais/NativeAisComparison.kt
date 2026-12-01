import dev.carpathian.sdr.core.decoders.ais.*
import java.io.File
import java.lang.management.ManagementFactory

// Hash every native discriminator level and absolute sample offset, independently
// of whether the protocol layer happens to produce a valid packet.
private fun decisions() {
    val files=File("core/src/test/resources/decoders/ais").listFiles()!!
        .filter{it.extension=="cu8"}.sortedBy{it.name}
    val inputs=files.map{Triple(it.name,if(it.name.contains("2048000"))2048000 else 1024000,it.readBytes())}+
        listOf(1024000,2048000).flatMap{rate->listOf(
            Triple("noise-$rate",rate,ByteArray(131072).also{java.util.Random(641).nextBytes(it)}),
            Triple("zero-$rate",rate,ByteArray(131072){127}),
            Triple("rail-$rate",rate,ByteArray(131072){if(it%3==0)0 else 255.toByte()})
        )}
    for((name,rate,input) in inputs) for(center in listOf(161990000L,162000000L,162010000L)) {
        val digest=java.security.MessageDigest.getInstance("SHA-256")
        NativeAisFrontend(AisIqSource("native-decisions","segment",rate,center,0)).use{frontend->
            var at=0;var chunk=0
            val chunks=listOf(1,3,257,16384,8191)
            while(at<input.size/2) {
                val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                val result=frontend.process(input.copyOfRange(at*2,(at+count)*2),count)
                check(result.counts[0]==result.counts[1])
                for(i in 0 until result.counts[0]) for(c in 0..1) {
                    digest.update(if(result.levels[c][i])1.toByte() else 0.toByte())
                    val sample=(at+result.offsets[c][i]).toLong()
                    repeat(8){digest.update((sample ushr (it*8)).toByte())}
                }
                at+=count
            }
        }
        println("$name center=$center decisions="+digest.digest().joinToString(""){"%02x".format(it)})
    }
}

private fun frontendTimings() {
    val cpu=ManagementFactory.getThreadMXBean()
    for(file in File("core/src/test/resources/decoders/ais").listFiles()!!
        .filter{it.extension=="cu8"}.sortedBy{it.name}) {
        val rate=if(file.name.contains("2048000"))2048000 else 1024000
        // Allocate callback blocks outside timing: measure JNI copy + native DSP,
        // not protocol timing/HDLC, fixture reads or JVM block allocation.
        val bytes=file.readBytes()
        val blocks=(bytes.indices step 32768).map{bytes.copyOfRange(it,minOf(it+32768,bytes.size))}
        val times=mutableListOf<Long>()
        repeat(5){round->
            NativeAisFrontend(AisIqSource("frontend-timing","segment",rate,162000000,0)).use{frontend->
                val start=cpu.currentThreadCpuTime
                for(block in blocks)frontend.process(block,block.size/2)
                if(round>0)times.add(cpu.currentThreadCpuTime-start)
            }
        }
        val seconds=times.sorted().let{(it[1]+it[2])/2.0}/1e9
        println("${file.name} frontendCpuSeconds=$seconds inputSeconds=${bytes.size/2.0/rate}")
    }
}

fun main(args:Array<String>) {
    if(args.contains("--decisions")){decisions();return}
    if(args.contains("--frontend-timing")){frontendTimings();return}
    val root=File("core/src/test/resources/decoders/ais")
    for(file in root.listFiles()!!.filter{it.extension=="cu8"}.sortedBy{it.name}) {
        val rate=if(file.name.contains("2048000"))2048000 else 1024000
        val metadata=AisIqSource("native-comparison","segment",rate,162000000,123456789)
        val input=file.readBytes()
        fun decode(native:Boolean,gap:Boolean=false,irregular:Boolean=true):List<String> {
            val engine=AisIqEngine(if(native) ::NativeAisFrontend else null)
            val result=mutableListOf<String>()
            var at=0;var chunk=0
            val chunks=if(irregular)listOf(16384,257,3,8191) else listOf(16384)
            while(at<input.size/2) {
                val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                val first=at.toLong()+if(gap && at>=input.size/4)12345L else 0L
                for(event in engine.process(input.copyOfRange(at*2,(at+count)*2),count,first,metadata))
                    if(event is AisEvent.Message)result.add("${event.channel}:${event.message.copyWire().joinToString(",")}:${event.observedSample}:${event.signalSampleTwice}:${event.receptionUtcMillis}")
                at+=count
            }
            engine.finish()
            result.add("CRC failures=${engine.crcFailures}")
            return result
        }
        val expected=decode(false)
        check(expected.size>1 && expected==decode(true)) {"Native payload/order/clock mismatch: ${file.name}"}
        check(decode(false,true)==decode(true,true)) {"Native source-gap mismatch"}
        val cpu=ManagementFactory.getThreadMXBean()
        val timings=Array(2){mutableListOf<Long>()}
        repeat(4){round->
            for(native in if(round%2==0)listOf(false,true) else listOf(true,false)) {
                val start=cpu.currentThreadCpuTime
                decode(native,irregular=false)
                if(round>0)timings[if(native)1 else 0].add(cpu.currentThreadCpuTime-start)
            }
        }
        val portable=timings[0].sorted()[1]/1e9;val native=timings[1].sorted()[1]/1e9
        println("PASS ${file.name} messages=${expected.size-1} exactWireOrderClocksAndGapReset=true portableCpu=$portable nativeCpu=$native speedup=${portable/native}")
    }
}
