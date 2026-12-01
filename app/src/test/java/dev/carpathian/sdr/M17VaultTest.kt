package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.M17KeyProfile
import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class M17VaultTest {
    @Test
    fun legacyVaultAndTransferSurviveSixProfilesAndAtomicImportFailure() {
        val dir = createTempDirectory().toFile()
        try {
            val file = File(dir, "vault")
            val master = SecretKeySpec(ByteArray(16) { it.toByte() }, "AES")
            // Independent Python AESGCM, key 00..0f, IV 00..0b, v1 AAD as shipped in 243.
            file.writeText(
                """{"version":1,"keys":[{"id":"existing-id","algorithm":36,"keyId":19,"name":"Old DMR","iv":"AAECAwQFBgcICQoL","value":"g3213XIO4UNTy3uRKr5uF1UFMrsDbOzGYSmF5N416x4="}]}"""
            )
            val store = DmrKeyStore(file) { master }
            val old = ByteArray(16) { (it + 16).toByte() }
            assertArrayEquals(old, store.load("existing-id").second)
            val pass = "disposable-transfer".toCharArray()
            val legacy = store.export(pass)
            assertEquals("ZAREKEY1", legacy.copyOf(8).decodeToString())
            val rows =
                M17KeyProfile.entries.map { profile ->
                    val bytes = decodeDmrEditorKey("a7", profile.vaultId)
                    assertEquals(profile.byteCount, bytes.size)
                    assertTrue(bytes.dropLast(1).all { it == 0.toByte() })
                    for (bad in listOf("G", "XY", "0".repeat(profile.byteCount * 2 + 1))) {
                        assertThrows(IllegalArgumentException::class.java) {
                            decodeDmrEditorKey(bad, profile.vaultId)
                        }
                    }
                    if (profile.number <= 3)
                        assertThrows(IllegalArgumentException::class.java) {
                            decodeDmrEditorKey("0", profile.vaultId)
                        }
                    val row = store.save(null, profile.label, 0, bytes, profile.vaultId)
                    bytes.fill(0)
                    assertEquals(0xa7, store.load(row.id).second.last().toInt() and 255)
                    row
                }
            assertEquals(2, JSONObject(file.readText()).getInt("version"))
            store.save("existing-id", "Renamed", 19, null)
            assertArrayEquals(old, store.load("existing-id").second)
            assertEquals(VoiceKeySpec.AES_128, store.load("existing-id").first.algorithm)
            val transfer = store.export(pass)
            assertEquals("ZAREKEY2", transfer.copyOf(8).decodeToString())
            val imported = DmrKeyStore(File(dir, "imported")) { master }
            assertEquals(1, imported.import(legacy, pass))
            assertEquals(6, imported.import(transfer, pass))
            rows.forEach {
                assertArrayEquals(store.load(it.id).second, imported.load(it.id).second)
            }
            val plain = JSONArray(DmrKeyTransfer.open(transfer, pass).decodeToString())
            plain.getJSONObject(0).put("id", "first-new-id")
            plain.getJSONObject(plain.length() - 1).put("algorithm", 9999)
            val invalid = DmrKeyTransfer.seal(plain.toString().encodeToByteArray(), pass, true)
            val before = file.readBytes()
            assertThrows(IllegalArgumentException::class.java) { store.import(invalid, pass) }
            assertArrayEquals(before, file.readBytes())
            val tampered = JSONObject(file.readText())
            tampered.getJSONArray("keys").getJSONObject(0).put("name", "tampered")
            file.writeText(tampered.toString())
            assertTrue(
                runCatching {
                        store.load(tampered.getJSONArray("keys").getJSONObject(0).getString("id"))
                    }
                    .isFailure
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replacedOrDeletedSelectionInvalidatesPendingReaderAndAudio() {
        val dir = createTempDirectory().toFile()
        try {
            val master = SecretKeySpec(ByteArray(16), "AES")
            val store = DmrKeyStore(File(dir, "vault")) { master }
            val p = M17KeyProfile.AES_128
            val bytes = ByteArray(16) { 51 }
            val ref = store.save(null, "test", 0, bytes, p.vaultId).id
            val runtime = M17Runtime
            runtime.setEnabled(true)
            fun load() {
                runtime.selectKey(ref, p, bytes, 433450000, runtime.vaultRevision)
            }
            val owner = Any()
            load()
            runtime.bind(owner, runtime.ticket, "replay-a", 433450000)
            assertEquals(p, runtime.selectedProfile(owner))
            val at =
                M17Observation(
                    dev.carpathian.sdr.core.decoders.IqClock("a", "a", 250000, 433450000),
                    433450000,
                    0,
                    0,
                    null,
                    dev.carpathian.sdr.core.decoders.M17Link("TEST", "@ALL", 0x395, null, true),
                )
            val targets = ReceivedTargetRepository()
            runtime.publish(
                owner,
                dev.carpathian.sdr.core.decoders.M17Event.Voice(true, ByteArray(16)),
                at,
                ShortArray(320),
                targets,
            ) {
                true
            }
            assertTrue(runtime.hasAudio())
            val prior = runtime.selectionRevision
            store.save(ref, "updated", 0, ByteArray(16) { 42 }, p.vaultId)
            assertFalse(runtime.hasAudio())
            assertFalse(
                runtime.selectIfCurrent(prior, ref, p, bytes, 433450000, runtime.vaultRevision)
            )
            load()
            runtime.bind(Any(), runtime.ticket, "different-source", 433450000)
            assertNull(runtime.state.value.keyRef)
            load()
            store.delete(ref)
            assertNull(runtime.state.value.keyRef)
        } finally {
            M17Runtime.setEnabled(false)
            dir.deleteRecursively()
        }
    }
}
