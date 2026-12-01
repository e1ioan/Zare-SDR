package dev.carpathian.sdr

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.carpathian.sdr.core.decoders.voice.ExternalSpeechCodec
import dev.carpathian.sdr.voice.api.IVoiceCodec
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Application-service scoped connection. No Binder wait on acquisition, UI or audio threads. */
internal object ExternalVoiceCodec : ExternalSpeechCodec {
    private const val PACKAGE = "dev.carpathian.sdr.voice"
    private val sequence = AtomicLong()
    override val generation
        get() = sequence.get()

    private data class Provider(val binder: IVoiceCodec, val version: Int)

    @Volatile private var remote: Provider? = null
    private val version = MutableStateFlow(0)
    val connectedVersion = version.asStateFlow()
    private val mutable = MutableStateFlow(false)
    val connected = mutable.asStateFlow()
    override val available
        get() = remote != null

    val apiVersion: Int
        get() = remote?.version ?: 0

    private var context: Context? = null
    private var bound = false
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, SynchronousQueue())
    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var log: (String) -> Unit = {}
    private val lastFailure = AtomicLong()
    private val changes =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.data?.schemeSpecificPart == PACKAGE) rebind()
            }
        }
    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                val app = context ?: return
                if (name.packageName != PACKAGE || !trusted(app)) {
                    disconnect()
                    return
                }
                disconnect()
                val candidate = IVoiceCodec.Stub.asInterface(service)
                handshake(candidate, generation, 0)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                disconnect()
            }

            override fun onBindingDied(name: ComponentName) {
                rebind()
            }

            override fun onNullBinding(name: ComponentName) {
                disconnect()
            }
        }

    private fun trusted(context: Context): Boolean {
        val expected = BuildConfig.VOICE_PLUGIN_CERT
        if (expected.isEmpty()) return false
        val cert = expected.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val pm = context.packageManager
        return runCatching {
                if (Build.VERSION.SDK_INT >= 28)
                    pm.hasSigningCertificate(PACKAGE, cert, PackageManager.CERT_INPUT_SHA256)
                else {
                    @Suppress("DEPRECATION")
                    val signatures =
                        pm.getPackageInfo(PACKAGE, PackageManager.GET_SIGNATURES).signatures
                    signatures?.size == 1 &&
                        MessageDigest.getInstance("SHA-256")
                            .digest(signatures[0].toByteArray())
                            .contentEquals(cert)
                }
            }
            .getOrDefault(false)
    }

    fun attach(app: Context, logger: (String) -> Unit) {
        if (BuildConfig.DMR_VOICE_ENABLED || context != null) return
        log = logger
        context = app.applicationContext
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
        if (Build.VERSION.SDK_INT >= 33)
            app.applicationContext.registerReceiver(changes, filter, Context.RECEIVER_EXPORTED)
        else app.applicationContext.registerReceiver(changes, filter)
        rebind()
    }

    private fun disconnect() {
        if (remote != null) log("VOICE plugin disconnected")
        remote = null
        version.value = 0
        sequence.incrementAndGet()
        mutable.value = false
    }

    private fun handshake(candidate: IVoiceCodec, revision: Long, attempts: Int) {
        if (context == null || revision != generation) return
        try {
            worker.execute {
                val version = runCatching { candidate.version() }.getOrDefault(0)
                main.post {
                    if (context != null && revision == generation && version in 1..2) {
                        sequence.incrementAndGet()
                        remote = Provider(candidate, version)
                        this.version.value = version
                        mutable.value = true
                        log("VOICE plugin ready · API $version")
                    } else if (context != null && revision == generation) {
                        log("VOICE plugin handshake rejected")
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            if (attempts < 3)
                main.postDelayed({ handshake(candidate, revision, attempts + 1) }, 200)
        }
    }

    private fun rebind() {
        val app = context ?: return
        disconnect()
        if (bound) app.unbindService(connection)
        bound = false
        if (trusted(app)) {
            val intent = Intent().setComponent(ComponentName(PACKAGE, "$PACKAGE.VoiceCodecService"))
            bound =
                runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }
                    .getOrDefault(false)
        } else {
            log("VOICE plugin absent or signer not trusted")
        }
    }

    fun detach() {
        val app = context ?: return
        disconnect()
        if (bound) app.unbindService(connection)
        bound = false
        app.unregisterReceiver(changes)
        context = null
        log = {}
    }

    override fun process(fields: LongArray, bits: ByteArray): LongArray? {
        val service = remote ?: return null
        val revision = generation
        if (service.version < 2 && (1 until fields.size step 7).any { fields[it] == 4L })
            return null
        val copied = bits.copyOf()
        val task = FutureTask {
            try {
                service.binder.process(fields, copied)
            } finally {
                copied.fill(0)
            }
        }
        var submitted = false
        return try {
            worker.execute(task)
            submitted = true
            val result = task.get(75, TimeUnit.MILLISECONDS)
            if (revision == generation && remote === service) result
            else {
                result?.fill(0)
                null
            }
        } catch (error: Exception) {
            // A blocked Binder call cannot create a backlog. New requests reset their session.
            sequence.incrementAndGet()
            if (!submitted) copied.fill(0)
            val now = System.nanoTime()
            val previous = lastFailure.get()
            if (now - previous > 1_000_000_000 && lastFailure.compareAndSet(previous, now))
                log("VOICE plugin request failed · ${error.javaClass.simpleName}")
            null
        }
    }
}
