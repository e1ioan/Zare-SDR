package dev.carpathian.sdr.core.decoders.voice

import kotlin.test.*
import org.junit.Test

class DmrReceivedCoordinatesTest {
    private val body = "GPRMC,001405.000,A,4547.8320,N,02409.1260,E,0.00,0.00,161126,,,A"

    private fun sentence(body: String): String {
        val checksum = body.fold(0) { a, c -> a xor c.code }
        return "$$body*${"%02X".format(checksum)}\r\n"
    }

    @Test
    fun capturedRadioFormatIsInterpretableWithoutInnerChecksum() {
        // Same field defects as the CRC-verified capture, with synthetic coordinates.
        val text = "\$GPRMC,001405.000,A,4100.0000,N,809.1260\u0000,W,0.00,0.00,161126,,,A\u0000"
        val p = assertNotNull(DmrReceivedCoordinates.parse(text, 3))
        assertEquals(41.0, p.latitude)
        assertEquals(-(8 + 9.126 / 60), p.longitude)
        assertFalse(p.nmeaChecksumValid)
        assertFalse(p.nmeaChecksumPresent)
        assertTrue(p.formatNotes.any { it.contains("NUL") })
        assertTrue(p.formatNotes.any { it.contains("zero") })
    }

    @Test
    fun standardRmcKeepsChecksumAndReportedTime() {
        val p = assertNotNull(DmrReceivedCoordinates.parse(sentence(body), 19))
        assertEquals(45.7972, p.latitude)
        assertEquals(24.1521, p.longitude)
        assertTrue(p.nmeaChecksumPresent && p.nmeaChecksumValid)
        assertEquals(26, p.reportedTime!!.yearTwoDigits)
        assertNull(p.reportedUtcMillis)
    }

    @Test
    fun wrongMissingAndMalformedNmeaChecksumsDoNotGateCoordinates() {
        val good = sentence(body)
        for (s in listOf(good.dropLast(4) + "ZZ\r\n", good.dropLast(4) + "FF\r\n", "$$body")) {
            val p = assertNotNull(DmrReceivedCoordinates.parse(s, 3))
            assertEquals(45.7972, p.latitude)
            assertFalse(p.nmeaChecksumValid)
        }
    }

    @Test
    fun packetCrcIsMandatoryForEveryParser() {
        val texts = listOf(sentence(body), "!4100.00N/00800.00W>test", "41.0000, -8.0000")
        for (text in texts) for (flags in listOf(0, 1, 2, 4, 16, 17, 18)) assertNull(
            DmrReceivedCoordinates.parse(text, flags)
        )
    }

    @Test
    fun invalidCoordinatesAreNeverRepairedByRemovingInteriorBytes() {
        for (b in
            listOf(
                body.replace("4547.8320", "9147.8320"),
                body.replace("4547.8320", "4560.0000"),
                body.replace("02409.1260", "18109.1260"),
                body.replace("4547.8320", "45\u000047.8320"),
                body.replace(",N,", ",?,"),
                body.replace("4547.8320", "NaN"),
            )) assertNull(DmrReceivedCoordinates.parse("$$b", 3))
    }

    @Test
    fun voidFixNeverBecomesAMapPosition() {
        val p = assertNotNull(DmrReceivedCoordinates.parse("$" + body.replace(",A,", ",V,"), 3))
        assertEquals(VoiceFixValidity.INVALID, p.fixValidity)
        assertNull(p.latitude)
        assertNull(p.longitude)
    }

    @Test
    fun brokenOptionalTimeAndCourseDoNotDiscardCoordinates() {
        val p =
            assertNotNull(
                DmrReceivedCoordinates.parse(
                    "$" + body.replace("001405.000", "999999").replace("0.00,161126", "999,999999"),
                    3,
                )
            )
        assertEquals(45.7972, p.latitude)
        assertNull(p.reportedTime)
        assertNull(p.courseDegrees)
    }

    @Test
    fun aprsInformationAndTnc2TextUseExistingPositionParser() {
        for (text in
            listOf("!4100.00N/00800.00W>test", "N0CALL>APRS,WIDE1-1:!4100.00N/00800.00W>test")) {
            val p = assertNotNull(DmrReceivedCoordinates.parse(text, 3))
            assertEquals(41.0, p.latitude)
            assertEquals(-8.0, p.longitude)
            assertEquals(VoiceCoordinateFormat.APRS, p.coordinateFormat)
        }
        assertNull(DmrReceivedCoordinates.parse("!41 0.00N/00800.00W>ambiguous", 3))
    }

    @Test
    fun decimalCoordinateMessagesAreExplicitAndRangeChecked() {
        for (text in
            listOf("41.0000, -8.0000", "Lat: 41.0000 Long: -8.0000", "geo:41.0000,-8.0000")) {
            val p = assertNotNull(DmrReceivedCoordinates.parse(text, 3))
            assertEquals(41.0, p.latitude)
            assertEquals(-8.0, p.longitude)
            assertEquals(VoiceCoordinateFormat.DECIMAL, p.coordinateFormat)
        }
        for (text in
            listOf(
                "91.0000, -8.0000",
                "41.0000, -181.0000",
                "message 41.0000, -8.0000",
                "12, 34",
            )) assertNull(DmrReceivedCoordinates.parse(text, 3))
    }

    @Test
    fun hemisphereAndZeroAreNotInferredFromPhoneLocation() {
        for (ns in listOf("N", "S")) for (ew in listOf("E", "W")) {
            val p =
                assertNotNull(
                    DmrReceivedCoordinates.parse(
                        "$" + body.replace(",N,", ",$ns,").replace(",E,", ",$ew,"),
                        3,
                    )
                )
            assertEquals(if (ns == "N") 45.7972 else -45.7972, p.latitude)
            assertEquals(if (ew == "E") 24.1521 else -24.1521, p.longitude)
        }
        assertEquals(
            0.0,
            assertNotNull(DmrReceivedCoordinates.parse("0.0000, 0.0000", 3)).longitude,
        )
    }

    @Test
    fun inputBoundsAndUnknownTextStayUnmapped() {
        assertNull(DmrReceivedCoordinates.parse("x".repeat(4097), 3))
        assertNull(DmrReceivedCoordinates.parse("hello world", 3))
    }
}
