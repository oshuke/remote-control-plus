package com.rc.android.state

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class FingerprintUnlockStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("rc_fingerprint_unlock", Context.MODE_PRIVATE)

    fun getPassword(deviceId: String): String {
        val encoded = prefs.getString(passwordKey(deviceId), "").orEmpty()
        if (encoded.isEmpty()) return ""
        return runCatching { decrypt(encoded) }.getOrDefault("")
    }

    fun hasPassword(deviceId: String): Boolean = getPassword(deviceId).isNotEmpty()

    fun savePassword(deviceId: String, value: String) {
        if (deviceId.isEmpty() || value.isEmpty()) return
        prefs.edit()
            .putString(passwordKey(deviceId), encrypt(value))
            .putStringSet(KEY_DEVICES, configuredDeviceIds() + deviceId)
            .apply()
    }

    fun clearPassword(deviceId: String) {
        val key = keySuffix(deviceId)
        prefs.edit()
            .remove("credential_$key")
            .remove("enabled_$key")
            .remove("prompted_$key")
            .putStringSet(KEY_DEVICES, configuredDeviceIds() - deviceId)
            .apply()
    }

    fun enabled(deviceId: String): Boolean =
        prefs.getBoolean("enabled_${keySuffix(deviceId)}", false)

    fun setEnabled(deviceId: String, enabled: Boolean) {
        prefs.edit().putBoolean("enabled_${keySuffix(deviceId)}", enabled).apply()
    }

    fun prompted(deviceId: String): Boolean =
        prefs.getBoolean("prompted_${keySuffix(deviceId)}", false)

    fun setPrompted(deviceId: String, prompted: Boolean) {
        prefs.edit().putBoolean("prompted_${keySuffix(deviceId)}", prompted).apply()
    }

    fun configuredDeviceIds(): Set<String> =
        prefs.getStringSet(KEY_DEVICES, emptySet()).orEmpty().toSet()

    private fun passwordKey(deviceId: String): String = "credential_${keySuffix(deviceId)}"

    private fun keySuffix(deviceId: String): String = MessageDigest.getInstance("SHA-256")
        .digest(deviceId.toByteArray(Charsets.UTF_8))
        .take(12)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val KEY_DEVICES = "configured_devices"
        const val KEY_ALIAS = "rc_fingerprint_unlock_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH = 12
        const val GCM_TAG_LENGTH_BITS = 128
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        if (raw.size <= GCM_IV_LENGTH) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val iv = raw.copyOfRange(0, GCM_IV_LENGTH)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        return String(cipher.doFinal(raw.copyOfRange(GCM_IV_LENGTH, raw.size)), Charsets.UTF_8)
    }
}
