package dev.carpathian.sdr.core

import java.io.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/** Small, versioned CU8 reference clip. Big-endian header; payload is I,Q bytes.
 * UTC is the approximate capture-arm time. No hardware timestamps/loss guarantee. */
data class IqMetadata(val config: RadioConfig, val utcMillis: Long,
                      val samples: Long, val simulated: Boolean,
                      val receiver: ReceiverSettings? = null, val offsetHz: Int = 0) {
    val headerBytes get() = if(receiver==null) ReferenceIq.HEADER_BYTES else ReferenceIq.MAX_HEADER_BYTES
    init { require(config.frequencyHz in FrequencyInput.RADIO_RANGE_HZ) {"Unsupported legacy IQ frequency"};require(receiver!=null || offsetHz==0);require(kotlin.math.abs(offsetHz.toLong())<=config.sampleRate/2-125000)
        require(samples in 1..config.sampleRate * ReferenceIq.MAX_DURATION_SECONDS.toLong()) { "IQ clips must be at most ${ReferenceIq.MAX_DURATION_SECONDS} seconds" } }
}
object ReferenceIq {
    const val MAX_DURATION_SECONDS = 60
    const val DEFAULT_DURATION_SECONDS = 30
    val CAPTURE_DURATIONS = listOf(5, 15, 30, 60)
    const val HEADER_BYTES = 41L
    const val MAX_HEADER_BYTES = 67L
    private val magic = "ASDRIQ01".toByteArray(Charsets.US_ASCII)
    private val magic2 = "ASDRIQ02".toByteArray(Charsets.US_ASCII)
    fun writeHeader(output: DataOutputStream, info: IqMetadata) {
        output.write(if(info.receiver==null) magic else magic2); output.writeInt(info.config.sampleRate)
        output.writeLong(info.config.frequencyHz); output.writeInt(info.config.gainIndex ?: -1)
        output.writeLong(info.utcMillis); output.writeLong(info.samples); output.writeBoolean(info.simulated)
        info.receiver?.let { r ->
            output.writeInt(r.mode.nativeId);output.writeInt(r.nfmBandwidthHz);output.writeInt(r.amBandwidthHz);output.writeInt(r.ssbBandwidthHz)
            output.writeBoolean(r.squelchEnabled);output.writeInt(r.squelchDbfs);output.writeBoolean(r.amAgc);output.writeInt(info.offsetHz)
        }
    }
    fun readHeader(input: DataInputStream): IqMetadata {
        val found=ByteArray(8); input.readFully(found)
        val v2=found.contentEquals(magic2)
        require(v2 || found.contentEquals(magic)) { "Not a supported Android SDR reference clip" }
        val rate=input.readInt();val frequency=input.readLong();val gain=input.readInt()
        require(gain>=-1) { "Invalid gain index" }
        val utc=input.readLong();val samples=input.readLong();val simulated=input.readUnsignedByte()
        require(simulated in 0..1) { "Invalid source flag" }
        val receiver=if(v2) {
            val modeId=input.readInt();val mode=DemodMode.entries.firstOrNull {it.nativeId==modeId} ?: error("Invalid modulation mode")
            val nfm=input.readInt();val am=input.readInt();val ssb=input.readInt()
            val sq=input.readUnsignedByte();require(sq in 0..1);val threshold=input.readInt();val agc=input.readUnsignedByte();require(agc in 0..1)
            ReceiverSettings(mode,nfm,sq==1,threshold,am,agc==1,ssb)
        } else null
        val offset=if(v2) input.readInt() else 0
        return IqMetadata(RadioConfig(frequency,rate,gain.takeIf { it>=0 }),utc,samples,simulated==1,receiver,offset)
    }
    /** Validate the header before copying a bounded payload. Caller publishes only after success. */
    fun copyClip(input: InputStream, output: OutputStream): IqMetadata {
        val source = DataInputStream(input)
        val info = readHeader(source)
        val destination = DataOutputStream(output)
        writeHeader(destination, info)
        val buffer = ByteArray(32768)
        var remaining = info.samples * 2
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            source.readFully(buffer, 0, count)
            destination.write(buffer, 0, count)
            remaining -= count
        }
        require(source.read() == -1) { "Unexpected trailing IQ data" }
        return info
    }
    fun inspect(file: File): IqMetadata = DataInputStream(file.inputStream().buffered()).use {
        readHeader(it).also { info ->
            require(file.length()==info.headerBytes+info.samples*2) { "Truncated clip or unexpected trailing data" }
        }
    }
}

/** Replays exactly one clip at its recorded sample rate through the ordinary DSP.
 * Pacing uses monotonic sample time; wall-clock timestamps are metadata only. */
class ReplaySource(private val file: File, val info: IqMetadata = ReferenceIq.inspect(file)): RecordedIqSource {
    override val replayConfig get() = info.config
    override val replayReceiver get() = info.receiver
    override val replayOffsetHz get() = info.offsetHz
    override val replayUtcMillis get() = info.utcMillis
    override val replaySimulated get() = info.simulated
    override val recordingPath get()=file.absolutePath
    override val capabilities=Capabilities("IQ REPLAY · ${if(info.simulated) "simulated" else "radio"} reference",
        sampleRates=setOf(info.config.sampleRate),frequencyRangeHz=info.config.frequencyHz..info.config.frequencyHz,gain=GainCapabilities.None,kind=SourceKind.REPLAY)
    private val closed=AtomicBoolean(false)
    override fun validateConfig(config: RadioConfig) {
        capabilities.validate(config)
        require(config==info.config) {"Replay must use the recorded radio configuration"}
    }
    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        check(!closed.get()) {"Source already closed"}
        require(config==info.config) { "Replay must use the recorded radio configuration" }
        DataInputStream(file.inputStream().buffered()).use { input ->
            require(ReferenceIq.readHeader(input)==info) { "Clip changed before replay" }
            require(file.length()==info.headerBytes+info.samples*2) { "Clip size changed" }
            listener.onReady(capabilities.name)
            val bytes=ByteArray(32768);var remaining=info.samples*2;var sent=0L
            val start=System.nanoTime()
            while(remaining>0 && !closed.get()) {
                val count=minOf(bytes.size.toLong(),remaining).toInt()
                input.readFully(bytes,0,count)
                listener.onBlock(BorrowedIqBlock(bytes,count,SampleFormat.CU8,sent));remaining-=count;sent+=count/2
                val deadline=start+sent*1_000_000_000L/config.sampleRate
                while(!closed.get()) {
                    val wait=deadline-System.nanoTime();if(wait<=0) break
                    LockSupport.parkNanos(minOf(wait,10_000_000))
                }
            }
        }
    }
    override fun tune(frequencyHz: Long) { error("Replay frequency is fixed by the recording") }
    override fun close() { closed.set(true) }
}
