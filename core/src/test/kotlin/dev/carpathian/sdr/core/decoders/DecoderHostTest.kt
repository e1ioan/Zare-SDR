package dev.carpathian.sdr.core.decoders

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.math.*

class DecoderHostTest {
    private fun plugin(reset: (String)->Unit = {}, action: (FloatArray,Int,Long,(DecoderOutput)->Unit)->Unit) = object : PcmDecoder {
        override val id="test";override val sampleRate=16000
        override fun open(emit:(DecoderOutput)->Unit)=object:DecoderSession {
            override fun process(pcm:FloatArray,count:Int,firstSample:Long)=action(pcm,count,firstSample,emit)
            override fun reset(clock:DecoderClock,reason:String) {reset(reason);emit(DecoderOutput.Status("RESET",reason))}
            override fun close() {}
        }
    }
    @Test fun copiesBorrowedPcmAndUsesSourceIndices() {
        val gate=CountDownLatch(1);val seen=mutableListOf<Pair<Long,Float>>()
        DecoderHost().use { h ->
            val s=h.start(plugin {p,_,i,_->gate.await();seen.add(i to p[0])})
            val b=FloatArray(128) {0.25f}; assertTrue(s.offer(b,128,1234,16000));b.fill(0f)
            gate.countDown();s.finish();assertTrue(s.awaitClosed(2000));assertEquals(listOf(1234L to 0.25f),seen)
        }
    }
    @Test fun slowAndFailingPluginsDoNotBlockProducerOrHealthyPlugin() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val seen=AtomicInteger()
        DecoderHost().use { h ->
            val slow=h.start(plugin {_,_,_,_->entered.countDown();release.await()},2)
            val bad=h.start(plugin {_,_,_,_->error("deliberate")})
            val good=h.start(plugin {_,_,_,_->seen.incrementAndGet()})
            val b=FloatArray(128)
            assertTrue(slow.offer(b,128,0,16000));assertTrue(entered.await(2,TimeUnit.SECONDS))
            bad.offer(b,128,0,16000)
            val start=System.nanoTime()
            repeat(40) {i->slow.offer(b,128,(i+1)*128L,16000)}
            assertTrue((System.nanoTime()-start)<500_000_000,"Producer waited for slow plugin")
            good.offer(b,128,0,16000);good.finish();assertTrue(good.awaitClosed(2000));assertEquals(1,seen.get())
            assertTrue(bad.awaitClosed(2000));assertTrue(bad.failure!!.contains("deliberate"))
            assertTrue(slow.droppedBlocks.get()>0)
            release.countDown();slow.finish();assertTrue(slow.awaitClosed(2000))
        }
    }
    @Test fun overflowSignalsGapAndOutputIsBoundedCoalesced() {
        val enter=CountDownLatch(1);val release=CountDownLatch(1);val processed=CountDownLatch(3);val resets=mutableListOf<String>()
        DecoderHost().use {h->
            val s=h.start(plugin(resets::add) {_,_,i,emit->
                if(i==0L) {enter.countDown();release.await()}
                repeat(100) {emit(DecoderOutput.Status("p","progress",it/100f));emit(DecoderOutput.Status("event","text"))};processed.countDown()
            },2)
            val b=FloatArray(32);s.offer(b,32,0,16000);assertTrue(enter.await(2,TimeUnit.SECONDS))
            repeat(20) {i->s.offer(b,32,(i+1)*32L,16000)}
            release.countDown()
            // File/control thread waits for queued work, never acquisition.
            assertTrue(processed.await(2,TimeUnit.SECONDS))
            assertTrue(s.offer(b,32,672,16000));s.finish();assertTrue(s.awaitClosed(2000))
            assertTrue(resets.contains("Queue overflow"));val outputs=s.drainOutputs();assertTrue(outputs.size<=17)
            assertTrue(outputs.filterIsInstance<DecoderOutput.Status>().count {it.progress!=null}<=1)
        }
    }
    @Test fun hungWorkerIsQuarantinedAndCannotPublishAfterCloseOrExceedSlotBudget() {
        val enter=CountDownLatch(1);val exit=CountDownLatch(1)
        val h=DecoderHost(1)
        val s=h.start(plugin {_,_,_,emit->
            enter.countDown()
            while(exit.count>0) {try {exit.await()} catch(_:InterruptedException) {}}
            emit(DecoderOutput.Status("late","must be suppressed"))
        })
        s.offer(FloatArray(8),8,0,16000);assertTrue(enter.await(2,TimeUnit.SECONDS));s.close()
        assertFalse(s.awaitClosed(20));assertFailsWith<IllegalStateException> {h.start(plugin {_,_,_,_->})}
        assertTrue(s.drainOutputs().all {it is DecoderOutput.Status && it.state=="CANCELLED"});exit.countDown();assertTrue(s.awaitClosed(2000));assertTrue(s.drainOutputs().isEmpty());h.close()
    }
    @Test fun rateConversionIsChunkIndependentAndPreservesNonzeroSourceClock() {
        fun convert(chunk:Int):Pair<List<Float>,List<Long>> {
            val result=mutableListOf<Float>();val ticks=mutableListOf<Long>()
            val c=PcmRateConverter(44100,16000,4410) {p,n,first->repeat(n){result.add(p[it]);ticks.add(first+it)}}
            val input=FloatArray(44100) {sin(2*PI*1900*it/44100).toFloat()}
            var offset=0
            while(offset<input.size) {val n=minOf(chunk,input.size-offset);c.process(input.copyOfRange(offset,offset+n),n,4410L+offset);offset+=n}
            return result to ticks
        }
        val a=convert(2048);val b=convert(37)
        assertEquals(a,b);assertEquals(1600L,a.second.first());assertTrue(a.second.zipWithNext().all {it.second==it.first+1})
    }

    @Test fun explicitSeekRateChangeAndSourceGapResetThePlugin() {
        val resets=mutableListOf<String>();val firstDone=CountDownLatch(1)
        DecoderHost().use { h ->
            val s=h.start(plugin(resets::add) {_,_,_,_->firstDone.countDown()})
            s.offer(FloatArray(128),128,0,16000);assertTrue(firstDone.await(2,TimeUnit.SECONDS))
            s.reset("Seek")
            s.offer(FloatArray(128),128,128,16000)
            // Rate/source changes invalidate old queued source-clock work.
            s.offer(FloatArray(128),128,256,8000)
            s.finish();assertTrue(s.awaitClosed(2000))
            assertTrue(resets.any {it.contains("Sample rate changed")})
        }
    }
    @Test fun conversionRejectsOutOfBandToneAndSupports8To96kSourceRange() {
        for (rate in listOf(8000,48000,64000,96000)) {
            var energy=0.0;var count=0
            val converter=PcmRateConverter(rate,16000,0) {p,n,first ->
                repeat(n) {if(first+it>1600) {energy+=p[it]*p[it];count++}}
            }
            var first=0
            val freq=if(rate==96000) 20000 else 1900
            while(first<rate) {
                val n=minOf(997,rate-first)
                converter.process(FloatArray(n) {sin(2*PI*freq*(first+it)/rate).toFloat()},n,first.toLong());first+=n
            }
            val rms=sqrt(energy/count)
            if(rate!=96000) assertTrue(rms in .65.. .75) else assertTrue(rms<.03,"Aliased 20kHz tone RMS=$rms")
        }
    }

    @Test fun scopeCoalescesIndependentlyWithoutEvictingTerminalFrame() {
        DecoderHost().use {host->
            val h=host.start(plugin {_,_,_,emit->
                val clock=DecoderClock(16000,16000,0)
                val snapshot=ImageSnapshot("Robot36",2,2,2,IntArray(4))
                emit(DecoderOutput.Image(snapshot,Disposition.COMPLETE,0,1,16000,sourceClock=clock))
                repeat(100) {n->emit(DecoderOutput.Image(snapshot,Disposition.PROGRESS,0,n.toLong(),16000,sourceClock=clock,kind=ImageKind.RECOVERY_SCOPE))}
            })
            h.offer(FloatArray(8),8,0,16000);h.finish();assertTrue(h.awaitClosed(2000))
            val images=h.drainOutputs().filterIsInstance<DecoderOutput.Image>()
            assertEquals(2,images.size)
            assertEquals(99L,images.single {it.kind==ImageKind.RECOVERY_SCOPE}.lastTick)
            assertEquals(Disposition.COMPLETE,images.last().disposition)
            assertEquals(0L,h.evictedTerminalImages.get())
        }
    }
}
