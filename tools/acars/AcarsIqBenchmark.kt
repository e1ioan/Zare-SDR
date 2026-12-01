import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*
import java.lang.management.ManagementFactory
import java.util.concurrent.locks.LockSupport

/** Host-only sustained stream benchmark using the independent fixture on simultaneous synthetic carriers. */
fun main(args: Array<String>) {
    val preset=AviationPresets.acars.first{it.id==args[0]}
    val repeats=args[1].toInt().also{require(it in 1..30)}
    val paced=args.getOrNull(2)=="paced"
    val plan=preset.acarsPlan();val iq=AcarsIqFixtures.generate(plan)
    val clock=IqClock("benchmark","one",plan.preferredRate,plan.centerHz)
    val bean=ManagementFactory.getThreadMXBean()
    fun cpu(): Long?=if(bean.isCurrentThreadCpuTimeSupported)bean.currentThreadCpuTime.takeIf{it>=0} else null
    val expected=plan.channelsHz.flatMapIndexed{i,f->AcarsIqFixtures.expected(i%4).map{"$f:$it"}}.sorted()
    val received=ArrayList<String>()
    fun collect(events: List<PacketOutput>) {
        for(e in events)if(e is PacketOutput.Data) {
            val r=e.report as AcarsIqReport
            received.add("${r.channelHz}:"+AcarsIqFixtures.payload(r))
        }
    }
    val worker=if(paced) AcarsIqWorker(plan,telemetry=IqTelemetry(object: IqWorkerRuntime{
        override fun cpuNanos()=cpu()
    })) else null
    val engine=if(paced)null else AcarsIqEngine(plan)
    val started=System.nanoTime();val cpuStart=cpu()
    var first=0L
    repeat(repeats) {
        var at=0
        while(at<iq.size/2) {
            val count=minOf(16384,iq.size/2-at)
            val block=iq.copyOfRange(at*2,(at+count)*2)
            if(worker!=null) {
                val deadline=started+first/plan.preferredRate*1_000_000_000L+first%plan.preferredRate*1_000_000_000L/plan.preferredRate
                while(true){val wait=deadline-System.nanoTime();if(wait<=0)break;LockSupport.parkNanos(wait)}
                check(worker.offer(block,count,first,clock)){"Paced worker refused input; drops=${worker.droppedBlocks}"}
                collect(worker.drain())
            } else collect(engine!!.process(block,count,first,clock))
            first+=count;at+=count
        }
    }
    if(worker!=null) {
        worker.finish();check(worker.awaitClosed(3000));check(worker.failure==null)
        collect(worker.drain());check(worker.droppedBlocks==0L && worker.evictedEvents==0L)
    } else collect(engine!!.finish())
    val wall=(System.nanoTime()-started)/1e9
    check(received.sorted()==List(repeats){expected}.flatten().sorted())
    val duration=first.toDouble()/plan.preferredRate
    if(worker!=null) {
        val s=worker.telemetry.snapshot()
        println("IQ_BENCH ${preset.id} mode=paced channels=${plan.channelsHz.size} sourceSeconds=$duration wallSeconds=$wall workerCpuSeconds=${s.cpuNanos/1e9} engineWallSeconds=${s.wallNanos/1e9} highWater=${s.highWater}/${s.capacity} drops=${worker.droppedBlocks} frames=${received.size} blocks=${s.blocks} inputSeconds=${s.inputNanos/1e9} cpuInputRatio=${if(s.cpuInputNanos>0)s.cpuNanos.toDouble()/s.cpuInputNanos else null} wallInputRatio=${s.wallNanos.toDouble()/s.inputNanos} queueWaitAvgMs=${s.waitNanos/1e6/s.blocks} queueWaitMaxMs=${s.maxWaitNanos/1e6} discardedQueued=${s.discardedQueued} engineResets=${s.engineResets} crcFailures=${s.crcFailures}")
        worker.close()
    } else println("IQ_BENCH ${preset.id} mode=offline channels=${plan.channelsHz.size} sourceSeconds=$duration wallSeconds=$wall callerCpuSeconds=${cpuStart?.let{a->cpu()?.let{(it-a)/1e9}}} frames=${received.size}")
}
