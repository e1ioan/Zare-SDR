package dev.carpathian.sdr

import android.content.Context
import android.util.AtomicFile
import dev.carpathian.sdr.core.foxhunt.FoxHunt
import dev.carpathian.sdr.core.foxhunt.FoxMark
import dev.carpathian.sdr.core.foxhunt.GeoPoint
import dev.carpathian.sdr.core.foxhunt.HeadingQuality
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved hunts and their marks. Coordinates live only in this private file: it is not a "radio"
 * preference, so configuration backups never carry it, OS backup is disabled for the app, and no
 * coordinate is ever logged. Writes run off the UI thread and replace the file atomically.
 */
internal class FoxHuntStore private constructor(context: Context) {
    private val file =
        AtomicFile(File(File(context.applicationContext.filesDir, "fox-hunt"), "hunts-v1.json"))
    private val mutex = Mutex()
    private var loaded = false
    private val mutable = MutableStateFlow<List<FoxHunt>>(emptyList())
    val hunts: StateFlow<List<FoxHunt>> = mutable.asStateFlow()

    suspend fun load() =
        withContext(Dispatchers.IO) { mutex.withLock { if (!loaded) loadLocked() } }

    private fun loadLocked() {
        mutable.value = runCatching { decode(String(file.readFully(), Charsets.UTF_8)) }.getOrDefault(emptyList())
        loaded = true
    }

    /** Applies [change] to the saved hunts and returns only after the file is written. */
    suspend fun update(change: (List<FoxHunt>) -> List<FoxHunt>) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!loaded) loadLocked()
                val next = change(mutable.value).filter { it.marks.isNotEmpty() }
                if (next == mutable.value) return@withLock
                file.baseFile.parentFile?.mkdirs()
                val out = file.startWrite()
                try {
                    out.write(encode(next).toByteArray(Charsets.UTF_8))
                    file.finishWrite(out)
                } catch (e: Exception) {
                    file.failWrite(out)
                    throw e
                }
                mutable.value = next
            }
        }

    companion object {
        @android.annotation.SuppressLint("StaticFieldLeak") // Only applicationContext is retained.
        @Volatile
        private var instance: FoxHuntStore? = null

        fun get(context: Context): FoxHuntStore =
            instance
                ?: synchronized(this) { instance ?: FoxHuntStore(context).also { instance = it } }

        internal fun encode(hunts: List<FoxHunt>): String {
            val list = JSONArray()
            hunts.forEach { h ->
                val marks = JSONArray()
                h.marks.forEach { m ->
                    marks.put(
                        JSONObject()
                            .put("id", m.id)
                            .put("utc", m.utcMillis)
                            .apply {
                                m.position?.let { put("lat", it.latitude).put("lon", it.longitude) }
                                m.positionAccuracyM?.let { put("accuracyM", it) }
                                m.beamWidthDeg?.let { put("beamWidthDeg", it) }
                                m.levelDbfs?.let { put("dbfs", it.toDouble()) }
                            }
                            .put("manual", m.manualPosition)
                            .put("bearing", m.bearingDeg)
                            .put("trueNorth", m.trueNorth)
                            .put("quality", m.headingQuality.name)
                            .put("gain", m.gainLabel)
                            .put("offsetHz", m.offsetHz)
                    )
                }
                list.put(
                    JSONObject()
                        .put("id", h.id)
                        .put("targetHz", h.targetHz)
                        .put("created", h.createdUtcMillis)
                        .put("marks", marks)
                )
            }
            return JSONObject().put("schema", 1).put("hunts", list).toString()
        }

        /** Invalid entries are dropped individually; one bad mark never loses a hunt. */
        internal fun decode(text: String): List<FoxHunt> {
            val root = JSONObject(text)
            if (root.optInt("schema") != 1) return emptyList()
            val list = root.optJSONArray("hunts") ?: return emptyList()
            return (0 until list.length()).mapNotNull { i ->
                runCatching {
                        val h = list.getJSONObject(i)
                        val id = h.getString("id")
                        val target = h.getLong("targetHz")
                        val marks = h.getJSONArray("marks")
                        FoxHunt(
                            id,
                            target,
                            h.getLong("created"),
                            (0 until marks.length()).mapNotNull { k ->
                                runCatching {
                                        val m = marks.getJSONObject(k)
                                        FoxMark(
                                            m.getString("id"),
                                            id,
                                            target,
                                            m.getLong("utc"),
                                            if (m.has("lat") && m.has("lon"))
                                                GeoPoint(m.getDouble("lat"), m.getDouble("lon"))
                                            else null,
                                            if (m.has("accuracyM")) m.getDouble("accuracyM") else null,
                                            m.optBoolean("manual"),
                                            m.getDouble("bearing"),
                                            m.getBoolean("trueNorth"),
                                            HeadingQuality.valueOf(m.getString("quality")),
                                            if (m.has("beamWidthDeg")) m.getDouble("beamWidthDeg") else null,
                                            if (m.has("dbfs")) m.getDouble("dbfs").toFloat() else null,
                                            m.optString("gain"),
                                            m.optInt("offsetHz"),
                                        )
                                    }
                                    .getOrNull()
                            },
                        )
                    }
                    .getOrNull()
            }
        }
    }
}

/** UI-only fox-hunt preferences. These are in the configuration backup allowlist. */
internal object FoxHuntPreferences {
    const val TONE = "foxHuntToneV1"
    const val NIGHT = "foxHuntNightV1"
    const val GUIDE_SEEN = "foxHuntGuideSeenV1"
}
