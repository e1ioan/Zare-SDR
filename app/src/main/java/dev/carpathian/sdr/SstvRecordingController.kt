package dev.carpathian.sdr

import android.content.Context
import dev.carpathian.sdr.core.SstvWavRecording
import dev.carpathian.sdr.core.decoders.DecoderOutput
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Service-owned recording; popup visibility has no effect on its lifetime. */
class SstvRecordingController {
    private val mutable =
        MutableStateFlow(SstvWavRecording.State(message = "Start a source to record WAV"))
    val state = mutable.asStateFlow()
    @Volatile private var recorder: SstvWavRecording? = null
    private var preferences: android.content.SharedPreferences? = null
    private var token = 0L

    @Synchronized
    fun configure(context: Context) {
        if (recorder != null) return
        val app = context.applicationContext
        preferences = app.getSharedPreferences("sstv-recording", Context.MODE_PRIVATE)
        recorder =
            SstvWavRecording(
                    File(app.filesDir, "audio"),
                    { mutable.value = it },
                    { RadioService.radio.userCommands.allows() },
                )
                .also {
                    it.setAuto(preferences!!.getBoolean("auto", false))
                    if (token != 0L) it.begin(token)
                }
    }

    internal fun reloadPreferences() {
        recorder?.setAuto(preferences?.getBoolean("auto", false) ?: false)
    }

    fun setAuto(value: Boolean) {
        if (!RadioService.radio.userCommands.allows()) return
        preferences?.edit()?.putBoolean("auto", value)?.apply()
        recorder?.setAuto(value)
    }

    fun startManual() {
        if (RadioService.radio.userCommands.allows()) recorder?.startManual()
    }

    fun stop() {
        recorder?.stop()
    }

    @Synchronized
    fun begin(value: Long) {
        token = value
        recorder?.begin(value)
    }

    fun offer(value: Long, pcm: FloatArray, count: Int, first: Long, rate: Int) {
        recorder?.offer(value, pcm, count, first, rate)
    }

    fun boundary(value: Long, reason: String) {
        recorder?.boundary(value, reason)
    }

    fun end(value: Long) {
        recorder?.end(value)
    }

    fun ticket(): Long = recorder?.ticket() ?: -1

    fun detected(value: Long, event: DecoderOutput.Detected, ticket: Long) {
        recorder?.detected(
            value,
            event.sourceClock.sourcePosition(event.firstTick).toLong(),
            ticket,
        )
    }

    fun frameEnded(value: Long, ticket: Long) {
        recorder?.frameEnded(value, ticket)
    }

    fun close() {
        recorder?.close()
    }
}
