package com.creeperof.blink.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed AES-256-GCM credential encryption vault:
 * - On Android devices (`AndroidKeyStore` available), generates and uses a non-exportable
 *   256-bit AES-GCM hardware key (`blink_peer_cred_aes_v1`).
 * - In local JVM unit-test environments (where `AndroidKeyStore` provider is absent),
 *   transparently falls back to an in-process software AES-256-GCM key so encryption,
 *   authentication tag tamper detection, and legacy plaintext migration remain 100% testable.
 */
object CredentialVault {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "blink_peer_cred_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    internal const val ENCRYPTED_PREFIX = "enc:v1:"

    private val secureRandom = SecureRandom()
    private val keyLock = Any()

    // Ephemeral fallback key used strictly when AndroidKeyStore provider is absent (e.g. JVM JUnit)
    @Volatile
    private var jvmFallbackKey: SecretKey? = null

    fun isEncryptedPayload(raw: String?): Boolean =
        !raw.isNullOrBlank() && raw.startsWith(ENCRYPTED_PREFIX)

    fun encrypt(plainJson: String): String {
        val secretKey = resolveSecretKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Let AndroidKeyStore generate a random IV when hardware-backed; provide explicit IV for software key
        val isSoftwareKey = secretKey is SecretKeySpec
        if (isSoftwareKey) {
            val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        }
        val iv = cipher.iv
        require(iv != null && iv.size == GCM_IV_BYTES) { "Invalid AES-GCM IV length" }
        val cipherBytes = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + cipherBytes.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherBytes, 0, combined, iv.size, cipherBytes.size)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(combined)
        return "$ENCRYPTED_PREFIX$encoded"
    }

    fun decrypt(storedPayload: String): String? {
        if (!storedPayload.startsWith(ENCRYPTED_PREFIX)) {
            return storedPayload
        }
        return runCatching {
            val b64 = storedPayload.removePrefix(ENCRYPTED_PREFIX).trim()
            val combined = Base64.getUrlDecoder().decode(b64)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val cipherBytes = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val secretKey = resolveSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun resolveSecretKey(): SecretKey = synchronized(keyLock) {
        val hwKey = runCatching { getOrCreateAndroidKeyStoreKey() }.getOrNull()
        if (hwKey != null) return hwKey
        val existing = jvmFallbackKey
        if (existing != null) return existing
        val raw = ByteArray(32).also { secureRandom.nextBytes(it) }
        return SecretKeySpec(raw, "AES").also { jvmFallbackKey = it }
    }

    private fun getOrCreateAndroidKeyStoreKey(): SecretKey? {
        val ks = runCatching { KeyStore.getInstance(ANDROID_KEYSTORE) }.getOrNull() ?: return null
        ks.load(null)
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }
}
