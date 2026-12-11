package com.freeapi.browser

import android.content.Context
import java.security.SecureRandom

/**
 * Keeps one stable local API key for the app. The key is generated once and
 * stays the same across restarts and app updates; it is not a Claude key.
 */
class ApiKeyStore(context: Context) {

    private val prefs = context.getSharedPreferences("api_settings", Context.MODE_PRIVATE)

    fun getOrCreate(): String {
        val saved = prefs.getString(KEY_API, null)
        if (!saved.isNullOrBlank()) return saved

        val random = ByteArray(24)
        SecureRandom().nextBytes(random)
        val key = "sk-freeapi-" + random.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        prefs.edit().putString(KEY_API, key).apply()
        return key
    }

    companion object {
        private const val KEY_API = "api_key"
    }
}
