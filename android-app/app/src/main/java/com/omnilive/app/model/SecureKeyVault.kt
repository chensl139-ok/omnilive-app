package com.omnilive.app.model

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure-JVM testable AES-256-GCM symmetric cipher core for API key encryption at rest.
 * Wire format: "encv1:" + Base64(12-byte IV || ciphertext || 16-byte GCM tag).
 */
class AesGcmCipherCore(private val keyProvider: () -> SecretKey) {

    fun isEncrypted(raw: String): Boolean = raw.startsWith(PREFIX)

    fun encrypt(plaintext: String): String {
        if (plaintext.isBlank()) return ""
        if (isEncrypted(plaintext)) return plaintext
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        return PREFIX + Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(stored: String): String {
        if (stored.isBlank()) return ""
        if (!isEncrypted(stored)) return stored
        val payload = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
        if (payload.size <= IV_BYTES + 16) return ""
        val iv = payload.copyOfRange(0, IV_BYTES)
        val ct = payload.copyOfRange(IV_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    companion object {
        const val PREFIX = "encv1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        fun generateSoftwareKey(): SecretKey {
            val kg = KeyGenerator.getInstance("AES")
            kg.init(256, SecureRandom())
            return kg.generateKey()
        }
    }
}

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM API Key Vault (v5.0.0).
 * Keeps all provider API keys encrypted at rest with automatic lossless migration from legacy plaintext.
 */
object SecureKeyVault {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "omnilive_api_vault_v5"

    private val core by lazy { AesGcmCipherCore(::getOrCreateHardwareKey) }

    fun isEncrypted(value: String): Boolean = core.isEncrypted(value)

    fun encrypt(plaintext: String): String {
        if (plaintext.isBlank()) return ""
        return runCatching { core.encrypt(plaintext) }.getOrDefault(plaintext)
    }

    fun decrypt(stored: String): String {
        if (stored.isBlank()) return ""
        if (!core.isEncrypted(stored)) return stored
        return runCatching { core.decrypt(stored) }.getOrDefault("")
    }

    private fun getOrCreateHardwareKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }
}
