package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

class AircraftOnlineDataTest {
    private fun aircraft(fields: String) =
        """{"response":{"aircraft":{"mode_s":"ABC123",$fields}}}"""

    private fun photo(
        image: String,
        link: String = "https://airport-data.com/aircraft/photo/000582407",
        author: String = "Test Photographer",
    ) = """{"status":200,"data":[{"image":"$image","link":"$link","photographer":"$author"}]}"""

    private val image = "https://airport-data.com/images/aircraft/thumbnails/000/582/582407.jpg"

    @Test
    fun canonicalIcaoRejectsUnknownAndPathInjection() {
        assertEquals("ABC123", AircraftOnlineData.icao("abc123"))
        for (value in
            listOf(
                "000000",
                "FFFFFF",
                "ABC12",
                "../abc",
                "ABC123?",
                " ABC123",
                "ＡＢＣ１２３",
            )) assertNull(value, AircraftOnlineData.icao(value))
    }

    @Test
    fun parsesOnlyStaticAircraftIdentity() {
        val info =
            AircraftOnlineData.aircraft(
                aircraft(
                    """"registration":"G-TEST","manufacturer":"Example","type":"Test 100","icao_type":"T100","registered_owner":"Test Owner","registered_owner_country_name":"Test Country","latitude":99,"longitude":99"""
                ),
                "ABC123",
            )
        assertEquals("G-TEST", info.registration)
        assertEquals("Test 100", info.type)
        assertEquals("Test Owner", info.registeredOwner)
        assertEquals("Test Country", info.country)
    }

    @Test
    fun nullableAndMalformedOptionalFieldsStayUnknown() {
        val info =
            AircraftOnlineData.aircraft(
                aircraft(
                    """"type":null,"registration":123,"manufacturer":{},"registered_owner":"null","registered_owner_country_iso_name":"PT","unused":null"""
                ),
                "ABC123",
            )
        assertNull(info.type)
        assertNull(info.registration)
        assertNull(info.manufacturer)
        assertNull(info.registeredOwner)
        assertEquals("PT", info.country)
    }

    @Test
    fun rejectsMismatchedIdentityAndBadJson() {
        for (json in
            listOf(
                "{}",
                "[]",
                "null",
                "not JSON",
                """{"response":{"aircraft":{"mode_s":"DEF456"}}}""",
            )) assertTrue(
            json,
            runCatching { AircraftOnlineData.aircraft(json, "ABC123") }.isFailure,
        )
    }

    @Test
    fun fieldsAreBoundedAndControlCharactersRemoved() {
        val info =
            AircraftOnlineData.aircraft(
                aircraft(
                    """"type":"${"x".repeat(161)}","registration":"G-TEST\n","registered_owner":"Owner\u0000","unused":null"""
                ),
                "ABC123",
            )
        assertNull(info.type)
        assertEquals("G-TEST", info.registration)
        assertEquals("Owner", info.registeredOwner)
    }

    @Test
    fun photoRequiresCreditAndSourcePage() {
        assertEquals("Test Photographer", AircraftOnlineData.photo(photo(image))!!.photographer)
        assertNull(AircraftOnlineData.photo(photo(image, author = "")))
        assertNull(AircraftOnlineData.photo(photo(image, link = "https://airport-data.com/")))
        assertNull(AircraftOnlineData.photo("""{"status":404,"data":[]}"""))
    }

    @Test
    fun rejectsNonHttpsUntrustedHostsCredentialsPortsAndOffsiteRedirectTargets() {
        for (url in
            listOf(
                image.replace("https:", "http:"),
                image.replace("airport-data.com", "evil.example"),
                image.replace("airport-data.com", "airport-data.com.evil.example"),
                image.replace("airport-data.com", "user@airport-data.com"),
                image.replace("airport-data.com", "airport-data.com:8443"),
                "$image?to=evil",
                "$image#fragment",
                "https://127.0.0.1/images/aircraft/thumbnails/1.jpg",
                "https://airport-data.com/api/ac_info.json",
            )) assertNull(url, AircraftOnlineData.photo(photo(url)))
    }

    @Test
    fun supportsDocumentedThumbnailCdnHostsAndHtmlPhotoLinks() {
        for (host in
            listOf(
                "www.airport-data.com",
                "cdn.airport-data.com",
                "image.airport-data.com",
            )) assertNotNull(
            AircraftOnlineData.photo(
                photo(
                    image.replace("airport-data.com", host),
                    link = "https://www.airport-data.com/aircraft/photo/000582407.html",
                )
            )
        )
    }
}
