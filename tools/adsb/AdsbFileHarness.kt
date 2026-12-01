package dev.carpathian.sdr.core.decoders.adsb
import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
/** Stream finite raw CU8 without the app's five-second IQ-reference limit.
 * Args: file sampleRate [readBytes=32768]. Center is exactly 1090 MHz.
 * stdout: AVR frame lines; stderr: compact counters. */
fun main(args:Array<String>) {
    require(args.size in 2..3)
    val source=IqClock("offline","0",args[1].toInt(),1090000000)
    val size=args.getOrNull(2)?.toInt() ?: 32768;require(size in 1..65536)
    val engine=AdsbIqEngine();var first=0L;var frames=0
    fun output(events:List<AdsbEvent>){for(e in events)if(e is AdsbEvent.Frame){println("*${e.decoded.frame.hex};");frames++}}
    val started=System.nanoTime()
    File(args[0]).inputStream().buffered().use {input->
        val read=ByteArray(size);val block=ByteArray(65536);var pending=0
        while(true) {
            val n=input.read(read);if(n<0)break
            var at=0
            while(at<n) {
                val count=minOf(n-at,block.size-pending);read.copyInto(block,pending,at,at+count);pending+=count;at+=count
                val even=pending and -2
                if(even>0){output(engine.process(block,even/2,first,source));first+=even/2}
                if(pending%2!=0)block[0]=block[pending-1]
                pending%=2
            }
        }
        require(pending==0){"Truncated CU8 I/Q pair"}
    }
    output(engine.finish())
    System.err.println("frames=$frames samples=$first sourceSeconds=${first.toDouble()/source.sampleRate} elapsedMs=${(System.nanoTime()-started)/1e6} candidates=${engine.candidates}")
}
