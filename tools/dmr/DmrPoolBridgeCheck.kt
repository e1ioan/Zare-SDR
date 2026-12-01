package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.NativeDmr
import dev.carpathian.sdr.core.decoders.voice.VoiceDataEvent
import java.io.File

object DmrPoolBridgeCheck {
    external fun create(): Long

    external fun pushCs16(
        handle: Long,
        iq: ByteArray,
        first: Long,
        generation: Int,
        gap: Boolean,
        rate: Int,
        center: Long,
    ): Boolean

    external fun push(
        handle: Long,
        iq: ByteArray,
        first: Long,
        generation: Int,
        gap: Boolean,
        rate: Int = 1_024_000,
        center: Long = 433_000_000L,
    ): Boolean

    external fun destroy(handle: Long)

    @JvmStatic
    fun main(args: Array<String>) {
        System.loadLibrary("sdr_dsp")
        val pool = create()
        val route = DmrPoolNative.attach(pool, 1024000, 433000000, 433100000, 8)
        val origin = (1L shl 42) + 17
        val ticket = 42L
        val pooled =
            NativeDmr.openPooled("jni", "test", 1024000, 433000000, 433100000, origin, ticket)
        val legacy = NativeDmr.open("jni", "test", 1024000, 433000000, 433100000, origin, ticket)
        NativeDmr.enableCallEvents(pooled)
        NativeDmr.enableCallEvents(legacy)
        check(NativeDmr.dataApiVersion() == VoiceDataEvent.ABI_VERSION)
        val pcm = ShortArray(770)
        val timing = LongArray(9)
        val a = ShortArray(160)
        val b = ShortArray(160)
        val af = LongArray(23)
        val bf = LongArray(23)
        val ac = LongArray(17)
        val bc = LongArray(17)
        var voice = 0
        var calls = 0
        var data = 0
        fun compare() {
            while (NativeDmr.read(pooled, ticket, a, af)) {
                check(
                    NativeDmr.read(legacy, ticket, b, bf) &&
                        a.contentEquals(b) &&
                        af.contentEquals(bf)
                )
                voice++
            }
            check(!NativeDmr.read(legacy, ticket, b, bf))
            while (NativeDmr.readEvent(pooled, ticket, ac)) {
                check(NativeDmr.readEvent(legacy, ticket, bc) && ac.contentEquals(bc))
                calls++
            }
            check(!NativeDmr.readEvent(legacy, ticket, bc))
            val ad = LongArray(28)
            val bd = LongArray(28)
            val at = ByteArray(4096)
            val bt = ByteArray(4096)
            while (NativeDmr.readData(pooled, ticket, ad, at)) {
                check(
                    NativeDmr.readData(legacy, ticket, bd, bt) &&
                        ad.contentEquals(bd) &&
                        at.contentEquals(bt)
                )
                data++
            }
            check(!NativeDmr.readData(legacy, ticket, bd, bt))
        }
        try {
            var first = origin
            File(args[0]).inputStream().buffered().use { input ->
                while (true) {
                    val iq = input.readNBytes(32768)
                    if (iq.isEmpty()) break
                    check(push(pool, iq, first, 7, false))
                    val end = first + iq.size / 2
                    val deadline = System.nanoTime() + 3_000_000_000
                    var count: Int
                    do {
                        count = DmrPoolNative.read(route, pcm, timing)
                        if (count < 0) Thread.yield()
                        check(System.nanoTime() < deadline)
                    } while (count < 0)
                    check(
                        timing
                            .copyOfRange(1, 5)
                            .contentEquals(longArrayOf(7, 433000000, 1024000, origin))
                    )
                    check(timing[6] == first && timing[7] == end && timing[8] == 1L)
                    check(DmrPoolNative.current(route, timing[0]))
                    check(NativeDmr.processPcm(pooled, pcm, count, timing[5], first, end, ticket))
                    check(NativeDmr.process(legacy, iq, iq.size, first, ticket))
                    compare()
                    first = end
                }
            }
            val deadline = System.nanoTime() + 3_000_000_000
            while (!DmrPoolNative.reached(route, 7, first)) {
                check(System.nanoTime() < deadline)
                Thread.yield()
            }
            check(DmrPoolNative.detach(route))
            check(DmrPoolNative.read(route, pcm, timing) == -1)
            NativeDmr.finish(pooled, ticket)
            NativeDmr.finish(legacy, ticket)
            compare()
            check(!NativeDmr.processPcm(pooled, pcm, 0, 0, first, first + 1, ticket))
            check(voice > 0 || data > 0)
            check(DmrPoolNative.retire(route))
            check(!DmrPoolNative.current(route, timing[0]))
            println(
                "PASS production pool and DMR JNI with EOF/retirement: speech=$voice calls=$calls data=$data"
            )
        } finally {
            DmrPoolNative.retire(route)
            DmrPoolNative.detach(route)
            DmrPoolNative.release(route)
            NativeDmr.close(pooled)
            NativeDmr.close(legacy)
            destroy(pool)
        }
    }
}
