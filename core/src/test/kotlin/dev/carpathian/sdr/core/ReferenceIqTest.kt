package dev.carpathian.sdr.core

import org.junit.Test
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ReferenceIqTest {
    private fun temp()=Files.createTempDirectory("sdr-reference-test").toFile()
    private fun metadata(rate: Int=1_024_000,samples: Long=10001)=IqMetadata(RadioConfig(91_500_000,rate,12),123456789,samples,true)
    private fun clip(file: File,info: IqMetadata,payload: ByteArray) {
        DataOutputStream(file.outputStream()).use { ReferenceIq.writeHeader(it,info);it.write(payload) }
    }
    @Test fun captureTrimsLastBlockAndReplayPreservesEveryByteAtRecordedRates() {
        for(rate in listOf(1_024_000,2_048_000,2_000_000,5_120_000)) {
            val dir=temp()
            try {
                val file=File(dir,"reference.asdriq");val info=metadata(rate)
                val done=CountDownLatch(1);var ok=false
                val capture=ReferenceCapture(file,info) { success,_ -> ok=success;done.countDown() }
                val data=ByteArray(32768) { (it*37).toByte() }
                capture.offer(data,data.size)
                assertTrue(done.await(3,TimeUnit.SECONDS));assertTrue(ok)
                assertEquals(info,ReferenceIq.inspect(file))
                assertEquals(ReferenceIq.HEADER_BYTES+info.samples*2,file.length())
                val source=ReplaySource(file);val replay=ByteArrayOutputStream();var ready=false
                source.stream(info.config,object: SdrSource.Listener {
                    override fun onReady(description: String) { ready=true }
                    override fun onIq(interleavedU8: ByteArray,count: Int) { replay.write(interleavedU8,0,count) }
                })
                assertTrue(ready);assertContentEquals(data.copyOf((info.samples*2).toInt()),replay.toByteArray())
                assertFailsWith<IllegalArgumentException> { source.stream(RadioConfig(),object: SdrSource.Listener {
                    override fun onReady(description: String)=Unit
                    override fun onIq(interleavedU8: ByteArray,count: Int)=Unit
                }) }
            } finally { dir.deleteRecursively() }
        }
    }
    @Test fun cancelledCapturePreservesPreviousCompleteFile() {
        val dir=temp()
        try {
            val file=File(dir,"reference.asdriq");val old=byteArrayOf(1,2,3,4);file.writeBytes(old)
            val done=CountDownLatch(1);var ok=true
            val capture=ReferenceCapture(file,metadata()) { success,_ -> ok=success;done.countDown() }
            capture.offer(ByteArray(8),8);capture.cancel("stopped")
            assertTrue(done.await(3,TimeUnit.SECONDS));assertFalse(ok)
            assertContentEquals(old,file.readBytes());assertEquals(listOf(file.name),dir.list()!!.toList())
        } finally { dir.deleteRecursively() }
    }
    @Test fun malformedTruncatedOversizedAndTrailingClipsAreRejected() {
        val dir=temp()
        try {
            val file=File(dir,"bad.asdriq");val info=metadata(samples=4)
            for(size in listOf(6,10)) {
                clip(file,info,ByteArray(size))
                assertFailsWith<IllegalArgumentException> { ReferenceIq.inspect(file) }
            }
            file.writeBytes(ByteArray(48))
            assertFailsWith<IllegalArgumentException> { ReferenceIq.inspect(file) }
            file.writeBytes(byteArrayOf(1))
            assertFailsWith<EOFException> { ReferenceIq.inspect(file) }
            assertFailsWith<IllegalArgumentException> { metadata(samples=1_024_000L*ReferenceIq.MAX_DURATION_SECONDS+1) }
        } finally { dir.deleteRecursively() }
    }
    @Test fun replayCloseStopsWithinOneBlockWithoutChangingSamples() {
        val dir=temp()
        try {
            val file=File(dir,"clip.asdriq");val info=metadata(samples=65536)
            clip(file,info,ByteArray((info.samples*2).toInt()))
            val replay=ReplaySource(file);var bytes=0
            replay.stream(info.config,object: SdrSource.Listener {
                override fun onReady(description: String)=Unit
                override fun onIq(interleavedU8: ByteArray,count: Int) { bytes+=count;replay.close() }
            })
            assertEquals(32768,bytes)
        } finally { dir.deleteRecursively() }
    }
    @Test fun versionTwoRestoresEveryModeFilterAndOffsetWhileLegacyRemainsUnknown() {
        val dir=temp()
        try {
            for(mode in DemodMode.entries) {
                val receiver=ReceiverSettings(mode,25000,true,-67,16000,false,3200)
                val info=metadata(samples=8).copy(receiver=receiver,offsetHz=-85000)
                val file=File(dir,"${mode}.asdriq");val payload=ByteArray(16) {it.toByte()}
                clip(file,info,payload)
                assertEquals(67L+16,file.length());assertEquals(info,ReferenceIq.inspect(file))
                assertEquals(mode.name,LibraryFiles.inspect(file).mode)
                val bytes=ByteArrayOutputStream()
                ReplaySource(file).stream(info.config,object:SdrSource.Listener {
                    override fun onReady(description:String) {}
                    override fun onIq(interleavedU8:ByteArray,count:Int) {bytes.write(interleavedU8,0,count)}
                })
                assertContentEquals(payload,bytes.toByteArray())
            }
            val old=File(dir,"old.asdriq");clip(old,metadata(samples=8),ByteArray(16))
            assertNull(ReferenceIq.inspect(old).receiver);assertEquals(0,ReferenceIq.inspect(old).offsetHz)
            assertEquals("",LibraryFiles.inspect(old).mode)
        } finally {dir.deleteRecursively()}
    }
    @Test fun corruptVersionTwoModeFlagsOffsetAndSizeAreRejected() {
        val dir=temp()
        try {
            val file=File(dir,"bad.asdriq");clip(file,metadata(samples=4).copy(receiver=ReceiverSettings()),ByteArray(8))
            val good=file.readBytes()
            for(index in listOf(44,57,62,63)) {
                val bad=good.copyOf();bad[index]=127;file.writeBytes(bad)
                assertFails {ReferenceIq.inspect(file)}
            }
            file.writeBytes(good.copyOf(good.size-1));assertFails {ReferenceIq.inspect(file)}
            assertFails {metadata().copy(offsetHz=100)}
        } finally {dir.deleteRecursively()}
    }

}
