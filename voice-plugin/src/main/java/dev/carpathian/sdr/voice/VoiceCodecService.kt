package dev.carpathian.sdr.voice

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import dev.carpathian.sdr.voice.api.IVoiceCodec
import java.security.MessageDigest

class VoiceCodecService : Service() {
    private var handle = 0L
    private val codecLock = Any()
    private val clientCertificates =
        BuildConfig.CLIENT_CERTS.split(',')
            .filter { it.isNotEmpty() }
            .map { fingerprint ->
                fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }

    private fun checkCaller() {
        val uid = Binder.getCallingUid()
        val name = "dev.carpathian.sdr"
        val pm = packageManager
        if (clientCertificates.isEmpty() || pm.getPackagesForUid(uid)?.toSet() != setOf(name))
            throw SecurityException("Untrusted Zare caller")
        val trusted =
            if (Build.VERSION.SDK_INT >= 28) {
                clientCertificates.any { cert ->
                    pm.hasSigningCertificate(uid, cert, PackageManager.CERT_INPUT_SHA256)
                }
            } else {
                @Suppress("DEPRECATION")
                val signatures = pm.getPackageInfo(name, PackageManager.GET_SIGNATURES).signatures
                if (signatures?.size != 1) false
                else {
                    val digest =
                        MessageDigest.getInstance("SHA-256").digest(signatures[0].toByteArray())
                    clientCertificates.any { it.contentEquals(digest) }
                }
            }
        if (!trusted) throw SecurityException("Untrusted Zare signature")
    }

    private val binder =
        object : IVoiceCodec.Stub() {
            override fun version(): Int {
                checkCaller()
                return 2
            }

            override fun process(records: LongArray, bits: ByteArray): LongArray {
                checkCaller()
                require(records.size in 7..448 && records.size % 7 == 0)
                require(bits.size == records.size / 7 * 11)
                return try {
                    synchronized(codecLock) {
                        if (handle == 0L) handle = CodecNative.open()
                        CodecNative.process(handle, records, bits)
                    }
                } finally {
                    bits.fill(0)
                }
            }
        }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun reset() =
        synchronized(codecLock) {
            if (handle != 0L) CodecNative.close(handle)
            handle = 0
        }

    override fun onUnbind(intent: Intent?): Boolean {
        reset()
        return false
    }

    override fun onDestroy() {
        reset()
        super.onDestroy()
    }
}

internal object CodecNative {
    init {
        System.loadLibrary("zare_voice")
    }

    external fun open(): Long

    external fun close(handle: Long)

    external fun process(handle: Long, fields: LongArray, bits: ByteArray): LongArray
}
