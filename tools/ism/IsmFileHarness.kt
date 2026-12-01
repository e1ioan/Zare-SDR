package dev.carpathian.sdr.core.decoders.ism
import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
/** Stream finite CU8. Args: FILE actualRate [readBytes]. Nominal test center
 * 433.920 MHz; no calibrated transmitter-frequency claim. stdout TSV. */
fun main(args:Array<String>) {
    require(args.size in 2..3);val rate=args[1].toInt();val size=args.getOrNull(2)?.toInt() ?: 32768;require(size in 1..32768)
    val engine=IsmIqEngine();val source=IqClock("offline-iq","0",rate,433920000)
    var first=0L;var reports=0;val started=System.nanoTime()
    fun output(events:List<IsmEvent>) {
        for(e in events)if(e is IsmEvent.Reading) {
            val r=e.reading
            println(listOf(r.model,r.deviceId,r.channel ?: "-",r.temperatureCelsius,r.humidityPercent ?: "-",r.batteryOk?.let{if(it)1 else 0} ?: "-",r.integrity,r.repetitions,r.bits.bitCount,r.bits.hex,e.observedSample).joinToString("\t"));reports++
        }
    }
    File(args[0]).inputStream().buffered().use {input->
        val read=ByteArray(size);val block=ByteArray(32768);var pending=0
        while(true) {
            val n=input.read(read);if(n<0)break;var at=0
            while(at<n) {
                val count=minOf(n-at,block.size-pending);read.copyInto(block,pending,at,at+count);pending+=count;at+=count
                val even=pending and -2
                if(even>0){output(engine.process(block,even/2,first,source));first+=even/2}
                if(pending%2!=0)block[0]=block[pending-1];pending%=2
            }
        }
        require(pending==0){"Truncated CU8 I/Q pair"}
    }
    output(engine.finish());System.err.println("reports=$reports sourceSamples=$first hostMillis=${(System.nanoTime()-started)/1e6}")
}
