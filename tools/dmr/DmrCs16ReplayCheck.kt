package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.File
import java.util.concurrent.locks.LockSupport

/** Host-only acquisition shim; production pool, routes, both JNI bridges and VoiceHost. */
object DmrCs16ReplayCheck {
    private fun waitFor(ready: () -> Boolean) {
        val deadline=System.nanoTime()+5_000_000_000L
        while(!ready()) {check(System.nanoTime()<deadline) { "CS16 route timeout" };LockSupport.parkNanos(200_000)}
    }
    @JvmStatic fun main(args: Array<String>) {
        require(args.size in 5..6) { "CS16-file rate center channel voice|sms|rmc|keyed|bp|bp-other-channel|bp-no-key|muted|idle|idle-twice [algorithm]" }
        val file=File(args[0]);val rate=args[1].toInt();val center=args[2].toLong();val channel=args[3].toLong()
        val expected=args[4]
        val basic = expected=="bp" || expected=="bp-other-channel"
        val algorithm=if (basic) VoiceKeySpec.MOTOROLA_BP else args.getOrNull(5)?.toInt()
        System.loadLibrary("sdr_dsp")
        val runtime=object: IqWorkerRuntime {}
        val pool=DmrPoolBridgeCheck.create()
        VoiceHost({s,f,t->NativeDmrBackend(s,f,t)},runtime).use { host ->
            host.beginSource("cs16-replay",true);host.setEnabled(true)
            val key=if (basic) byteArrayOf(0xe2.toByte(),0x2d) else algorithm?.let { ByteArray(VoiceKeySpec.keyBytes(it)) { i->i.toByte() } }
            if(key!=null)try {
                check(host.loadKey(VoiceKeySpec(algorithm!!,if (basic) 0 else 7,if (expected=="bp-other-channel") channel+12500 else channel),key).state==VoiceKeyLoadState.LOADED)
            } finally {key.fill(0)}
            val route=DmrPoolRoute(host,"cs16-replay",pool,rate,16,{center},{(channel-center).toInt()},
                {g,h->g==7 && h==center},{error(it)},runtime)
            val source=VoiceSource(IqClock("cs16-replay","segment",rate,center),channel)
            var frames=0;var keyed=0;var messages=0;var positions=0;var calls=0
            var seenHeaderless = false; var seenApplied = false
            var lastIdle: DmrIdleObservation? = null
            var lastShort: DmrShortControl? = null
            var first=(1L shl 42)+17
            fun drain() {
                host.snapshot().signalling?.let { signal ->
                    signal.idle?.let { lastIdle = it }
                    signal.shortLc?.let { lastShort = it }
                }
                while(true) {val a=host.pollAudio()?:break;check(host.deliver(a) {
                    check(it.sample>= (1L shl 42) && it.third in 0..2)
                    frames++;if(it.call.decrypted)keyed++
                    if (basic) check(it.call.bpKeyApplied && it.call.noAlgorithmHeader && it.call.keyId==null)
                })}
                for(e in host.drainDataEvents().events)check(host.deliverData(e) {
                    check(it.source.clock.sampleRate==source.clock.sampleRate)
                    if(it.kind==VoiceDataKind.MESSAGE)messages++
                    if(it.kind==VoiceDataKind.LOCATION_REPORT)positions++
                })
                for (event in host.drainCallEvents().events) {
                    calls++
                    seenHeaderless = seenHeaderless || event.call.noAlgorithmHeader
                    seenApplied = seenApplied || event.call.bpKeyApplied
                }
            }
            try {
                route.start();check(route.awaitReady())
                file.inputStream().buffered().use { input ->
                    var block=0
                    while(true) {
                        val n=intArrayOf(16384,997,4096)[block++%3]
                        val iq=input.readNBytes(n*4);if(iq.isEmpty())break
                        val prior=host.snapshot().inputNanos
                        check(DmrPoolBridgeCheck.pushCs16(pool,iq,first,7,false,rate,center));first+=iq.size/4
                        waitFor {host.snapshot().inputNanos>prior};check(host.snapshot().nextComplexSample==first)
                        drain()
                    }
                }
                route.finish(PoolRoute.Fence(7,first));waitFor {host.control().finished}
                check(host.control().failure==null);drain()
                when(expected) {
                    "idle", "idle-twice"-> {
                        val runs = if (expected=="idle-twice") 2 else 1
                        val idle = checkNotNull(lastIdle)
                        val lc = checkNotNull(lastShort)
                        check(idle.slotMask==3 && idle.color==1 && idle.slot1Bursts==101L && idle.slot2Bursts==101L) { idle }
                        check(lc.value==0 && lc.count>=50) { lc }
                        check(idle.first.sample>(1L shl 42) && idle.last>idle.first)
                        check(frames==0 && calls==0 && messages==0 && positions==0)
                        check(host.snapshot().signalling?.idle==idle)
                        val groups = host.snapshot().signalHistory
                        check(groups.size==2*runs && groups.sumOf { it.repetitions }==252L*runs)
                        check(groups.count { it.observation is DmrIdleObservation && it.repetitions==202L }==runs)
                        check(groups.count { it.observation is DmrShortControl && it.repetitions==50L }==runs)
                        println("IDLE TS1=${idle.slot1Bursts} TS2=${idle.slot2Bursts} CC=${idle.color} nullShortLC=${lc.count} groups=${groups.size} first=${idle.first} last=${idle.last}")
                        host.setEnabled(false)
                        check(host.snapshot().signalling==null)
                    }
                    "voice"->check(frames>0 && keyed==0)
                    "bp" -> check(frames>0 && keyed==frames && seenHeaderless && seenApplied)
                    "bp-other-channel", "bp-no-key" -> check(frames==0 && seenHeaderless && !seenApplied)
                    "keyed"->check(frames>0 && keyed==frames)
                    "sms"->check(messages==3)
                    "rmc"->check(positions==3)
                    "muted"->check(frames==0)
                    else->error("unknown expectation")
                }
                println("PASS CS16 $expected rate=$rate frames=$frames keyed=$keyed calls=$calls messages=$messages positions=$positions EOF=true")
            } finally {route.stop();route.awaitClosed();DmrPoolBridgeCheck.destroy(pool)}
        }
    }
}
