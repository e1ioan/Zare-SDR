package dev.carpathian.sdr

import android.Manifest
import android.app.*
import android.app.job.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.google.gson.Gson
import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SatelliteOpen(
    val serial: Long,
    val catalog: Int,
    val aos: String,
    val profile: String?,
)

internal object SatelliteNavigation {
    private val mutable = MutableStateFlow<SatelliteOpen?>(null)
    val request = mutable.asStateFlow()

    fun accept(intent: Intent?) {
        val cat = intent?.getIntExtra("satelliteCatalog", -1) ?: return
        val aos = intent.getStringExtra("satelliteAos") ?: return
        if (cat <= 0 || runCatching { Instant.parse(aos) }.isFailure) return
        // A recreated Activity receives the same Intent; do not reopen Live as a new tap.
        val serial =
            if (intent.hasExtra("satelliteOpenSerial"))
                intent.getLongExtra("satelliteOpenSerial", 0)
            else System.nanoTime().also { intent.putExtra("satelliteOpenSerial", it) }
        mutable.value = SatelliteOpen(serial, cat, aos, intent.getStringExtra("satelliteProfile"))
    }
}

/** Alarm registration and delivery are separate from every radio owner. */
internal object SatelliteReminders {
    private const val PERIODIC = 8022
    private const val ONCE = 8023
    private const val CHANNEL = "satellite-passes"
    private val mutex = Mutex()
    private val gson = Gson()
    private val mutable = MutableStateFlow("Pass notifications off")
    val status = mutable.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val lastFailure = failure.asStateFlow()

    private fun failed(operation: String, error: Exception) {
        val summary = "$operation failed: ${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        mutable.value = summary
        failure.value = (summary + "\n" + error.stackTraceToString()).take(16384)
        android.util.Log.e("SatelliteReminders", summary, error)
    }

    private suspend fun guarded(operation: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed(operation, error)
        }
    }

    private fun preferences(c: Context) = c.getSharedPreferences("satellite-alarms-v1", 0)

    private fun signature(data: SatelliteData): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(
                gson
                    .toJson(
                        listOf(
                            data.entries,
                            data.observer,
                            data.minimumElevation,
                            data.passReminders,
                        )
                    )
                    .toByteArray(Charsets.UTF_8)
            )
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    // Only cached alarm metadata is discarded when malformed; user reminder choices live in
    // SatelliteRepository and are used to rebuild the plan. An explicit array avoids relying on
    // an anonymous TypeToken's generic signature in the shrunk APK.
    private fun decode(text: String?): List<PassAlarm> =
        runCatching {
                gson.fromJson(text ?: "[]", Array<PassAlarm>::class.java).orEmpty().filter { alarm
                    ->
                    runCatching {
                            require(alarm.catalogNumber in 1..999999999)
                            require(alarm.minutesBefore in ReminderPolicy.LEADS)
                            require(alarm.key.isNotBlank() && alarm.satellite.isNotBlank())
                            val aos = Instant.parse(alarm.aosUtc)
                            require(Instant.parse(alarm.losUtc) > aos)
                            require(
                                Instant.parse(alarm.triggerUtc) ==
                                    aos.minusSeconds(alarm.minutesBefore * 60L)
                            )
                        }
                        .isSuccess
                }
            }
            .getOrDefault(emptyList())

    fun exact(c: Context) =
        Build.VERSION.SDK_INT < 31 ||
            c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun allowed(c: Context) =
        (Build.VERSION.SDK_INT < 33 ||
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED) &&
            c.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    fun request(context: Context) {
        try {
            val c = context.applicationContext
            c.getSystemService(JobScheduler::class.java)
                .schedule(
                    JobInfo.Builder(ONCE, ComponentName(c, SatelliteReminderJob::class.java))
                        .setOverrideDeadline(0)
                        .build()
                )
        } catch (error: Exception) {
            failed("Queueing pass alerts", error)
        }
    }

    private fun pending(c: Context, generation: String, key: String, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            c,
            0,
            Intent(c, SatelliteAlarmReceiver::class.java)
                .setAction("dev.carpathian.sdr.SATELLITE_ALARM")
                .setData(
                    Uri.Builder().scheme("zare-alarm").authority(generation).appendPath(key).build()
                )
                .putExtra("generation", generation)
                .putExtra("key", key),
            flags or PendingIntent.FLAG_IMMUTABLE,
        )

    suspend fun reschedule(context: Context) =
        guarded("Scheduling pass alerts") { rebuild(context) }

    private suspend fun rebuild(context: Context) =
        withContext(Dispatchers.Default) {
            val c = context.applicationContext
            val repository = SatelliteRepository.get(c)
            repository.load()
            val data = repository.state.value
            val overrides = data.passReminders.orEmpty()
            val configured =
                data.entries.any { it.notificationMinutes.orEmpty().isNotEmpty() } ||
                    overrides.any { it.minutes.isNotEmpty() }
            SatelliteJobs.periodic(
                c,
                PERIODIC,
                SatelliteReminderJob::class.java,
                configured,
                3600000L,
            )
            val now = Instant.now()
            val prefs = preferences(c)
            val delivered =
                decode(prefs.getString("delivered", null)).filter {
                    Instant.parse(it.losUtc) > now.minusSeconds(172800)
                }
            val predicted =
                if (configured && data.observer != null && allowed(c)) {
                    val hours = maxOf(72, data.predictionHours)
                    val ctx = currentCoroutineContext()
                    val passes =
                        data.entries
                            .filter { e ->
                                e.orbit != null &&
                                    (e.notificationMinutes.orEmpty().isNotEmpty() ||
                                        overrides.any {
                                            it.catalogNumber == e.catalogNumber &&
                                                it.minutes.isNotEmpty()
                                        })
                            }
                            .flatMap { e ->
                                ensureActive()
                                if (e.orbit!!.tuningIssue(now) != null) emptyList()
                                else
                                    runCatching {
                                            PassPrediction.predict(
                                                SatelliteOrbit(e.orbit!!),
                                                data.observer,
                                                now,
                                                hours,
                                                e.effectiveElevation(data.minimumElevation),
                                            ) {
                                                !ctx.isActive
                                            }
                                        }
                                        .getOrElse {
                                            if (it is CancellationException) throw it
                                            emptyList()
                                        }
                            }
                    ReminderPolicy.plan(data.entries, passes, data.minimumElevation, overrides, now)
                        .filterNot { ReminderPolicy.alreadyDelivered(it, delivered) }
                } else emptyList()
            ensureActive()
            mutex.withLock {
                // A settings/orbit revision calculated concurrently must not publish an old plan.
                val latest = repository.state.value
                if (
                    latest.entries != data.entries ||
                        latest.observer != data.observer ||
                        latest.minimumElevation != data.minimumElevation ||
                        latest.passReminders != data.passReminders
                ) {
                    request(c)
                    return@withLock
                }
                val latestDelivered =
                    decode(prefs.getString("delivered", null)).filter {
                        Instant.parse(it.losUtc) > now.minusSeconds(172800)
                    }
                val alarms =
                    predicted.filterNot { ReminderPolicy.alreadyDelivered(it, latestDelivered) }
                val manager = c.getSystemService(AlarmManager::class.java)
                val oldGeneration = prefs.getString("generation", "")!!
                val previous = decode(prefs.getString("alarms", null))
                val generation = UUID.randomUUID().toString()
                check(
                    prefs
                        .edit()
                        .putString("generation", generation)
                        .putString("signature", signature(data))
                        .putString("alarms", gson.toJson(alarms))
                        .putString("delivered", gson.toJson(latestDelivered))
                        .commit()
                )
                previous.forEach { old ->
                    pending(c, oldGeneration, old.key, PendingIntent.FLAG_NO_CREATE)?.let {
                        manager.cancel(it)
                        it.cancel()
                    }
                }
                var exactUsed = exact(c)
                for (alarm in alarms) {
                    val intent =
                        pending(c, generation, alarm.key, PendingIntent.FLAG_UPDATE_CURRENT)!!
                    val at = Instant.parse(alarm.triggerUtc).toEpochMilli()
                    if (exactUsed) {
                        try {
                            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                        } catch (_: SecurityException) {
                            exactUsed = false
                            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                        }
                    } else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                }
                mutable.value =
                    when {
                        !configured -> "Pass notifications off"
                        !allowed(c) ->
                            "Notifications blocked; allow notifications to receive pass alerts"
                        data.observer == null -> "Set observer to schedule pass notifications"
                        else ->
                            "${alarms.size} upcoming alerts" +
                                if (exactUsed) "" else " · may be late"
                    }
            }
        }

    suspend fun deliver(context: Context, intent: Intent, now: Instant = Instant.now()) =
        guarded("Delivering pass alert") { deliverChecked(context, intent, now) }

    private suspend fun deliverChecked(context: Context, intent: Intent, now: Instant) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val c = context.applicationContext
                val prefs = preferences(c)
                if (
                    intent.getStringExtra("generation") != prefs.getString("generation", null) ||
                        !allowed(c)
                )
                    return@withLock
                val repository = SatelliteRepository.get(c)
                repository.load()
                if (prefs.getString("signature", null) != signature(repository.state.value)) {
                    request(c)
                    return@withLock
                }
                val alarm =
                    decode(prefs.getString("alarms", null)).firstOrNull {
                        it.key == intent.getStringExtra("key")
                    } ?: return@withLock
                if (
                    now < Instant.parse(alarm.triggerUtc).minusSeconds(5) ||
                        now >= Instant.parse(alarm.losUtc)
                )
                    return@withLock
                val delivered = decode(prefs.getString("delivered", null))
                if (ReminderPolicy.alreadyDelivered(alarm, delivered)) return@withLock
                val manager = c.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL,
                        "Satellite pass reminders",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    )
                )
                val open =
                    PendingIntent.getActivity(
                        c,
                        0,
                        Intent(c, MainActivity::class.java)
                            .setData(
                                Uri.Builder()
                                    .scheme("zare-pass")
                                    .authority(alarm.catalogNumber.toString())
                                    .appendPath(alarm.aosUtc)
                                    .build()
                            )
                            .putExtra(PlaybackNotice.DESTINATION, "Satellites")
                            .putExtra("satelliteCatalog", alarm.catalogNumber)
                            .putExtra("satelliteAos", alarm.aosUtc)
                            .putExtra("satelliteProfile", alarm.profileId)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            ),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                val time =
                    DateTimeFormatter.ofPattern("EEE HH:mm")
                        .withZone(ZoneId.systemDefault())
                        .format(Instant.parse(alarm.aosUtc))
                val text =
                    "AOS $time · max %.1f° · %s".format(alarm.maximumElevation, alarm.profileLabel)
                val notification =
                    Notification.Builder(c, CHANNEL)
                        .setSmallIcon(R.drawable.ic_stat_sdr)
                        .setContentTitle(alarm.satellite)
                        .setContentText(text)
                        .setStyle(Notification.BigTextStyle().bigText(text))
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .setCategory(Notification.CATEGORY_EVENT)
                        .setShowWhen(true)
                        .setWhen(Instant.parse(alarm.aosUtc).toEpochMilli())
                        .build()
                try {
                    manager.notify(alarm.key, 0, notification)
                } catch (_: SecurityException) {
                    return@withLock
                }
                check(
                    prefs
                        .edit()
                        .putString("delivered", gson.toJson((delivered + alarm).takeLast(1024)))
                        .commit()
                )
            }
        }
}

class SatelliteReminderJob : JobService() {
    private var worker: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker =
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                try {
                    SatelliteReminders.reschedule(this@SatelliteReminderJob)
                } finally {
                    jobFinished(params, false)
                }
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.cancel()
        return false
    }
}

class SatelliteAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                SatelliteReminders.deliver(context, intent)
            } finally {
                result.finish()
            }
        }
    }
}

class SatelliteRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SatelliteReminders.request(context)
    }
}
