package dev.carpathian.sdr

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Window
import android.view.WindowManager
import java.util.UUID

internal fun Context.pointingActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.pointingActivity()
        else -> null
    }

/** Scoped to the visible/resumed dialog, including pause and every disposal path. */
internal class PointingWindowLease(private val activity: Activity, private val window: Window) {
    private var active = false
    private var policy = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var kept = false

    fun activate() {
        if (active) return
        policy = activity.requestedOrientation
        kept = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        active = true
        try {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun close() {
        if (!active) return
        active = false
        try {
            activity.requestedOrientation = policy
        } finally {
            if (!kept) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

internal class AndroidPointingHaptics(
    context: Context,
    private val appLog: (String) -> Unit = RadioService.radio::log,
) {
    private val onTargetPattern = longArrayOf(0, 25, 80, 25)
    private val completionPattern = onTargetPattern + 200L + onTargetPattern.drop(1).toLongArray()
    private val completionDurationMs = completionPattern.sum()

    private fun log(message: String) {
        Log.d("PointingHaptics", message)
        appLog("PointingHaptics $message")
    }

    private val vibrator = context.getSystemService(Vibrator::class.java)
    private var completionUntilMs = 0L

    fun pulse(onTarget: Boolean) {
        if (SystemClock.uptimeMillis() < completionUntilMs) return
        val effect =
            if (onTarget) VibrationEffect.createWaveform(onTargetPattern, -1)
            else VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE)
        vibrate(effect, "guidance")
    }

    private fun vibrate(effect: VibrationEffect, cue: String): Boolean {
        var available: Boolean? = null
        return try {
            available = vibrator?.hasVibrator() == true
            if (available && vibrator != null) {
                vibrator.vibrate(effect)
                log("vibrate cue=$cue hasVibrator=true result=submitted")
                true
            } else {
                log("vibrate cue=$cue hasVibrator=false result=unavailable")
                false
            }
        } catch (e: RuntimeException) {
            log("vibrate cue=$cue hasVibrator=${available ?: "unknown"} result=failed error=$e")
            false
        }
    }

    fun calibrationComplete() {
        log("completion cue requested durationMs=$completionDurationMs")
        if (vibrate(VibrationEffect.createWaveform(completionPattern, -1), "completion")) {
            completionUntilMs = SystemClock.uptimeMillis() + completionDurationMs
        }
    }

    fun cancel(caller: String) = cancel(caller, disposing = false)

    fun dispose() = cancel("pointing screen onDispose", disposing = true)

    private fun cancel(caller: String, disposing: Boolean) {
        val suppressed = !disposing && SystemClock.uptimeMillis() < completionUntilMs
        log("cancel caller=$caller suppressed=$suppressed")
        if (suppressed) return
        completionUntilMs = 0
        vibrator?.cancel()
    }
}

/**
 * Random install-local binding only: never a hardware/tracking ID, network value or log field. This
 * store is excluded from configuration/OS backup; restored calibrations need confirmation.
 */
internal fun pointingDeviceBinding(context: Context): String =
    synchronized(PointingWindowLease::class.java) {
        val p = context.getSharedPreferences("pointing-local-binding-v1", 0)
        p.getString("binding", null)
            ?: UUID.randomUUID().toString().also {
                check(p.edit().putString("binding", it).commit())
            }
    }
