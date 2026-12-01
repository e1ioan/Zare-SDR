package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.io.RandomAccessFile

/** Stream explicit offline IQ or original-clock FM discriminator WAV.
 * iq FILE actualRate [readBytes]; wav FILE [readBytes]. Never an app importer.
 * stdout TSV fields compatible with oracle TSV; compact stderr summary. */
fun main(args:Array<String>) {
    require(args.size>=2)
    var frames=0;var samples=0L;val started=System.nanoTime()
    fun output(events:List<Rs41Event>) {
        for(e in events)if(e is Rs41Event.Frame) {
            val f=e.frame;val p=f.position
            println(listOf(f.serial,f.frameNumber,p?.latitude,p?.longitude,p?.ellipsoidAltitudeMetres,
                p?.horizontalMetresPerSecond,p?.trackDegrees,p?.verticalMetresPerSecond,p?.satellites).joinToString("\t"))
            frames++
        }
    }
    when(args[0]) {
        "iq"->{
            require(args.size in 3..4);val rate=args[2].toInt();val size=args.getOrNull(3)?.toInt() ?: 32768;require(size in 1..32768)
            val engine=Rs41IqEngine();val source=IqClock("offline-iq","0",rate,402000000)
            File(args[1]).inputStream().buffered().use {input->
                val read=ByteArray(size);val block=ByteArray(32768);var pending=0
                while(true) {
                    val n=input.read(read);if(n<0)break
                    var at=0
                    while(at<n) {
                        val count=minOf(n-at,block.size-pending);read.copyInto(block,pending,at,at+count);pending+=count;at+=count
                        val even=pending and -2
                        if(even>0){output(engine.process(block,even/2,samples,source));samples+=even/2}
                        if(pending%2!=0)block[0]=block[pending-1];pending%=2
                    }
                }
                require(pending==0){"Truncated CU8 I/Q pair"}
            }
            output(engine.finish())
        }
        "wav"->{
            require(args.size in 2..3);val size=args.getOrNull(2)?.toInt() ?: 4096;require(size in 1..32768)
            val engine=Rs41AudioEngine()
            RandomAccessFile(args[1],"r").use {f->
                fun text(n:Int)=ByteArray(n).also{f.readFully(it)}.toString(Charsets.US_ASCII)
                fun u16()=f.readUnsignedByte() or (f.readUnsignedByte() shl 8)
                fun u32()=u16().toLong() or (u16().toLong() shl 16)
                require(text(4)=="RIFF");val stop=u32()+8;require(stop<=f.length() && text(4)=="WAVE")
                var rate=0;var bits=0;var format=0;var channels=0;var dataAt=-1L;var dataSize=0L
                while(f.filePointer+8<=stop) {
                    val id=text(4);val n=u32();val end=Math.addExact(f.filePointer,n);require(end<=stop)
                    if(id=="fmt "){require(n>=16);format=u16();channels=u16();rate=u32().toInt();u32();u16();bits=u16()}
                    if(id=="data"){require(dataAt<0);dataAt=f.filePointer;dataSize=n}
                    f.seek(end+(n and 1))
                }
                require(dataAt>=0 && format==1 && channels==1 && rate in 16000..96000 && bits in listOf(8,16))
                val width=bits/8;require(dataSize%width==0L);f.seek(dataAt);var remaining=dataSize
                val source=PacketClock("offline-fm-wav","0",rate)
                while(remaining>0) {
                    val n=minOf(size.toLong(),remaining/width).toInt();val pcm=FloatArray(n)
                    for(i in 0 until n)pcm[i]=if(width==1)(f.readUnsignedByte()-128)/128f else u16().toShort()/32768f
                    output(engine.process(pcm,n,samples,source));samples+=n;remaining-=n*width
                }
            }
            output(engine.finish())
        }
        else->error("Use iq FILE rate [readBytes] or wav FILE [readSamples]")
    }
    System.err.println("frames=$frames sourceSamples=$samples hostMillis=${(System.nanoTime()-started)/1e6}")
}
