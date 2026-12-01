package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import java.nio.file.Files
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DmrKeyStoreTest {
    @Test
    fun basicKeyUsesOpaqueReferenceAndEncryptedVault() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val master = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
            val file = java.io.File(dir, "keys")
            val store = DmrKeyStore(file) { master }
            val word = byteArrayOf(0x1f, 0)
            val entry = store.save(null, "test", 0, word, VoiceKeySpec.MOTOROLA_BP)
            word.fill(0)
            val row = org.json.JSONObject(file.readText()).getJSONArray("keys").getJSONObject(0)
            assertEquals(0, row.getInt("keyId"))
            org.junit.Assert.assertFalse(row.has("key"))
            org.junit.Assert.assertFalse(row.getString("value") == "HwA=")
            org.junit.Assert.assertArrayEquals(
                byteArrayOf(0x1f, 0),
                DmrKeyStore(file) { master }.load(entry.id).second,
            )
            val transfer = store.export("test-password".toCharArray())
            val target = DmrKeyStore(java.io.File(dir, "new")) { master }
            assertEquals(1, target.import(transfer, "test-password".toCharArray()))
            org.junit.Assert.assertArrayEquals(byteArrayOf(0x1f, 0), target.load(entry.id).second)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                store.save(null, "invalid", 42, byteArrayOf(1, 2), VoiceKeySpec.MOTOROLA_BP)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun encryptionRoundTripRenameDuplicateAirIdsAndDelete() {
        val root = Files.createTempDirectory("keys").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val file = java.io.File(root, "vault")
            val store = DmrKeyStore(file) { master }
            val secret = ByteArray(32) { it.toByte() }
            val a = store.save(null, "A", 7, secret)
            val b = store.save(null, "B", 7, ByteArray(32) { 9 })
            assertFalse(
                file.readText().contains(java.util.Base64.getEncoder().encodeToString(secret))
            )
            val reopened = DmrKeyStore(file) { master }
            reopened.refresh()
            assertEquals(2, reopened.entries.value.size)
            assertArrayEquals(secret, reopened.load(a.id).second)
            reopened.save(a.id, "Renamed", 8, null)
            assertArrayEquals(secret, reopened.load(a.id).second)
            assertEquals(8, reopened.load(a.id).first.keyId)
            reopened.delete(b.id)
            assertEquals(1, reopened.entries.value.size)
            assertTrue(runCatching { reopened.load(b.id) }.isFailure)
            val text = file.readText()
            file.writeText(text.replace("Renamed", "Changed"))
            assertTrue(runCatching { reopened.load(a.id) }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun encryptedTransferPreservesReferencesAndRejectsWrongPasswordTamperingAndConflicts() {
        val root = Files.createTempDirectory("transfer").toFile()
        try {
            fun store(name: String): DmrKeyStore {
                val k = KeyGenerator.getInstance("AES").generateKey()
                return DmrKeyStore(java.io.File(root, name)) { k }
            }
            val a = store("a")
            val b = store("b")
            val k = a.save(null, "Test", 7, ByteArray(32) { it.toByte() })
            val pass = "test-password".toCharArray()
            val data = a.export(pass)
            assertTrue(runCatching { b.import(data, "wrong-password".toCharArray()) }.isFailure)
            assertTrue(
                runCatching {
                        b.import(
                            data.copyOf().also {
                                it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
                            },
                            pass,
                        )
                    }
                    .isFailure
            )
            assertEquals(1, b.import(data, pass))
            assertEquals(0, b.import(data, pass))
            assertEquals(k, b.load(k.id).first)
            a.save(k.id, "Changed", 7, ByteArray(32) { 42 })
            assertTrue(runCatching { b.import(a.export(pass), pass) }.isFailure)
            assertArrayEquals(ByteArray(32) { it.toByte() }, b.load(k.id).second)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun emptyImportInitializesVaultBeforeFirstKeySave() {
        val root = Files.createTempDirectory("empty-key-transfer").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").generateKey()
            val source = DmrKeyStore(java.io.File(root, "source")) { master }
            val destination = java.io.File(root, "destination")
            var established = false
            val restored =
                DmrKeyStore(destination) {
                    check(established || !destination.exists()) { "Vault exists without its key" }
                    established = true
                    master
                }
            val password = "test-password".toCharArray()
            assertEquals(0, restored.import(source.export(password), password))
            val key = restored.save(null, "First", 1, ByteArray(32) { 7 })
            assertArrayEquals(ByteArray(32) { 7 }, restored.load(key.id).second)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mixedAlgorithmsRoundTripAndRenamePreservesType() {
        val root = Files.createTempDirectory("mixed-keys").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").generateKey()
            val file = java.io.File(root, "vault")
            val a = DmrKeyStore(file) { master }
            val b = DmrKeyStore(java.io.File(root, "other")) { master }
            val k128 = a.save(null, "Short", 7, ByteArray(16) { it.toByte() }, VoiceKeySpec.AES_128)
            val k256 = a.save(null, "Long", 7, ByteArray(32) { it.toByte() })
            a.save(k128.id, "Renamed", 8, null)
            assertEquals(VoiceKeySpec.AES_128, a.load(k128.id).first.algorithm)
            assertArrayEquals(ByteArray(16) { it.toByte() }, a.load(k128.id).second)
            assertEquals(VoiceKeySpec.AES_256, a.load(k256.id).first.algorithm)
            val data = a.export("test-password".toCharArray())
            assertEquals(2, b.import(data, "test-password".toCharArray()))
            assertEquals(0, b.import(data, "test-password".toCharArray()))
            assertEquals(a.load(k128.id).first, b.load(k128.id).first)
            assertArrayEquals(a.load(k256.id).second, b.load(k256.id).second)
            assertFalse(
                file
                    .readText()
                    .contains(
                        java.util.Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                    )
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun algorithmChangesRequireNewCorrectLengthBytesAndAreAtomic() {
        val root = Files.createTempDirectory("key-type-change").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").generateKey()
            val file = java.io.File(root, "vault")
            val store = DmrKeyStore(file) { master }
            val k = store.save(null, "Original", 7, ByteArray(32) { 7 })
            val before = file.readBytes()
            assertTrue(
                runCatching { store.save(k.id, "Bad", 7, null, VoiceKeySpec.AES_128) }.isFailure
            )
            assertTrue(
                runCatching { store.save(k.id, "Bad", 7, ByteArray(32), VoiceKeySpec.AES_128) }
                    .isFailure
            )
            assertTrue(
                runCatching { store.save(k.id, "Bad", 7, ByteArray(16), VoiceKeySpec.AES_256) }
                    .isFailure
            )
            assertTrue(runCatching { store.save(k.id, "Bad", 7, ByteArray(16), 0x26) }.isFailure)
            assertArrayEquals(before, file.readBytes())
            store.save(k.id, "Converted", 7, ByteArray(16) { 8 }, VoiceKeySpec.AES_128)
            assertEquals(k.id, store.load(k.id).first.id)
            assertEquals(VoiceKeySpec.AES_128, store.load(k.id).first.algorithm)
            assertArrayEquals(ByteArray(16) { 8 }, store.load(k.id).second)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun encryptedImportRejectsMismatchedAlgorithmLengthWithoutPartialWrite() {
        val root = Files.createTempDirectory("bad-key-import").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").generateKey()
            val file = java.io.File(root, "vault")
            val store = DmrKeyStore(file) { master }
            store.save(null, "Existing", 1, ByteArray(32) { 1 })
            val before = file.readBytes()
            val password = "test-password".toCharArray()
            val rows = org.json.JSONArray()
            for ((name, size) in listOf("valid" to 16, "invalid" to 32)) rows.put(
                org.json
                    .JSONObject()
                    .put("id", name)
                    .put("name", name)
                    .put("keyId", 7)
                    .put("algorithm", VoiceKeySpec.AES_128)
                    .put("key", java.util.Base64.getEncoder().encodeToString(ByteArray(size)))
            )
            val encrypted = DmrKeyTransfer.seal(rows.toString().toByteArray(), password)
            assertTrue(runCatching { store.import(encrypted, password) }.isFailure)
            assertArrayEquals(before, file.readBytes())
            assertEquals(1, store.entries.value.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun arc4RoundTripAndAlgorithmChangesPreserveReferencesAndRejectInvalidLengths() {
        val root = Files.createTempDirectory("arc4-vault").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").generateKey()
            val file = java.io.File(root, "vault")
            val a = DmrKeyStore(file) { master }
            val b = DmrKeyStore(java.io.File(root, "other")) { master }
            val short = ByteArray(5) { it.toByte() }
            val k = a.save(null, "ARC4", 7, short, VoiceKeySpec.ARC4)
            a.save(null, "AES128", 7, ByteArray(16), VoiceKeySpec.AES_128)
            a.save(null, "AES256", 7, ByteArray(32), VoiceKeySpec.AES_256)
            a.save(k.id, "Renamed", 7, null)
            assertEquals(VoiceKeySpec.ARC4, a.load(k.id).first.algorithm)
            assertArrayEquals(short, a.load(k.id).second)
            val before = file.readBytes()
            for (size in listOf(0, 4, 6, 16, 32)) assertTrue(
                runCatching { a.save(k.id, "Bad", 7, ByteArray(size), VoiceKeySpec.ARC4) }.isFailure
            )
            assertTrue(runCatching { a.save(k.id, "Bad", 7, null, VoiceKeySpec.AES_128) }.isFailure)
            assertArrayEquals(before, file.readBytes())
            assertFalse(
                file.readText().contains(java.util.Base64.getEncoder().encodeToString(short))
            )
            val pass = "test-password".toCharArray()
            assertEquals(3, b.import(a.export(pass), pass))
            assertEquals(0, b.import(a.export(pass), pass))
            assertEquals(VoiceKeySpec.ARC4, b.load(k.id).first.algorithm)
            assertArrayEquals(short, b.load(k.id).second)
            a.save(k.id, "AES", 7, ByteArray(16), VoiceKeySpec.AES_128)
            a.save(k.id, "ARC4 again", 7, short, VoiceKeySpec.ARC4)
            assertEquals(k.id, a.load(k.id).first.id)
            a.delete(k.id)
            assertTrue(runCatching { a.load(k.id) }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun malformedArc4ImportIsAtomicAndVaultAlgorithmIsAuthenticated() {
        val root = Files.createTempDirectory("bad-arc4").toFile()
        try {
            val master = KeyGenerator.getInstance("AES").generateKey()
            val file = java.io.File(root, "vault")
            val store = DmrKeyStore(file) { master }
            val k = store.save(null, "Saved", 7, ByteArray(5), VoiceKeySpec.ARC4)
            val before = file.readBytes()
            val rows = org.json.JSONArray()
            for ((id, size) in listOf("valid" to 5, "invalid" to 16)) rows.put(
                org.json
                    .JSONObject()
                    .put("id", id)
                    .put("name", id)
                    .put("keyId", 7)
                    .put("algorithm", VoiceKeySpec.ARC4)
                    .put("key", java.util.Base64.getEncoder().encodeToString(ByteArray(size)))
            )
            val pass = "test-password".toCharArray()
            assertTrue(
                runCatching {
                        store.import(DmrKeyTransfer.seal(rows.toString().toByteArray(), pass), pass)
                    }
                    .isFailure
            )
            assertArrayEquals(before, file.readBytes())
            val altered = org.json.JSONObject(file.readText())
            altered.getJSONArray("keys").getJSONObject(0).put("algorithm", VoiceKeySpec.AES_128)
            file.writeText(altered.toString())
            assertTrue(runCatching { store.load(k.id) }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }
}
