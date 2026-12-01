package dev.carpathian.sdr.core

import java.net.InetAddress
import java.net.ServerSocket

/**
 * Select a free loopback endpoint instead of sharing rtl_tcp's common 14423 port. Release before
 * the external driver binds; there is a small unavoidable handoff race because that app cannot
 * accept a pre-bound socket from us.
 */
object DriverLaunch {
    fun availablePort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    fun uri(port: Int, config: RadioConfig): String {
        require(port in 1..65535)
        RtlTcpSource.CAPABILITIES.validate(config)
        return "iqsrc://-a 127.0.0.1 -p $port -s ${config.sampleRate} -f ${config.frequencyHz} -g 0"
    }
}
