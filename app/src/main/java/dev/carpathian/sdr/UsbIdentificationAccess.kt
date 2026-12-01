package dev.carpathian.sdr

import java.util.concurrent.atomic.AtomicBoolean

/** One diagnostic owner. Held until its descriptor worker has closed the Android USB FD. */
internal class UsbIdentificationLease {
    private val held = AtomicBoolean(false)
    val active: Boolean
        get() = held.get()

    fun acquire(): Boolean = held.compareAndSet(false, true)

    fun release() {
        held.set(false)
    }
}

/**
 * Lifecycle/start calls run on Android's main thread; readiness also waits for USB owner cleanup.
 */
object UsbIdentificationAccess {
    private val lease = UsbIdentificationLease()

    @JvmStatic fun active(): Boolean = lease.active

    internal fun beginPreparation(): Boolean = RadioService.radio.userCommands.allows() && lease.acquire()

    @JvmStatic
    fun begin(): Boolean {
        if (!RadioService.radio.userCommands.allows()) return false
        if (!lease.acquire()) return false
        RadioService.selection.cancelPendingSource()
        RadioService.stop("USB identification")
        return true
    }

    @JvmStatic
    fun ready(): Boolean =
        lease.active &&
            RadioService.radio.acquisitionIdle &&
            !RadioService.player.state.value.active

    @JvmStatic
    fun end() {
        lease.release()
    }
}
