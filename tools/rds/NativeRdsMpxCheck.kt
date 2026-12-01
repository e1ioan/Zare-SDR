import dev.carpathian.sdr.core.decoders.rds.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
fun main(args:Array<String>) {
    val independent=args.getOrNull(1)=="pifmrds"
    val file=File(args[0])
    require(file.length() in 4..(256000L*4*60)) { "Fixture must be at most 60 seconds of 256 kHz float MPX" }
    val bytes=file.inputStream().use { it.readNBytes(256000*4*60+1) }
    require(bytes.size<=256000*4*60)
    require(bytes.size%4==0)
    val b=ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
    val a=FloatArray(bytes.size/4){b.float}
    val events=mutableListOf<RdsEvent>()
    RdsMpxPipeline(events::add).use {engine->
        engine.start("native","synthetic-iq",0)
        var i=0
        while(i<a.size){ val n=minOf(4096,a.size-i);engine.accept(a.copyOfRange(i,i+n),i.toLong());i+=n }
        engine.endOfInput()
    }
    val matched =
        events.filterIsInstance<RdsEvent.Station>().firstOrNull { e ->
            e.value.pi == 0xD3C2 &&
                e.value.ps == (if (independent) "PIFM RDS" else "TEST FM") &&
                e.value.psComplete &&
                e.value.radioText ==
                    (if (independent) "INDEPENDENT RDS" else "HELLO FROM ZARE RDS") &&
                e.value.radioTextComplete &&
                e.value.pty == (if (independent) 0 else 10) &&
                e.value.tp == true &&
                e.value.ta == independent
        }
    println(
        "native FM->MPX->RDS events=${events.size} validated=${events.filterIsInstance<RdsEvent.Status>().lastOrNull()?.validGroups}"
    )
    check(matched != null) { "Synthetic IQ native WFM tap did not recover expected station fields" }
    println(
        "FRAME ${matched.value.pi}-${matched.value.ps?.replace(' ', '_')} ${checkNotNull(matched.provenance.sourceSampleIndex ?: matched.provenance.recoveredMpxSample)}"
    )
    println("PASS synthetic IQ => native WFM => float MPX => RDS full station")
}
