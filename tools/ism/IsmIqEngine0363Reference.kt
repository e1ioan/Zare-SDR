// Frozen Zare 0.36.3 engine, test-only; GPL-3.0-or-later.
package dev.carpathian.sdr.core.decoders.ism
import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.math.*
class IsmIqEngine0363Reference:AutoCloseable {
    private var source:IqClock?=null;private var next:Long?=null;private var closed=false
    private var frontend:Frontend?=null;private var pulses:IsmPulseDecoder?=null
    private var output:MutableList<IsmEvent>?=null;private var tick=0L
    private var smooth=0.0;private var noise=0.0;private var peak=.03;private var level=false
    private var edge=0L;private var highWidth=0.0;private var haveHigh=false
    private val recent=LinkedHashMap<String,Long>()
    private class Frontend(val rate:Int) {
        val factor=rate/256000
        val taps=DoubleArray(16*factor+1){i->val n=16*factor+1;val t=i-(n-1)/2;val f=100000.0/rate
            (if(t==0)2*f else sin(2*PI*f*t)/(PI*t))*(.54-.46*cos(2*PI*i/(n-1)))}.also{a->val sum=a.sum();for(i in a.indices)a[i]/=sum}
        private val re=DoubleArray(taps.size);private val im=DoubleArray(taps.size);private var at=0;private var phase=0
        var magnitude=0.0;private set
        fun push(r:Double,i:Double):Boolean {
            re[at]=r;im[at]=i;at=(at+1)%re.size
            if(++phase<factor)return false
            phase=0;var p=at;var a=0.0;var b=0.0
            for(k in taps.indices){if(--p<0)p=re.lastIndex;a+=re[p]*taps[k];b+=im[p]*taps[k]}
            magnitude=hypot(a,b);return true
        }
    }
    fun process(iq:ByteArray,count:Int,first:Long,clock:IqClock,discontinuity:String?=null):List<IsmEvent> {
        validate(iq,count,first,clock);check(!closed);val events=ArrayList<IsmEvent>();output=events
        try {
            if(source!=clock || next!=first || discontinuity!=null) {
                events.add(reset(discontinuity ?: "Source/segment/clock changed"));source=clock;edge=first
                val f=Frontend(clock.sampleRate);frontend=f
                pulses=IsmPulseDecoder {r,sample->
                    val key=r.model+":"+r.deviceId+":"+r.channel+":"+r.bits.hex
                    val previous=recent[key]
                    if(previous==null || sample-previous>clock.sampleRate/2) {
                        if(recent.size==128)recent.remove(recent.keys.first());recent.remove(key);recent[key]=sample
                        val corrected=2*sample-(f.taps.size-1)
                        if(corrected>=0)output!!.add(IsmEvent.Reading(clock,sample,corrected,r))
                    }
                }
            }
            val f=frontend!!
            for(n in 0 until count) {
                val r=((iq[2*n].toInt() and 255)-127.5)/127.5;val i=((iq[2*n+1].toInt() and 255)-127.5)/127.5
                if(!f.push(r,i))continue
                tick=first+n;smooth+=(f.magnitude-smooth)*.45
                peak=max(smooth,noise+(peak-noise)*(if(!level && tick-edge>clock.sampleRate/100).9998 else .99999))
                val range=max(.025,peak-noise)
                val threshold=max(noise*(if(level)1.5 else 2.0),noise+range*(if(level).25 else .45))
                val newLevel=smooth>threshold
                noise+=(smooth-noise)*(if(smooth<noise).02 else .001)
                if(newLevel!=level && tick-edge>=clock.sampleRate/40000) {
                    val us=(tick-edge)*1e6/clock.sampleRate
                    if(level) {highWidth=us;haveHigh=true;pulses!!.lowStarted()}
                    else if(haveHigh){pulses!!.low(highWidth,us,tick,true)}
                    edge=tick;level=newLevel
                }
                if(!level && haveHigh)pulses!!.low(highWidth,(tick-edge)*1e6/clock.sampleRate,tick)
            }
            next=first+count
        } finally {output=null}
        return events.toList()
    }
    fun reset(reason:String):IsmEvent.Gap {
        check(!closed);source=null;next=null;frontend=null;pulses=null;recent.clear();smooth=0.0;noise=0.0;peak=.03;level=false;edge=0;haveHigh=false
        return IsmEvent.Gap(reason.take(200))
    }
    fun finish():List<IsmEvent>{check(!closed);closed=true;frontend=null;pulses=null;return listOf(IsmEvent.End(source,next))}
    override fun close(){closed=true;frontend=null;pulses=null;recent.clear()}
    companion object {
        const val MAX_COMPLEX_SAMPLES=16384
        fun accepts(rate:Int,center:Long)=(rate==1024000 || rate==2048000) && center in 433050000..434790000
        fun validate(iq:ByteArray,count:Int,first:Long,clock:IqClock) {
            require(accepts(clock.sampleRate,clock.hardwareCenterHz)){"ISM OOK: actual 1.024/2.048 MS/s in 433.05..434.79 MHz"}
            require(count in 1..MAX_COMPLEX_SAMPLES && count<=iq.size/2 && first>=0 && first<=Long.MAX_VALUE/2-count)
            clock.utcMillis(first);clock.utcMillis(first+count)
        }
    }
}
