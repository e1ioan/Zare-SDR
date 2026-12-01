package dev.carpathian.sdr.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.*
import kotlin.concurrent.thread
import kotlin.test.*
import org.junit.Test

class RtlTcpSourceTest {
    private fun server() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))

    @Test
    fun fragmentedHeaderIqAndBigEndianCommands() {
        server().use { server ->
            val result = CompletableFuture<List<Pair<Int, Int>>>()
            val bytes = ByteArray(32768) { (it % 251).toByte() }
            thread {
                try {
                    server.accept().use { socket ->
                        val out = DataOutputStream(socket.getOutputStream())
                        val header = byteArrayOf(82, 84, 76, 48, 0, 0, 0, 5, 0, 0, 0, 29)
                        header.forEach {
                            out.writeByte(it.toInt())
                            out.flush()
                        }
                        val input = DataInputStream(socket.getInputStream())
                        val commands = (0..4).map { input.readUnsignedByte() to input.readInt() }
                        for (i in bytes.indices step 137) {
                            out.write(bytes, i, minOf(137, bytes.size - i))
                            out.flush()
                        }
                        result.complete(commands)
                    }
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                }
            }
            val source = RtlTcpSource(server.localPort)
            var received = false
            source.stream(
                RadioConfig(gainIndex = 10),
                object : SdrSource.Listener {
                    override fun onReady(description: String) {
                        assertTrue(description.contains("29 gain steps"))
                    }

                    override fun onIq(interleavedU8: ByteArray, count: Int) {
                        assertEquals(32768, count)
                        assertContentEquals(bytes, interleavedU8)
                        received = true
                        source.close()
                    }
                },
            )
            assertTrue(received)
            assertEquals(
                listOf(2 to 1_024_000, 1 to 100_000_000, 3 to 1, 13 to 10, 8 to 0),
                result.get(3, TimeUnit.SECONDS),
            )
        }
    }

    @Test
    fun gainChangesStayOnSameSocketAndAgcRespectsCapabilities() {
        for (supportsAgc in listOf(true, false)) server().use { server ->
            val received = CompletableFuture<List<Pair<Int, Int>>>()
            thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val output = DataOutputStream(socket.getOutputStream())
                        output.write("RTL0".toByteArray())
                        output.writeInt(5)
                        output.writeInt(29)
                        output.flush()
                        val input = DataInputStream(socket.getInputStream())
                        val commands =
                            List(if (supportsAgc) 7 else 6) {
                                input.readUnsignedByte() to input.readInt()
                            }
                        output.write(ByteArray(32768))
                        output.flush()
                        received.complete(commands)
                    }
                } catch (e: Throwable) {
                    received.completeExceptionally(e)
                }
            }
            val commands = setOf(1, 2, 3, 13) + (if (supportsAgc) setOf(8) else emptySet())
            val source = RtlTcpSource(server.localPort, commands)
            source.stream(
                RadioConfig(gainIndex = 14),
                object : SdrSource.Listener {
                    override fun onReady(description: String) {
                        assertEquals(29, source.gainSteps)
                        assertEquals(supportsAgc, source.rtlAgcOffRequested)
                        assertFails { source.setGain(29) }
                        source.setGain(7)
                    }

                    override fun onIq(interleavedU8: ByteArray, count: Int) {
                        source.close()
                    }
                },
            )
            val actual = received.get(3, TimeUnit.SECONDS)
            assertEquals(listOf(3 to 1, 13 to 7), actual.takeLast(2))
            assertEquals(supportsAgc, actual.contains(8 to 0))
        }
    }

    @Test
    fun closeInterruptsBlockedHeaderRead() {
        server().use { server ->
            val accepted = CompletableFuture<java.net.Socket>()
            thread { accepted.complete(server.accept()) }
            val source = RtlTcpSource(server.localPort)
            val finished = CompletableFuture<Boolean>()
            thread {
                try {
                    source.stream(RadioConfig(), emptyListener())
                } catch (_: Exception) {} finally {
                    finished.complete(true)
                }
            }
            accepted.get(3, TimeUnit.SECONDS).use {
                source.close()
                assertTrue(finished.get(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun rejectsNonRtlHeader() {
        server().use { server ->
            thread { server.accept().use { it.getOutputStream().write("RSP0".toByteArray()) } }
            assertFailsWith<IllegalArgumentException> {
                RtlTcpSource(server.localPort).stream(RadioConfig(), emptyListener())
            }
        }
    }

    @Test
    fun cleanEofIsReportedNotSpunOn() {
        server().use { server ->
            thread { server.accept().close() }
            assertFailsWith<java.io.EOFException> {
                RtlTcpSource(server.localPort).stream(RadioConfig(), emptyListener())
            }
        }
    }

    @Test
    fun validatesConfig() {
        val generic = RadioConfig(frequencyHz = 10_000_000, sampleRate = 1234)
        assertFailsWith<IllegalArgumentException> { RtlTcpSource(1).capabilities.validate(generic) }
        assertFailsWith<IllegalArgumentException> { RadioConfig(frequencyHz = 0) }
    }

    private fun emptyListener() =
        object : SdrSource.Listener {
            override fun onReady(description: String) {}

            override fun onIq(interleavedU8: ByteArray, count: Int) {}
        }
}
