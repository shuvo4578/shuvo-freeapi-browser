package com.freeapi.browser

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted per-profile cookie storage. GeckoView remains the browser's source
 * of truth; this vault stores the Claude cookie jar for local API requests.
 */
class SessionVault(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("profile_sessions", Context.MODE_PRIVATE)

    @Synchronized
    fun save(profileId: String, cookies: JSONObject) {
        val claudeCookies = cookies.optJSONArray("claude") ?: JSONArray()
        val filtered = JSONArray()
        for (index in 0 until claudeCookies.length()) {
            val cookie = claudeCookies.optJSONObject(index) ?: continue
            val domain = cookie.optString("domain").removePrefix(".")
            if (domain == "claude.ai" || domain.endsWith(".claude.ai")) filtered.put(cookie)
        }
        val payload = JSONObject().put("claude", filtered).toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(payload)
        val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        prefs.edit().putString(profileId, encoded).apply()
    }

    @Synchronized
    fun load(profileId: String): JSONObject? {
        val encoded = prefs.getString(profileId, null) ?: return null
        return runCatching {
            val parts = encoded.split(':', limit = 2)
            require(parts.size == 2) { "Invalid encrypted session" }
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8))
        }.getOrNull()
    }

    @Synchronized
    fun delete(profileId: String) {
        prefs.edit().remove(profileId).apply()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "freeapi-profile-session-v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        /** Returns a Cookie header only if this jar has a recognized session cookie. */
        fun cookieHeader(cookies: JSONObject?): String? {
            val array = cookies?.optJSONArray("claude") ?: return null
            val parts = mutableListOf<String>()
            var hasSession = false
            for (index in 0 until array.length()) {
                val cookie = array.optJSONObject(index) ?: continue
                val name = cookie.optString("name")
                val value = cookie.optString("value")
                if (name.isBlank() || value.isBlank()) continue
                if (name == "sessionKey" || name == "__Secure-next-auth.session-token") {
                    hasSession = true
                }
                parts.add("$name=$value")
            }
            if (!hasSession || parts.isEmpty()) return null
            return parts.joinToString("; ")
        }
    }
}
