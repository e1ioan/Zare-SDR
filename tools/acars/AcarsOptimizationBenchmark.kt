import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*
import java.lang.management.ManagementFactory

/** Alternating warmed comparison against exact frozen release 0.35 on the same JVM/input. */
fun main(args: Array<String>) {
    val p=AviationPresets.acars.first{it.id==args[0]}.acarsPlan()
    val iq=AcarsIqFixtures.generate(p);val clock=IqClock("compare","one",p.preferredRate,p.centerHz)
    val expected=p.channelsHz.flatMapIndexed{i,hz->AcarsIqFixtures.expected(i%4).map{"$hz:$it"}}.sorted()
    val bean=ManagementFactory.getThreadMXBean()
    data class Timing(val cpu: Double,val wall: Double)
    fun run(old: Boolean,repeats: Int): Timing {
        val a=if(old)null else AcarsIqEngine(p)
        val b=if(old)AcarsIqEngine035Reference(p) else null
        val results=ArrayList<String>()
        fun collect(events: List<PacketOutput>) {
            for(e in events)if(e is PacketOutput.Data){val r=e.report as AcarsIqReport;results.add("${r.channelHz}:"+AcarsIqFixtures.payload(r))}
        }
        val start=System.nanoTime();val cpu=bean.currentThreadCpuTime
        var first=0L
        repeat(repeats) {
            var at=0
            while(at<iq.size/2) {
                val n=minOf(16384,iq.size/2-at);val block=iq.copyOfRange(at*2,(at+n)*2)
                collect(a?.process(block,n,first,clock) ?: b!!.process(block,n,first,clock))
                first+=n;at+=n
            }
        }
        collect(a?.finish() ?: b!!.finish())
        val t=Timing((bean.currentThreadCpuTime-cpu)/1e9,(System.nanoTime()-start)/1e9)
        check(results.sorted()==List(repeats){expected}.flatten().sorted())
        return t
    }
    run(true,1);run(false,1)
    val baseline=ArrayList<Timing>();val optimized=ArrayList<Timing>()
    repeat(3){n->
        if(n%2==0){baseline.add(run(true,3));optimized.add(run(false,3))}
        else {optimized.add(run(false,3));baseline.add(run(true,3))}
    }
    val old=baseline.map{it.cpu}.sorted()[1];val new=optimized.map{it.cpu}.sorted()[1]
    println("COMPARE_035 ${p.id} sourceSeconds=${iq.size/2.0/p.preferredRate*3} baselineCpuMedian=$old optimizedCpuMedian=$new speedup=${old/new} baselineWallMedian=${baseline.map{it.wall}.sorted()[1]} optimizedWallMedian=${optimized.map{it.wall}.sorted()[1]} exactExpectedFrames=true")
}
