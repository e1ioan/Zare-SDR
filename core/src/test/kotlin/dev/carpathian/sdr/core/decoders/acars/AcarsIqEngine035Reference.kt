// Frozen unmodified 0.35 IQ implementation; test only, never runtime.
package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import kotlin.math.*

/** All configured channels receive every CU8 block; there is no scan or hardware retuning.
 * Bounded moving-average CIC equivalent avoids growing integrator states. Channel
 * FIR rejects adjacent channels BEFORE envelope detection; existing PCM modem is reused. */
class AcarsIqEngine035Reference(val plan: AcarsChannelPlan) : AutoCloseable {
    companion object {
        const val MAX_COMPLEX_SAMPLES = 16384
        fun validate(plan: AcarsChannelPlan, iq: ByteArray, count: Int, first: Long, source: IqClock) {
            require(count in 1..MAX_COMPLEX_SAMPLES && count <= iq.size/2)
            require(first >= 0 && first <= Long.MAX_VALUE/2-count) { "Complex sample arithmetic overflow" }
            require(plan.accepts(source.sampleRate,source.hardwareCenterHz)) { "Incompatible rate/center/DC or band margin" }
            source.utcMillis(first); source.utcMillis(first+count)
        }
        private val taps: DoubleArray = run {
            val n=129;val f=6500.0/128000
            val h=DoubleArray(n) { k -> val t=k-(n-1)/2
                (if(t==0)2*f else sin(2*PI*f*t)/(PI*t))*(0.42-0.5*cos(2*PI*k/(n-1))+0.08*cos(4*PI*k/(n-1))) }
            val sum=h.sum();DoubleArray(n){h[it]/sum}
        }
    }
    private var source: IqClock? = null
    private var next: Long? = null
    private var channels = emptyList<Channel>()
    private var closed = false
    var rejectedCandidates = 0L; private set
    var acceptedBlocks = 0L; private set
    private inner class Channel(val frequency: Long, val clock: IqClock, val origin: Long) {
        private val factor=clock.sampleRate/128000
        private val mask=factor-1
        private val inv=1.0/factor
        private val historyR=Array(3){DoubleArray(factor)}
        private val historyI=Array(3){DoubleArray(factor)}
        private val sumR=DoubleArray(3);private val sumI=DoubleArray(3)
        private var pos=0;private var phase=0
        private val firR=DoubleArray(taps.size);private val firI=DoubleArray(taps.size)
        private var firPos=0;private var firPhase=0
        private val angle=-2*PI*(frequency-clock.hardwareCenterHz)/clock.sampleRate
        private val cs=cos(angle);private val sn=sin(angle)
        private var oscR=1.0;private var oscI=0.0;private var oscTicks=0
        private var carrier=0.0
        private val alpha=1-exp(-2*PI*15/64000)
        private val pcm=FloatArray(MAX_COMPLEX_SAMPLES/16) // max output at supported rates
        private var count=0
        private var pcmNext=0L
        private val pcmClock=PacketClock(clock.sourceId,clock.segmentId,64000,clock.hardwareCenterHz,
            frequency-clock.hardwareCenterHz,null)
        private val modem=AcarsEngine035Reference()
        private val stride=clock.sampleRate/64000
        // Three D-point moving averages, then 129 taps at 128k. Twice source-tick delay.
        private val delayTwice=3L*(factor-1)+128L*factor
        fun push(r: Double, i: Double) {
            var x=r*oscR-i*oscI;var y=r*oscI+i*oscR
            val nr=oscR*cs-oscI*sn;oscI=oscI*cs+oscR*sn;oscR=nr
            if(++oscTicks==4096) {
                val norm=hypot(oscR,oscI);oscR/=norm;oscI/=norm;oscTicks=0
                // Rebase bounded boxcar sums to prevent long-run roundoff accumulation.
                for(stage in 0..2){sumR[stage]=historyR[stage].sum();sumI[stage]=historyI[stage].sum()}
            }
            for(stage in 0..2) {
                sumR[stage]+=x-historyR[stage][pos];historyR[stage][pos]=x;x=sumR[stage]*inv
                sumI[stage]+=y-historyI[stage][pos];historyI[stage][pos]=y;y=sumI[stage]*inv
            }
            pos=(pos+1) and mask
            if(++phase<factor)return
            phase=0;firR[firPos]=x;firI[firPos]=y
            if(++firPos==taps.size)firPos=0
            if(++firPhase<2)return
            firPhase=0
            var real=0.0;var imag=0.0;var at=firPos
            for(k in taps.indices){if(--at<0)at=taps.lastIndex;real+=taps[k]*firR[at];imag+=taps[k]*firI[at]}
            val envelope=hypot(real,imag)
            carrier+=alpha*(envelope-carrier)
            pcm[count++]=(envelope-carrier).toFloat()
        }
        fun report(block: AcarsBlock): AcarsIqReport? {
            val observed=origin+(block.observedSample+1)*stride-1
            val corrected=2*observed-delayTwice
            if(corrected<2*origin)return null // never assign unknown pre-segment samples
            return AcarsIqReport(block,clock,frequency,observed,corrected)
        }
        fun drain(out: MutableList<PacketOutput>) {
            if(count==0)return
            val before=modem.rejectedCandidates
            modem.process(pcm,count,pcmNext,pcmClock).forEach { block ->
                report(block)?.let {out.add(PacketOutput.Data(it));acceptedBlocks++}
            }
            rejectedCandidates+=modem.rejectedCandidates-before
            pcmNext+=count;count=0
        }
        fun finish(out: MutableList<PacketOutput>) {
            modem.finish().forEach { block ->report(block)?.let {out.add(PacketOutput.Data(it));acceptedBlocks++} }
        }
    }
    fun process(iq: ByteArray, count: Int, first: Long, clock: IqClock): List<PacketOutput> {
        validate(plan,iq,count,first,clock);check(!closed)
        val out=ArrayList<PacketOutput>()
        if(source!=clock || next!=first) {
            channels=plan.channelsHz.map {Channel(it,clock,first)}
            source=clock;out.add(PacketOutput.Gap("ACARS IQ source/segment/clock changed"))
        }
        for(n in 0 until count) {
            val r=((iq[2*n].toInt() and 255)-127.5)/127.5
            val i=((iq[2*n+1].toInt() and 255)-127.5)/127.5
            for(channel in channels)channel.push(r,i)
        }
        channels.forEach {it.drain(out)}
        next=first+count
        return out
    }
    fun reset() { check(!closed);channels=emptyList();source=null;next=null }
    /** Drain modem decisions supported by existing channel PCM only; no RF/filter tail is invented. */
    fun finish(): List<PacketOutput> {
        check(!closed);val out=ArrayList<PacketOutput>()
        channels.forEach {it.finish(out)};out.add(PacketOutput.End);close();return out
    }
    override fun close() { channels=emptyList();source=null;next=null;closed=true }
}
