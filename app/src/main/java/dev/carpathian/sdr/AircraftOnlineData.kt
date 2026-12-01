package dev.carpathian.sdr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class AircraftOnlineInfo(
    val icao: String,
    val registration: String?,
    val manufacturer: String?,
    val type: String?,
    val typeCode: String?,
    val registeredOwner: String?,
    val country: String?,
)

internal data class AircraftPhotoLink(
    val thumbnail: HttpUrl,
    val original: HttpUrl,
    val photographer: String,
)

/** Online identity only: deliberately has no position, track, speed or packet fields. */
internal object AircraftOnlineData {
    fun icao(value: String): String? =
        value.uppercase(Locale.ROOT).takeIf {
            it.matches(Regex("[0-9A-F]{6}")) && it != "000000" && it != "FFFFFF"
        }

    private fun JsonObject.text(name: String, limit: Int = 160): String? {
        val value =
            get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?: return null
        return value
            .filter { !it.isISOControl() }
            .trim()
            .takeIf { it.isNotBlank() && it.length <= limit && !it.equals("null", true) }
    }

    fun aircraft(json: String, requested: String): AircraftOnlineInfo {
        val root = JsonParser.parseString(json).asJsonObject
        val aircraft = root.getAsJsonObject("response").getAsJsonObject("aircraft")
        require(icao(aircraft.text("mode_s", 6).orEmpty()) == requested) {
            "Aircraft identity mismatch"
        }
        return AircraftOnlineInfo(
            requested,
            aircraft.text("registration", 24),
            aircraft.text("manufacturer"),
            aircraft.text("type"),
            aircraft.text("icao_type", 16),
            aircraft.text("registered_owner"),
            aircraft.text("registered_owner_country_name")
                ?: aircraft.text("registered_owner_country_iso_name", 3),
        )
    }

    private fun airportUrl(value: String?, thumbnail: Boolean): HttpUrl? {
        val url = value?.toHttpUrlOrNull() ?: return null
        if (
            url.scheme != "https" ||
                url.port != 443 ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty() ||
                url.query != null ||
                url.fragment != null
        )
            return null
        val hosts =
            if (thumbnail)
                setOf(
                    "airport-data.com",
                    "www.airport-data.com",
                    "cdn.airport-data.com",
                    "image.airport-data.com",
                )
            else setOf("airport-data.com", "www.airport-data.com")
        if (url.host !in hosts) return null
        val path =
            if (thumbnail)
                Regex(
                    "/images/aircraft/thumbnails/[0-9/]+\\.(jpg|jpeg|png|webp)",
                    RegexOption.IGNORE_CASE,
                )
            else Regex("/aircraft/photo/[0-9]{1,12}(\\.html)?/?")
        return url.takeIf { path.matches(it.encodedPath) }
    }

    fun photo(json: String): AircraftPhotoLink? {
        val root = JsonParser.parseString(json).asJsonObject
        if (root.get("status")?.asInt != 200) return null
        val first = root.getAsJsonArray("data")?.firstOrNull()?.asJsonObject ?: return null
        return AircraftPhotoLink(
            airportUrl(first.text("image", 1024), true) ?: return null,
            airportUrl(first.text("link", 1024), false) ?: return null,
            first.text("photographer", 120) ?: return null,
        )
    }
}
