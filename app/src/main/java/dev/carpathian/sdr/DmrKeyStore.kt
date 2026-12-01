package dev.carpathian.sdr

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.carpathian.sdr.core.decoders.M17KeyProfile
import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Values never leave this store except as caller-owned temporary byte arrays. IO callers only. */
internal class DmrKeyStore(private val file: File, private val masterKey: () -> SecretKey) :
    DmrKeyAccess {
    private val mutable = MutableStateFlow<List<DmrSavedKey>>(emptyList())
    val entries = mutable.asStateFlow()

    private fun read(): JSONArray {
        if (!file.exists()) return JSONArray()
        check(file.length() <= 131072) { "Key store is too large" }
        val root = JSONObject(file.readText())
        check(root.getInt("version") in 1..2) { "Unsupported key store" }
        return root.getJSONArray("keys").also { check(it.length() <= 128) }
    }

    private fun meta(o: JSONObject) =
        DmrSavedKey(
            o.getString("id"),
            o.getString("name"),
            o.getInt("keyId"),
            o.getInt("algorithm"),
        )

    private fun aad(k: DmrSavedKey) =
        "Zare-key-v1:${k.id}:${k.algorithm}:${k.keyId}:${k.name}".toByteArray()

    private fun decrypt(o: JSONObject): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = Base64.getDecoder().decode(o.getString("iv"))
        check(iv.size == 12)
        c.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(128, iv))
        c.updateAAD(aad(meta(o)))
        val bytes = c.doFinal(Base64.getDecoder().decode(o.getString("value")))
        if (
            !VaultKeyProfile.valid(meta(o).algorithm, bytes) ||
                (!VaultKeyProfile.hasKeyId(meta(o).algorithm) && meta(o).keyId != 0)
        ) {
            bytes.fill(0)
            error("Invalid key profile")
        }
        return bytes
    }

    private fun write(rows: JSONArray) {
        // Establish the vault key even when importing an empty key collection.
        masterKey()
        file.parentFile!!.mkdirs()
        val temp = File(file.parentFile, file.name + ".partial")
        try {
            temp.outputStream().use { out ->
                val version =
                    if (
                        (0 until rows.length()).any {
                            M17KeyProfile.fromVault(meta(rows.getJSONObject(it)).algorithm) != null
                        }
                    )
                        2
                    else 1
                out.write(
                    JSONObject().put("version", version).put("keys", rows).toString().toByteArray()
                )
                out.fd.sync()
            }
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temp.delete()
        }
        mutable.value =
            (0 until rows.length())
                .map { meta(rows.getJSONObject(it)) }
                .sortedBy { it.name.lowercase() }
    }

    @Synchronized
    override fun refresh() {
        val a = read()
        mutable.value =
            (0 until a.length()).map { meta(a.getJSONObject(it)) }.sortedBy { it.name.lowercase() }
    }

    @Synchronized
    override fun load(id: String): Pair<DmrSavedKey, ByteArray> {
        val a = read()
        val o =
            (0 until a.length())
                .map { a.getJSONObject(it) }
                .firstOrNull { it.getString("id") == id }
                ?: error("Key missing; select another key")
        return meta(o) to decrypt(o)
    }

    @Synchronized
    fun save(
        id: String?,
        name: String,
        keyId: Int,
        bytes: ByteArray?,
        algorithm: Int? = null,
    ): DmrSavedKey {
        require(name.trim().isNotEmpty() && name.trim().length <= 80 && keyId in 0..255)
        // Legacy rename callers preserve an existing key's algorithm. Creating defaults to AES256.
        val chosen =
            algorithm
                ?: id?.let { existing ->
                    val rows = read()
                    (0 until rows.length())
                        .map { rows.getJSONObject(it) }
                        .firstOrNull { it.getString("id") == existing }
                        ?.getInt("algorithm")
                }
                ?: VoiceKeySpec.AES_256
        val size = VaultKeyProfile.bytes(chosen)
        require(VaultKeyProfile.hasKeyId(chosen) || keyId == 0)
        require(size > 0 && (bytes == null || VaultKeyProfile.valid(chosen, bytes)))
        val a = read()
        check(id != null || a.length() < 128) { "Maximum 128 keys" }
        val k = DmrSavedKey(id ?: UUID.randomUUID().toString(), name.trim(), keyId, chosen)
        val secret =
            bytes?.copyOf()
                ?: load(k.id).let { old ->
                    if (old.first.algorithm != chosen) {
                        old.second.fill(0)
                        error("Changing algorithm requires a new key")
                    }
                    old.second
                }
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, masterKey())
            c.updateAAD(aad(k))
            val o =
                JSONObject()
                    .put("id", k.id)
                    .put("name", k.name)
                    .put("keyId", k.keyId)
                    .put("algorithm", k.algorithm)
                    .put("iv", Base64.getEncoder().encodeToString(c.iv))
                    .put("value", Base64.getEncoder().encodeToString(c.doFinal(secret)))
            val rows = JSONArray()
            for (i in 0 until a.length()) if (a.getJSONObject(i).getString("id") != k.id)
                rows.put(a.getJSONObject(i))
            rows.put(o)
            write(rows)
            M17Runtime.vaultChanged(k.id)
            return k
        } finally {
            secret.fill(0)
        }
    }

    @Synchronized
    fun delete(id: String) {
        val a = read()
        val rows = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).getString("id") != id)
            rows.put(a.getJSONObject(i))
        write(rows)
        M17Runtime.vaultChanged(id)
    }

    @Synchronized
    fun export(password: CharArray): ByteArray {
        val plain = JSONArray()
        val a = read()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val k = meta(o)
            val bytes = decrypt(o)
            try {
                plain.put(
                    JSONObject()
                        .put("id", k.id)
                        .put("name", k.name)
                        .put("keyId", k.keyId)
                        .put("algorithm", k.algorithm)
                        .put("key", Base64.getEncoder().encodeToString(bytes))
                )
            } finally {
                bytes.fill(0)
            }
        }
        val bytes = plain.toString().toByteArray()
        try {
            return DmrKeyTransfer.seal(
                bytes,
                password,
                (0 until a.length()).any {
                    M17KeyProfile.fromVault(meta(a.getJSONObject(it)).algorithm) != null
                },
            )
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun import(data: ByteArray, password: CharArray): Int {
        val bytes = DmrKeyTransfer.open(data, password)
        val secrets = mutableListOf<ByteArray>()
        try {
            val incoming = JSONArray(String(bytes, Charsets.UTF_8))
            require(incoming.length() <= 128)
            val old = read()
            val out = JSONArray(old.toString())
            val ids = mutableSetOf<String>()
            var added = 0
            for (i in 0 until incoming.length()) {
                val o = incoming.getJSONObject(i)
                val k = meta(o)
                require(
                    k.id.length in 1..80 &&
                        ids.add(k.id) &&
                        k.name.isNotBlank() &&
                        k.name.length <= 80 &&
                        k.keyId in 0..255 &&
                        (VaultKeyProfile.hasKeyId(k.algorithm) || k.keyId == 0) &&
                        VaultKeyProfile.bytes(k.algorithm) > 0
                )
                val secret = Base64.getDecoder().decode(o.getString("key"))
                secrets += secret
                require(VaultKeyProfile.valid(k.algorithm, secret))
                val existing =
                    (0 until old.length())
                        .map { old.getJSONObject(it) }
                        .firstOrNull { it.getString("id") == k.id }
                if (existing != null) {
                    val previous = decrypt(existing)
                    secrets += previous
                    require(
                        meta(existing).keyId == k.keyId &&
                            meta(existing).algorithm == k.algorithm &&
                            java.security.MessageDigest.isEqual(previous, secret)
                    ) {
                        "Conflicting key reference"
                    }
                    continue
                }
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, masterKey())
                c.updateAAD(aad(k))
                out.put(
                    JSONObject()
                        .put("id", k.id)
                        .put("name", k.name)
                        .put("keyId", k.keyId)
                        .put("algorithm", k.algorithm)
                        .put("iv", Base64.getEncoder().encodeToString(c.iv))
                        .put("value", Base64.getEncoder().encodeToString(c.doFinal(secret)))
                )
                added++
            }
            require(out.length() <= 128)
            write(out)
            return added
        } finally {
            bytes.fill(0)
            secrets.forEach { it.fill(0) }
        }
    }

    companion object {
        @Volatile private var instance: DmrKeyStore? = null

        fun get(context: Context): DmrKeyStore =
            instance
                ?: synchronized(this) {
                    val app = context.applicationContext
                    instance
                        ?: DmrKeyStore(File(app.noBackupFilesDir, "dmr-keys.json")) {
                                val ks =
                                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                                check(
                                    ks.containsAlias("zare-dmr-vault-v1") ||
                                        !File(app.noBackupFilesDir, "dmr-keys.json").exists()
                                ) {
                                    "Key storage unavailable"
                                }
                                (ks.getKey("zare-dmr-vault-v1", null) as? SecretKey)
                                    ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                                        init(
                                            KeyGenParameterSpec.Builder(
                                                    "zare-dmr-vault-v1",
                                                    KeyProperties.PURPOSE_ENCRYPT or
                                                        KeyProperties.PURPOSE_DECRYPT,
                                                )
                                                .setKeySize(256)
                                                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                                                .setEncryptionPaddings(
                                                    KeyProperties.ENCRYPTION_PADDING_NONE
                                                )
                                                .build()
                                        )
                                        generateKey()
                                    }
                            }
                            .also { instance = it }
                }
    }
}
