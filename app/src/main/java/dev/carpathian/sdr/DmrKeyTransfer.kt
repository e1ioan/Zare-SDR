package dev.carpathian.sdr

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Versioned authenticated transfer format; fixed work factor and strict size bounds. */
internal object DmrKeyTransfer {
    private val v2 = "ZAREKEY2".toByteArray()
    private val v1 = "ZAREKEY1".toByteArray()

    private fun derive(password: CharArray, salt: ByteArray): ByteArray {
        require(password.size >= 8) { "Use at least 8 characters" }
        val spec = PBEKeySpec(password, salt, 600000, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun seal(plain: ByteArray, password: CharArray, extended: Boolean = false): ByteArray {
        val magic = if (extended) v2 else v1
        require(plain.size <= 65536)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val key = derive(password, salt)
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            c.updateAAD(magic + salt)
            return magic + salt + c.iv + c.doFinal(plain)
        } finally {
            key.fill(0)
        }
    }

    fun open(data: ByteArray, password: CharArray): ByteArray {
        require(data.size in 52..65600)
        val magic = data.copyOfRange(0, 8)
        require(magic.contentEquals(v1) || magic.contentEquals(v2))
        val salt = data.copyOfRange(8, 24)
        val key = derive(password, salt)
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, data.copyOfRange(24, 36)),
            )
            c.updateAAD(magic + salt)
            return c.doFinal(data.copyOfRange(36, data.size))
        } finally {
            key.fill(0)
        }
    }
}
