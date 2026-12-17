package com.stardive.android.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API keys, kept encrypted with a key in the Android Keystore. Ported from
 * `App/SecretStore.swift`, where the Keychain did this job. Nothing here is ever written to disk
 * in the clear, logged, or compiled into the app.
 */
object SecretStore {
    enum class Name(val key: String) {
        openrouter("openrouter"),
        cerebras("cerebras"),
        gmi("gmi"),
        soniox("soniox"),
    }

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "stardive-secrets"
    private const val PREFERENCES = "stardive.secrets"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun get(context: Context, name: Name): String? {
        val stored = preferences(context).getString(name.key, null) ?: return null
        return try {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            if (raw.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
            String(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
        } catch (error: Exception) {
            // A key that can no longer be read is a key that is not there.
            null
        }
    }

    fun set(context: Context, name: Name, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        preferences(context).edit().putString(name.key, Base64.encodeToString(combined, Base64.NO_WRAP)).apply()
    }

    fun remove(context: Context, name: Name) {
        preferences(context).edit().remove(name.key).apply()
    }

    /** Which secrets are present, for the status display. Never the values. */
    fun present(context: Context): Map<String, Boolean> =
        Name.entries.associate { it.key to (get(context, it) != null) }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
}
