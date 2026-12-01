package dev.carpathian.sdr.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One instance per connection. stream() blocks on its acquisition thread. Closing the socket
 * interrupts connect/read. Only loopback is used by production.
 */
class RtlTcpSource(private val port: Int, private val supportedCommands: Set<Int>? = null) :
    SdrSource {
    override fun freshSource(): SdrSource = RtlTcpSource(port, supportedCommands)

    companion object {
        val CAPABILITIES = RtlCapabilities.discovery("Android SDR Driver / RTL-TCP")
    }

    override var capabilities = CAPABILITIES
        private set

    override val digitalAgcOffRequested
        get() = rtlAgcOffRequested

    private val closed = AtomicBoolean(false)
    private val socket = Socket()
    @Volatile private var output: DataOutputStream? = null
    private val commandLock = Any()
    @Volatile
    var gainSteps: Int = 0
        private set

    @Volatile
    var rtlAgcOffRequested: Boolean = false
        private set

    override fun setGain(index: Int?) {
        require(index == null || index in 0 until gainSteps) {
            "Gain index must be 0..${gainSteps-1}"
        }
        command(0x03, if (index == null) 0 else 1)
        if (index != null) command(0x0d, index.toLong())
    }

    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        check(!closed.get()) { "Source already closed" }
        try {
            capabilities.validate(config)
            socket.connect(InetSocketAddress("127.0.0.1", port), 5000)
            socket.soTimeout = 3000
            socket.tcpNoDelay = true
            socket.receiveBufferSize = 256 * 1024
            output = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())
            val magic = ByteArray(4).also { input.readFully(it) }
            require(magic.contentEquals(byteArrayOf(82, 84, 76, 48))) {
                "Expected RTL0 CU8 stream; unsupported receiver/header"
            }
            val tuner = input.readInt().toLong() and 0xffffffffL
            val gains = input.readInt().toLong() and 0xffffffffL
            require(gains <= 1024) { "Invalid gain count $gains" }
            require(config.gainIndex == null || config.gainIndex < gains) {
                "Gain index must be 0..${gains - 1}"
            }
            capabilities = RtlCapabilities.opened(CAPABILITIES, tuner.toInt(), false, gains.toInt())
            capabilities.validate(config)
            command(0x02, config.sampleRate.toLong())
            tune(config.frequencyHz)
            gainSteps = gains.toInt()
            setGain(config.gainIndex)
            if (supportedCommands == null || 0x08 in supportedCommands) {
                command(0x08, 0)
                rtlAgcOffRequested = true
            }
            listener.onReady("RTL0 · tuner $tuner · $gains gain steps (0..${gains - 1}) · CU8")
            // readFully preserves I/Q alignment across arbitrary TCP fragmentation.
            val block = ByteArray(32768)
            var first = 0L
            while (!closed.get()) {
                input.readFully(block)
                listener.onBlock(BorrowedIqBlock(block, block.size, SampleFormat.CU8, first))
                first += block.size / 2
            }
        } finally {
            close()
        }
    }

    override fun tune(frequencyHz: Long) {
        require(capabilities.sampleRatesAt(frequencyHz).isNotEmpty())
        command(0x01, frequencyHz)
    }

    private fun command(code: Int, value: Long) =
        synchronized(commandLock) {
            if (supportedCommands != null && code !in supportedCommands)
                throw IOException("Driver does not support command 0x${code.toString(16)}")
            check(!closed.get()) { "Source closed" }
            val out = output ?: throw IOException("Driver not connected")
            out.writeByte(code)
            out.writeInt(value.toInt())
            out.flush()
        }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // Closing first reliably cancels reads even if a writer is blocked. The
            // driver observes EOF and releases USB. No blocking command in UI stop.
            socket.close()
        }
    }
}
