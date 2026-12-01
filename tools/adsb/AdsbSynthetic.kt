package dev.carpathian.sdr.core.decoders.adsb.validation

import dev.carpathian.sdr.core.decoders.adsb.ModeSFrame
import java.io.File
import kotlin.math.*

private fun withParity(hex:String,overlay:Int=0):ByteArray {
    val b=ModeSFrame.fromHex(hex).copyBytes();for(i in b.size-3 until b.size)b[i]=0
    val syndrome=ModeSFrame.crc(b) xor overlay
    for(i in 0..2)b[b.size-3+i]=(syndrome ushr (16-8*i)).toByte()
    return b
}
/** Supplemental RF stream from protocol frames, exact aperture integration. */
private fun synth(frames:List<ByteArray>,rate:Int,tailUs:Double=300.0):ByteArray {
    val pulses=mutableListOf<Pair<Double,Double>>()
    for((index,frame) in frames.withIndex()) {
        val start=5.0+index*250
        for(a in listOf(0.0,1.0,3.5,4.5))pulses.add(start+a to start+a+.5)
        for(bit in 0 until frame.size*8){
            val offset=if(frame[bit/8].toInt() and (128 ushr (bit%8))!=0)0.0 else .5
            val at=start+8+bit+offset;pulses.add(at to at+.5)
        }
    }
    val stop=5.0+(frames.size-1)*250+8+frames.last().size*8+tailUs
    return ByteArray(ceil(stop*rate/1e6).toInt()*2).also{out->
        var p=0
        for(i in 0 until out.size/2){
            val lo=i*1e6/rate;val hi=(i+1.0)*1e6/rate
            while(p<pulses.size && pulses[p].second<=lo)p++
            var energy=0.0;var q=p
            while(q<pulses.size && pulses[q].first<hi){energy+=max(0.0,min(hi,pulses[q].second)-max(lo,pulses[q].first));q++}
            out[2*i]=(127.5+75*energy/(hi-lo)).roundToInt().coerceIn(0,255).toByte();out[2*i+1]=128.toByte()
        }
    }
}
internal fun supplementalCu8Cases(root: File): List<Triple<String, Int, ByteArray>> {
    val cases = mutableListOf<Triple<String, Int, ByteArray>>()
    val long=ModeSFrame.fromHex(root.resolve("published.hex").readLines()[0]).copyBytes()
    val bad=long.copyOf().also{it[6]=(it[6].toInt() xor 1).toByte()}
    val df18=long.copyOf().also{it[0]=0x90.toByte()}.let{withParity(it.joinToString(""){b->"%02X".format(b.toInt() and 255)})}
    val ap=withParity("20000000000000",0x4840d6)
    val short=withParity("584840D6000000")
    for(rate in listOf(2000000,2048000)){
        cases.add(Triple("parity-$rate",rate,synth(listOf(ap,long,ap,short,bad,df18),rate)))
        cases.add(Triple("short-eof-$rate",rate,synth(listOf(short),rate,0.0)))
        cases.add(Triple("truncated-long-$rate",rate,synth(listOf(long),rate,-1.0)))
    }
    cases.add(Triple("uniform-noise",2048000,ByteArray(131072).also{java.util.Random(1090).nextBytes(it)}))
    cases.add(Triple("gaussian-noise",2048000,ByteArray(131072).also{a->val rng=java.util.Random(17);for(i in a.indices)a[i]=(127.5+rng.nextGaussian()*25).roundToInt().coerceIn(0,255).toByte()}))
    return cases
}
