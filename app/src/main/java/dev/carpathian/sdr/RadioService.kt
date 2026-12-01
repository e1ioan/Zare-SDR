package dev.carpathian.sdr

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import dev.carpathian.sdr.core.*
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

/** Explicit, process-local radio OR WAV session; never sticky/boot restarted. */
class RadioService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var focus: AudioFocusGate
    private val audioPrefs by lazy { getSharedPreferences("radio", MODE_PRIVATE) }
    private val mixPreferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == MIX_LIVE_RADIO) applyLiveMixPreference()
        }
    private lateinit var usb: UsbDiscovery
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var media: MediaSession
    private var started = false
    private var lastStartId = 0
    private var usesRtlUsb = false
    private var lastNotice = ""
    private var focusPausedWav: String? = null
    private var knownOutputs: Set<Int> = emptySet()
    private val routes =
        object : android.media.AudioDeviceCallback() {
            private fun changed() {
                val outputs =
                    getSystemService(android.media.AudioManager::class.java)
                        .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                        .map { it.id }
                        .toSet()
                if (outputs != knownOutputs) {
                    knownOutputs = outputs
                    radio.audioRouteChanged()
                }
            }

            override fun onAudioDevicesAdded(devices: Array<out android.media.AudioDeviceInfo>) {
                changed()
            }

            override fun onAudioDevicesRemoved(devices: Array<out android.media.AudioDeviceInfo>) {
                changed()
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        radio.textMonitor.wavs.configure(this)
        SpectrogramTextNotices.observe(this, scope, radio.textMonitor)
        ExternalVoiceCodec.attach(this, radio::log)
        M17Runtime.restore(getSharedPreferences("radio", MODE_PRIVATE))
        YsfRuntime.restore(getSharedPreferences("radio", MODE_PRIVATE))
        DstarRuntime.restore(getSharedPreferences("radio", MODE_PRIVATE))
        BalloonRuntime.host.initialize(applicationContext)
        decoders.recording.configure(this)
        satellites.attach(scope)
        radio.cancelChannelActions = { reason ->
            channelRecall.cancel()
            scanner.stop(reason)
        }
        scanner.attach(scope) { base ->
            ChannelScanBackend(applicationContext, radio, selection, channelRecall, base)
        }
        radio.acars.restore(this)
        selection.restore(this, radio.state.value.decoderTuning())
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel(
                        CHANNEL,
                        "Receiver playback",
                        NotificationManager.IMPORTANCE_LOW,
                    )
                    .apply {
                        description = "Receiver and WAV playback controls"
                        setSound(null, null)
                    }
            )
        focus =
            AudioFocusGate(
                this,
                onTemporaryChange = { paused ->
                    radio.suspendAudio(paused)
                    if (paused) {
                        if (player.state.value.active && !player.pauseRequested) {
                            focusPausedWav = player.state.value.path
                            player.pause()
                        }
                    } else {
                        val path = focusPausedWav
                        focusPausedWav = null
                        if (
                            path != null &&
                                player.state.value.active &&
                                player.state.value.phase != WavPhase.STOPPING &&
                                player.state.value.path == path &&
                                player.pauseRequested
                        ) {
                            acquireWake()
                            player.resume()
                        }
                    }
                    lastNotice = ""
                },
            ) {
                focusPausedWav = null
                radio.suspendAudio(false)
                stop(it)
            }
        val audioManager = getSystemService(android.media.AudioManager::class.java)
        knownOutputs =
            audioManager
                .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                .map { it.id }
                .toSet()
        audioManager.registerAudioDeviceCallback(
            routes,
            android.os.Handler(android.os.Looper.getMainLooper()),
        )
        wake =
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Zare:receiver")
                .apply { setReferenceCounted(false) }
        media =
            MediaSession(this, "Zare audio").apply {
                setCallback(
                    PlaybackMediaCallback(
                        wavActive = { player.state.value.active },
                        pauseWav = { pauseWav() },
                        resumeWav = { resumeWav() },
                        seekWav = { player.seek(it) },
                        stopPlayback = { if (!focus.mixing) stop("Stopped from media controls") },
                        receiverActive = { radio.state.value.running && !focus.mixing },
                        receiverMuted = { radio.state.value.muted },
                        setReceiverMuted = ::setReceiverMuted,
                        log = { radio.log(it) },
                    )
                )
            }
        usb =
            UsbDiscovery(this, {}) { message, detached ->
                if (
                    detached &&
                        radio.state.value.running &&
                        usesRtlUsb &&
                        usb.candidates().isEmpty()
                )
                    stop("USB unplugged")
                radio.log("SERVICE $message; inventory=${usb.diagnosticInventory()}")
            }
        usb.register()
        audioPrefs.registerOnSharedPreferenceChangeListener(mixPreferenceListener)
        scope.launch {
            while (isActive) {
                delay(1000)
                if (!started) continue
                if (Build.VERSION.SDK_INT < 31) focus.refreshCallMode()
                val s = radio.state.value
                val p = player.state.value
                if (p.active && player.pauseRequested) releaseWake()
                if (!s.running && !p.active) {
                    if (pending.get() != null || scanner.state.value.active) continue
                    focus.release()
                    media.isActive = false
                    if (!s.audioRecording && !s.audioFinalizing && !s.capturing) {
                        if (stopSelfResult(lastStartId)) {
                            releaseWake()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            break
                        }
                        continue
                    }
                }
                val notice = noticeText(s, p)
                if (notice != lastNotice) {
                    lastNotice = notice
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTICE, notification(s, p))
                }
            }
        }
        radio.log("SERVICE created")
    }

    // Only the service owns this session-scoped lock. Paused WAV releases it.
    @android.annotation.SuppressLint("WakelockTimeout")
    private fun acquireWake() {
        if (!wake.isHeld) wake.acquire()
    }

    private fun releaseWake() {
        if (wake.isHeld) wake.release()
    }

    private fun applyLiveMixPreference() {
        val state = radio.state.value
        if (!started || !state.running || state.sourceCapabilities?.kind != SourceKind.LIVE) return
        val mix = audioPrefs.getBoolean(MIX_LIVE_RADIO, false)
        if (mix == focus.mixing) return
        if (!focus.acquire(mix)) {
            // Keep the current session audible under its previous policy if the request was denied.
            audioPrefs.edit { putBoolean(MIX_LIVE_RADIO, focus.mixing) }
            radio.message("Audio focus unavailable. Live radio is still mixing.")
            return
        }
        media.isActive = !mix
        lastNotice = ""
        getSystemService(NotificationManager::class.java)
            .notify(NOTICE, notification(radio.state.value, player.state.value))
    }

    private fun setReceiverMuted(muted: Boolean) {
        if (!radio.state.value.running) return
        radio.setMuted(muted)
        lastNotice = ""
        if (started)
            getSystemService(NotificationManager::class.java)
                .notify(NOTICE, notification(radio.state.value, player.state.value))
    }

    private fun pauseWav() {
        focusPausedWav = null
        player.pause()
        focus.release()
        releaseWake()
        lastNotice = ""
    }

    private fun resumeWav() {
        if (focus.acquire()) {
            focusPausedWav = null
            acquireWake()
            player.resume()
            lastNotice = ""
        } else radio.message("Audio focus unavailable; waiting for it to return")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            STOP -> {
                stop("Stopped from notification")
                if (!started) stopSelf()
                return START_NOT_STICKY
            }
            TOGGLE -> {
                if (player.state.value.active) {
                    if (player.pauseRequested) resumeWav() else pauseWav()
                } else if (radio.state.value.running) {
                    setReceiverMuted(!radio.state.value.muted)
                }
                if (!started) stopSelf()
                return START_NOT_STICKY
            }
            REFRESH_NOTICE -> {
                if (started) {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTICE, notification(radio.state.value, player.state.value))
                    lastNotice = ""
                } else stopSelf()
                return START_NOT_STICKY
            }
            SEEK -> {
                if (player.state.value.active) player.seek(intent.getLongExtra("position", 0))
                if (!started) stopSelf()
                return START_NOT_STICKY
            }
        }
        startPendingPlayback()
        return START_NOT_STICKY
    }

    private fun usesUsbDevice(request: StartRequest): Boolean =
        request is RadioStart && (request.source is BuiltInRtlSource || request.source is RspSource)

    private fun showPlaybackForeground(usb: Boolean, mix: Boolean) {
        if (mix) media.isActive = false
        val notice = notification(radio.state.value, player.state.value, mix)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTICE, notice, radioForegroundTypes(usb))
        else startForeground(NOTICE, notice)
        started = true
    }

    private fun startPendingPlayback() {
        val request = pending.get()
        if (request == null) {
            if (!started) stopSelf()
            return
        }
        if (UsbIdentificationAccess.active()) {
            if (!pending.compareAndSet(request, null)) return
            request.close()
            selection.cancelPendingSource()
            if (!started) stopSelf()
            return
        }
        val current = radio.state.value
        if (!radio.userCommands.allows()) {
            if (pending.compareAndSet(request, null)) {
                request.close()
                selection.cancelPendingSource()
            }
            if (!started) stopSelf()
            return
        }
        if (
            player.state.value.active ||
                ((request is FileStart ||
                    request is RadioStart && request.source is RecordedIqSource) &&
                    (current.running ||
                        current.audioRecording ||
                        current.audioFinalizing ||
                        current.capturing))
        ) {
            if (!pending.compareAndSet(request, null)) return
            request.close()
            selection.cancelPendingSource()
            radio.message("Stop current playback/receiver and finish captures first")
            if (!started) stopSelf()
            return
        }
        val mix =
            request is RadioStart &&
                request.source.capabilities.kind == SourceKind.LIVE &&
                audioPrefs.getBoolean(MIX_LIVE_RADIO, false)
        try {
            val receiverClosed = { radio.acquisitionIdle && radio.audioWorkers.get() == 0 }
            if (request is RadioStart && !current.running && !receiverClosed()) {
                // Keep the source pending so Stop or a newer start can close it during the wait.
                showPlaybackForeground(usesUsbDevice(request), mix)
                launchAfterReceiverClose(
                    scope,
                    current = { pending.get() === request },
                    closed = receiverClosed,
                    launch = ::startPendingPlayback,
                    timeout = {
                        if (pending.compareAndSet(request, null)) {
                            request.close()
                            selection.cancelPendingSource()
                            radio.message("Start failed: previous receiver is still closing")
                        }
                    },
                )
                return
            }
            if (!pending.compareAndSet(request, null)) return
            showPlaybackForeground(usesUsbDevice(request), mix)
            acquireWake()
            radio.log(
                if (mix) "AUDIO mixing live radio" else "AUDIO focus requested by playback service"
            )
            check(focus.acquire(mix)) {
                "Audio focus unavailable; stop other audio/calls and try Start"
            }
            focusPausedWav = null
            radio.suspendAudio(focus.outputSuspended)
            when (request) {
                is RadioStart -> {
                    player.clear()
                    usesRtlUsb =
                        request.source is RtlTcpSource || request.source is BuiltInRtlSource
                    check(request.permitted()) { "Receiver start was cancelled by a newer command" }
                    request.decoder?.let(selection::preparePlayback)
                    radio.start(
                        request.source,
                        request.config,
                        request.simulated,
                        request.initialOffset,
                    )
                    request.ready?.invoke()
                }
                is FileStart -> {
                    usesRtlUsb = false
                    request.decoder?.let(selection::preparePlayback)
                    selection.pcmSourceStarted()
                    player.start(request.file)
                }
            }
            media.isActive = !mix
            lastNotice = ""
            getSystemService(NotificationManager::class.java)
                .notify(NOTICE, notification(radio.state.value, player.state.value))
        } catch (e: Exception) {
            pending.compareAndSet(request, null)
            request.close()
            selection.cancelPendingSource()
            stop("Playback service start failed")
            radio.message("Start failed: ${e.message}")
            focus.release()
            releaseWake()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the service/media notification available after dismissing Recents.
        if (started && (radio.state.value.running || player.state.value.active)) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTICE, notification(radio.state.value, player.state.value))
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stop("Android stopped playback service")
        stopSelf()
    }

    override fun onDestroy() {
        audioPrefs.unregisterOnSharedPreferenceChangeListener(mixPreferenceListener)
        scanner.detach()
        radio.cancelChannelActions = null
        satellites.detach()
        scope.cancel()
        stopCurrent("Playback service stopped")
        ExternalVoiceCodec.detach()
        getSystemService(android.media.AudioManager::class.java)
            .unregisterAudioDeviceCallback(routes)
        focus.close()
        usb.unregister()
        releaseWake()
        media.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        radio.log("SERVICE destroyed")
        super.onDestroy()
    }

    private fun noticeText(s: RadioState, p: WavPlaybackState): String {
        if (p.active)
            return "${if(player.pauseRequested) "Paused" else "WAV"} · ${p.name} · ${p.positionMs/1000}s / ${p.durationMs/1000}s"
        val source = if (s.replay) "IQ replay" else if (s.simulated) "Test" else "USB"
        return if (s.running)
            "%.6f MHz · %s · %s%s"
                .format(
                    Locale.US,
                    (s.config.frequencyHz + s.channelOffsetHz) / 1e6,
                    s.receiver.mode,
                    source,
                    if (s.audioSuspended) " · audio paused"
                    else if (s.audioRecovering) " · audio reconnecting"
                    else if (s.audioRecording) " · WAV recording"
                    else if (s.muted) " · muted" else "",
                )
        else if (s.audioFinalizing) "Saving audio recording…" else "Playback stopped"
    }

    private val notificationArtwork by lazy {
        val drawable = checkNotNull(getDrawable(R.drawable.ic_sdr))
        createBitmap(108, 108).also { bitmap ->
            drawable.setBounds(0, 0, 108, 108)
            drawable.draw(android.graphics.Canvas(bitmap))
        }
    }

    private fun appIcon() = notificationArtwork

    private fun updateMediaSession(s: RadioState, p: WavPlaybackState, open: PendingIntent) {
        media.setSessionActivity(open)
        media.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, if (p.active) p.name else "Zare")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, noticeText(s, p))
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (p.active) p.durationMs else -1)
                .build()
        )
        val actions = playbackMediaActions(p.active, s.running)
        val phase =
            if (p.phase == WavPhase.OPENING) PlaybackState.STATE_BUFFERING
            else if (p.active && player.pauseRequested) PlaybackState.STATE_PAUSED
            else if (p.active) PlaybackState.STATE_PLAYING
            else receiverMediaState(s.running, s.muted)
        media.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    phase,
                    if (p.active) p.positionMs else PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (phase == PlaybackState.STATE_PLAYING) 1f else 0f,
                )
                .build()
        )
    }

    private fun notification(
        s: RadioState,
        p: WavPlaybackState,
        mix: Boolean = focus.mixing,
    ): Notification {
        val open = PlaybackNotice.open(this, p.active)
        if (!mix) updateMediaSession(s, p, open)
        fun action(id: Int, name: String) =
            PendingIntent.getService(
                this,
                id,
                Intent(this, RadioService::class.java).setAction(name),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val builder =
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_sdr)
                .setLargeIcon(appIcon())
                .setContentTitle(if (p.active) "Zare · WAV playback" else "Zare receiver")
                .setContentText(noticeText(s, p))
                .setContentIntent(open)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= 31)
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        builder.addAction(
            Notification.Action.Builder(android.R.drawable.ic_menu_view, "Open", open).build()
        )
        val pausedOrMuted = if (p.active) player.pauseRequested else s.muted
        if (p.active || s.running)
            builder.addAction(
                Notification.Action.Builder(
                        if (pausedOrMuted) android.R.drawable.ic_media_play
                        else android.R.drawable.ic_media_pause,
                        if (p.active) {
                            if (player.pauseRequested) "Resume" else "Pause"
                        } else if (s.muted) "Unmute" else "Mute",
                        action(2, TOGGLE),
                    )
                    .build()
            )
        builder.addAction(
            Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Stop",
                    action(1, STOP),
                )
                .build()
        )
        // A regular foreground notification keeps explicit radio controls while the other
        // player's active media session continues to own headset buttons and the media card.
        if (mix) return builder.build()
        val style = Notification.MediaStyle().setMediaSession(media.sessionToken)
        if (p.active || s.running) style.setShowActionsInCompactView(0, 1, 2)
        else style.setShowActionsInCompactView(0, 1)
        return builder.setStyle(style).build()
    }

    companion object {
        val decoders = DecoderCoordinator()
        val radio = RadioController(decoders)
        internal val signalId = SignalIdentification(radio)
        val selection =
            DecoderSelection(
                    mapOf(
                        "SSTV" to
                            DecoderSwitch(
                                { decoders.state.value.enabled },
                                {
                                    decoders.setEnabled(it)
                                    if (!it) decoders.dismissWindow()
                                },
                            ),
                        "RDS" to
                            DecoderSwitch({ radio.rds.snapshot().enabled }, radio.rds::setEnabled),
                        "YSF" to
                            DecoderSwitch(
                                { YsfRuntime.state.value.enabled },
                                YsfRuntime::setEnabled,
                            ),
                        "DSTAR" to
                            DecoderSwitch(
                                { DstarRuntime.state.value.enabled },
                                DstarRuntime::setEnabled,
                            ),
                        "M17" to
                            DecoderSwitch(
                                { M17Runtime.state.value.enabled },
                                M17Runtime::setEnabled,
                            ),
                        "DMR" to
                            DecoderSwitch(radio.dmr.host::isEnabled) { enabled ->
                                if (enabled)
                                    radio.finishAudioRecording(
                                        "DMR selected · channel audio recording ended"
                                    )
                                radio.dmr.setEnabled(
                                    enabled,
                                    radio.state.value.config.frequencyHz +
                                        radio.state.value.channelOffsetHz,
                                )
                            },
                        "BALLOON" to
                            DecoderSwitch(
                                { BalloonRuntime.host.state.value.enabled },
                                BalloonRuntime.host::setEnabled,
                            ),
                        "ACARS" to DecoderSwitch(radio.acars::isEnabled, radio.acars::setEnabled),
                        "APRS" to
                            DecoderSwitch(
                                { radio.packets.host.snapshot().enabled },
                                radio.packets.host::setEnabled,
                            ),
                        "AIS" to
                            DecoderSwitch(
                                { radio.ais.host.snapshot().enabled },
                                radio.ais::setEnabled,
                            ),
                        "ADSB" to
                            DecoderSwitch(
                                { radio.adsb.host.snapshot().enabled },
                                radio.adsb::setEnabled,
                            ),
                        "ISM" to
                            DecoderSwitch(
                                { radio.ism.host.snapshot().enabled },
                                radio.ism::setEnabled,
                            ),
                        "RS41" to
                            DecoderSwitch(
                                { radio.rs41.host.snapshot().enabled },
                                radio.rs41::setEnabled,
                            ),
                    ),
                    { radio.acars.planId },
                    radio.acars::choosePreset,
                    radio.dmr.host::options,
                    radio.dmr::restoreOptions,
                    { radio.userCommands.allows() },
                )
                .also { owner ->
                    radio.onDecoderTuningChanged = { t, started ->
                        owner.receiverChanged(t, started)
                    }
                }

        internal val scanner = FavoriteScanner()

        internal val channelRecall by lazy { ChannelRecall(radio, selection) }

        internal val satellites by lazy { SatelliteReception(radio, selection) }

        fun openSstv() {
            if (!radio.userCommands.allows()) return
            selection.setEnabled("SSTV", true)
            decoders.openOrArm()
        }

        val player =
            WavPlayer(
                {
                    val s = radio.state.value
                    if (s.muted) 0f else s.volume
                },
                radio::log,
                decoders,
                radio.packets,
                radio.acars,
            )
        private const val CHANNEL = "receiver"
        private const val NOTICE = 101
        private const val STOP = "dev.carpathian.sdr.STOP"
        private const val TOGGLE = "dev.carpathian.sdr.TOGGLE_WAV"
        private const val REFRESH_NOTICE = "dev.carpathian.sdr.REFRESH_NOTICE"
        private const val SEEK = "dev.carpathian.sdr.SEEK_WAV"

        private sealed interface StartRequest {
            fun close()
        }

        private data class RadioStart(
            val source: SdrSource,
            val config: RadioConfig,
            val simulated: Boolean,
            val ready: (() -> Unit)? = null,
            val permitted: () -> Boolean = { true },
            val decoder: String? = null,
            val initialOffset: Int? = null,
        ) : StartRequest {
            override fun close() = source.close()
        }

        private data class FileStart(val file: File, val decoder: String?) : StartRequest {
            override fun close() {}
        }

        private val pending = AtomicReference<StartRequest?>(null)

        private fun stopCurrent(reason: String) {
            radio.stop(reason)
            player.stop(reason)
        }

        fun stop(reason: String = "Stopped") {
            pending.getAndSet(null)?.close()
            selection.sourceStopped()
            stopCurrent(reason)
        }

        private fun enqueue(context: Context, request: StartRequest) {
            if (!radio.userCommands.allows()) {
                request.close()
                selection.cancelPendingSource()
                error("Radio locked")
            }
            if (UsbIdentificationAccess.active()) {
                request.close()
                error("Close USB identification before starting reception")
            }
            pending.getAndSet(request)?.close()
            try {
                context.startForegroundService(Intent(context, RadioService::class.java))
            } catch (e: Exception) {
                if (pending.compareAndSet(request, null)) {
                    request.close()
                    selection.cancelPendingSource()
                }
                throw e
            }
        }

        fun start(
            context: Context,
            source: SdrSource,
            config: RadioConfig,
            simulated: Boolean,
            ready: (() -> Unit)? = null,
            permitted: () -> Boolean = { true },
            initialOffset: Int? = null,
        ) {
            AcquisitionSession.validateReceiver(
                source,
                config,
                dev.carpathian.sdr.core.ReceiverInput.from(source),
            )
            if (source is RspSource) {
                check(radio.acquisitionIdle) { "Wait for the previous USB session to close" }
            }
            check(!player.state.value.active) { "Stop WAV playback first" }
            enqueue(
                context,
                RadioStart(
                    source,
                    config,
                    simulated,
                    ready,
                    permitted,
                    initialOffset = initialOffset,
                ),
            )
        }

        private fun requireFilePlaybackIdle() {
            val s = radio.state.value
            check(
                !s.running &&
                    !s.audioRecording &&
                    !s.audioFinalizing &&
                    !s.capturing &&
                    !player.state.value.active
            ) {
                "Stop receiver/playback and finish captures first"
            }
        }

        internal fun replay(
            context: Context,
            source: RecordedIqSource,
            decoder: String?,
            identifySignal: Boolean = false,
        ) {
            val input =
                try {
                    requireFilePlaybackIdle()
                    require(!identifySignal || decoder == null) {
                        "Signal ID does not select a decoder"
                    }
                    source.forPlayback(decoder, radio.receiverSettings, radio.acars.planId).also {
                        AcquisitionSession.validateReceiver(
                            it,
                            it.replayConfig,
                            dev.carpathian.sdr.core.ReceiverInput.from(it),
                        )
                    }
                } catch (e: Exception) {
                    source.close()
                    throw e
                }
            enqueue(
                context,
                RadioStart(
                    input,
                    input.replayConfig,
                    input.replaySimulated,
                    decoder = decoder,
                    ready =
                        if (identifySignal)
                            ({
                                signalId.dismiss()
                                signalId.workspace.openRecording(
                                    signalId.targetInput(radio.state.value)
                                )
                            })
                        else null,
                ),
            )
        }

        fun play(context: Context, file: File, decoder: String? = null) {
            requireFilePlaybackIdle()
            enqueue(context, FileStart(file, decoder))
        }

        fun protectsRecording(path: String, type: String): Boolean {
            val request = pending.get()
            return (player.state.value.active &&
                File(player.state.value.path).canonicalPath == path) ||
                (request is FileStart && request.file.canonicalPath == path) ||
                (type == "IQ" &&
                    ((radio.state.value.running && radio.state.value.replay) ||
                        (request is RadioStart && request.source is RecordedIqSource)))
        }

        fun refreshNotice(context: Context) {
            val s = radio.state.value
            if (s.running || player.state.value.active)
                context.startService(
                    Intent(context, RadioService::class.java).setAction(REFRESH_NOTICE)
                )
        }

        fun toggle(context: Context) {
            if (player.state.value.active)
                context.startService(Intent(context, RadioService::class.java).setAction(TOGGLE))
        }

        fun seek(context: Context, ms: Long) {
            if (player.state.value.active)
                context.startService(
                    Intent(context, RadioService::class.java)
                        .setAction(SEEK)
                        .putExtra("position", ms)
                )
        }
    }
}
