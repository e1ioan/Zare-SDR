// Frozen Zare 0.36.2 IQ reference, test-only; GPL-3.0-or-later.
package dev.carpathian.sdr.core.decoders.rs41
import dev.carpathian.sdr.core.decoders.*
import kotlin.math.*
class Rs41IqEngine0362Reference:AutoCloseable {
    private var source:IqClock?=null;private var next:Long?=null;private var closed=false
    private var filter:ComplexFir?=null;private var demod:Rs41Demodulator?=null
    private var prevR=0.0;private var prevI=0.0;private var havePrev=false
    private var tick=0L;private var delayTwice=0L
    private var output:MutableList<Rs41Event>?=null
    private val recent=LinkedHashMap<String,Long>()
    private class ComplexFir(val taps:DoubleArray,val factor:Int) {
        private val re=DoubleArray(taps.size);private val im=DoubleArray(taps.size)
        private var at=0;private var phase=0
        var real=0.0;private set
        var imaginary=0.0;private set
        fun push(r:Double,i:Double):Boolean {
            re[at]=r;im[at]=i;at=(at+1)%re.size
            if(++phase<factor)return false
            phase=0;var a=at;var sr=0.0;var si=0.0
            for(k in taps.indices){if(--a<0)a=re.lastIndex;sr+=re[a]*taps[k];si+=im[a]*taps[k]}
            real=sr;imaginary=si;return true
        }
    }
    fun process(iq:ByteArray,count:Int,first:Long,clock:IqClock,discontinuity:String?=null):List<Rs41Event> {
        validate(iq,count,first,clock);check(!closed);val events=ArrayList<Rs41Event>();output=events
        try {
            if(source!=clock || next!=first || discontinuity!=null) {
                events.add(reset(discontinuity ?: "Source/segment/clock changed"));source=clock
                val factor=clock.sampleRate/64000;val length=32*factor+1
                val taps=DoubleArray(length){i->val t=i-(length-1)/2;val f=12000.0/clock.sampleRate
                    (if(t==0)2*f else sin(2*PI*f*t)/(PI*t))*(.54-.46*cos(2*PI*i/(length-1)))}
                val total=taps.sum();for(i in taps.indices)taps[i]/=total
                filter=ComplexFir(taps,factor);delayTwice=(length-1).toLong()+factor
                demod=Rs41Demodulator(64000){frame,_->
                    val key=frame.serial+":"+frame.frameNumber
                    val prior=recent[key]
                    if(prior==null || tick-prior>clock.sampleRate/4) {
                        if(recent.size==128)recent.remove(recent.keys.first())
                        recent.remove(key);recent[key]=tick
                        val corrected=2*tick-delayTwice-2L*(demod?.delaySamples ?: 0)*factor
                        if(corrected>=0)output!!.add(Rs41Event.Frame(clock,tick,corrected,frame))
                    }
                }
            }
            val f=filter!!
            for(n in 0 until count) {
                val r=((iq[2*n].toInt() and 255)-127.5)/127.5;val i=((iq[2*n+1].toInt() and 255)-127.5)/127.5
                if(!f.push(r,i))continue
                val x=f.real;val y=f.imaginary
                if(havePrev){tick=first+n;demod!!.push(atan2(y*prevR-x*prevI,x*prevR+y*prevI),tick)}
                prevR=x;prevI=y;havePrev=true
            }
            next=first+count
        } finally {output=null}
        return events.toList()
    }
    fun reset(reason:String):Rs41Event.Gap {
        check(!closed);source=null;next=null;filter=null;demod=null;havePrev=false;recent.clear()
        return Rs41Event.Gap(reason.take(200))
    }
    fun finish():List<Rs41Event>{check(!closed);closed=true;filter=null;demod=null;return listOf(Rs41Event.End(source,next))}
    override fun close(){closed=true;filter=null;demod=null;recent.clear()}
    companion object {
        const val MAX_COMPLEX_SAMPLES=16384
        fun accepts(rate:Int,center:Long)=(rate==1024000 || rate==2048000) && center in 400150000..406000000
        fun validate(iq:ByteArray,count:Int,first:Long,source:IqClock) {
            require(accepts(source.sampleRate,source.hardwareCenterHz)){"RS41: centered 400.15..406 MHz CU8 at actual 1.024/2.048 MS/s"}
            require(count in 1..MAX_COMPLEX_SAMPLES && count<=iq.size/2)
            require(first>=0 && first<=Long.MAX_VALUE/2-count)
            source.utcMillis(first);source.utcMillis(first+count)
        }
    }
}

