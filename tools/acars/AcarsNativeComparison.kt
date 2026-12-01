import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*

fun main() {
    for(preset in listOf(AviationPresets.acars.first{it.id=="eu-acars"},AviationPresets.acars.first{it.id=="na-acars-main"})) {
        val plan=preset.acarsPlan()
        val input=AcarsIqFixtures.generate(plan)
        val clock=IqClock("native-comparison","segment",plan.preferredRate,plan.centerHz)
        fun decode(native:Boolean,withGap:Boolean=false,irregular:Boolean=true):List<String> {
            val engine=AcarsIqEngine(plan,if(native) ::NativeAcarsFrontend else null)
            val received=mutableListOf<String>()
            fun collect(events:List<PacketOutput>) {
                for(event in events)if(event is PacketOutput.Data) {
                    val report=event.report as AcarsIqReport
                    received.add("${report.channelHz}:${AcarsIqFixtures.payload(report)}:${report.observedSample}:${report.signalSampleTwice}")
                }
            }
            var at=0
            val chunks=if(irregular)listOf(16384,257,8191,3) else listOf(16384)
            var chunk=0
            while(at<input.size/2) {
                val count=minOf(chunks[chunk++%chunks.size],input.size/2-at)
                collect(engine.process(input.copyOfRange(at*2,(at+count)*2),count,at.toLong()+if(withGap && at>=input.size/4)12345L else 0L,clock))
                at+=count
            }
            collect(engine.finish())
            return received.sorted()
        }
        val bean=java.lang.management.ManagementFactory.getThreadMXBean()
        val timings=Array(2){mutableListOf<Long>()}
        repeat(4) {round->
            for(native in if(round%2==0) listOf(false,true) else listOf(true,false)) {
                val start=bean.currentThreadCpuTime
                decode(native,irregular=false)
                if(round>0)timings[if(native)1 else 0].add(bean.currentThreadCpuTime-start)
            }
        }
        val portableCpu=timings[0].sorted()[1]/1e9
        val nativeCpu=timings[1].sorted()[1]/1e9
        println("HOST_CPU blockComplex=16384 ${preset.id} portableSeconds=$portableCpu nativeSeconds=$nativeCpu speedup=${portableCpu/nativeCpu}")
        val expected=decode(false)
        val native=decode(true)
        check(expected.isNotEmpty() && expected==native) {"Native mismatch for ${preset.id}: ${expected.size}/${native.size}"}
        check(decode(false,true)==decode(true,true)) {"Native reset/gap mismatch"}
        println("PASS native ${preset.id}: ${native.size} messages, exact payloads/channel/clocks, irregular chunks")
    }
}
