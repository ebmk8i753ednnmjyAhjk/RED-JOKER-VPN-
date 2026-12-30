package com.redjoker.vpn

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureVlessStore(context: Context) {
    private val preferences = context.getSharedPreferences("encrypted_vless_servers", Context.MODE_PRIVATE)

    @Synchronized
    fun profiles(): List<VlessProfile> {
        val encrypted = preferences.getString(KEY_PROFILES, null) ?: return emptyList()
        val array = JSONArray(decrypt(encrypted))
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val link = item.getString("link")
            val parsed = VlessLinkParser.parse(link)
            VlessProfile(
                id = item.getString("id"),
                name = parsed.name,
                link = link,
                host = parsed.host,
                port = parsed.port
            )
        }
    }

    @Synchronized
    fun save(link: String): VlessProfile {
        val parsed = VlessLinkParser.parse(link)
        val profile = VlessProfile(
            id = UUID.randomUUID().toString(),
            name = parsed.name,
            link = link.trim(),
            host = parsed.host,
            port = parsed.port
        )
        saveAll(profiles() + profile)
        return profile
    }

    @Synchronized
    fun remove(id: String) {
        saveAll(profiles().filterNot { it.id == id })
    }

    fun profile(id: String): VlessProfile? = profiles().firstOrNull { it.id == id }

    private fun saveAll(profiles: List<VlessProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("link", profile.link)
            )
        }
        check(preferences.edit().putString(KEY_PROFILES, encrypt(array.toString())).commit()) {
            "Could not save the VLESS server securely"
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val payload = ByteBuffer.allocate(cipher.iv.size + encrypted.size)
            .put(cipher.iv)
            .put(encrypted)
            .array()
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val payload = Base64.decode(value, Base64.NO_WRAP)
        require(payload.size > IV_LENGTH) { "Stored VLESS server data is invalid" }
        val buffer = ByteBuffer.wrap(payload)
        val iv = ByteArray(IV_LENGTH).also(buffer::get)
        val encrypted = ByteArray(buffer.remaining()).also(buffer::get)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_LENGTH, iv))
        return cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "red_joker_vless_profiles"
        const val KEY_PROFILES = "profiles"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        const val TAG_LENGTH = 128
    }
}
