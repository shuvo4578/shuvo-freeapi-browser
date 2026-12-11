package com.freeapi.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Profile(
    val id: String,
    val name: String,
    val email: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = 0L,
    val lastUrl: String? = null,
    val claudeLoggedIn: Boolean = false,
    val enabled: Boolean = true,
)

/**
 * Profiles are stored in a small JSON file. The id doubles as the Gecko session
 * context id, which is what actually keeps cookies and site storage isolated.
 */
class ProfileStore(context: Context) {

    private val file = File(context.filesDir, "profiles.json")
    private val items = mutableListOf<Profile>()

    init {
        load()
    }

    @Synchronized
    fun all(): List<Profile> = items.toList()

    @Synchronized
    fun get(id: String): Profile? = items.firstOrNull { it.id == id }

    @Synchronized
    fun create(name: String): Profile {
        val profile = Profile(id = UUID.randomUUID().toString(), name = name.trim().ifBlank { "Profile" })
        items.add(profile)
        save()
        return profile
    }

    @Synchronized
    fun update(profile: Profile) {
        val index = items.indexOfFirst { it.id == profile.id }
        if (index >= 0) {
            items[index] = profile
            save()
        }
    }

    /** Records that a profile was opened, without changing anything else. */
    @Synchronized
    fun touch(id: String) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        items[index] = items[index].copy(lastUsedAt = System.currentTimeMillis())
        save()
    }

    @Synchronized
    fun setLastUrl(id: String, url: String) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        items[index] = items[index].copy(lastUrl = url)
        save()
    }

    /**
     * Updates the identity of a profile. An email, when known, becomes the
     * visible profile name so the dashboard matches the Google account.
     */
    @Synchronized
    fun setIdentity(id: String, email: String?, claudeLoggedIn: Boolean) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = items[index]
        items[index] = current.copy(
            name = email ?: current.name,
            email = email ?: current.email,
            claudeLoggedIn = claudeLoggedIn || current.claudeLoggedIn,
        )
        save()
    }

    @Synchronized
    fun setClaudeLoginStatus(id: String, loggedIn: Boolean) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        items[index] = items[index].copy(claudeLoggedIn = loggedIn)
        save()
    }

    /** Turns an account on or off for API routing without touching its login. */
    @Synchronized
    fun setEnabled(id: String, enabled: Boolean) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        items[index] = items[index].copy(enabled = enabled)
        save()
    }

    @Synchronized
    fun delete(id: String) {
        if (items.removeAll { it.id == id }) save()
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val array = JSONArray(file.readText())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                items.add(
                    Profile(
                        id = item.getString("id"),
                        name = item.optString("name", "Profile"),
                        email = item.optString("email").ifBlank { null },
                        createdAt = item.optLong("createdAt", 0L),
                        lastUsedAt = item.optLong("lastUsedAt", 0L),
                        lastUrl = item.optString("lastUrl").ifBlank { null },
                        claudeLoggedIn = item.optBoolean("claudeLoggedIn", false),
                        // Older files have no "enabled" field; those accounts stay on.
                        enabled = item.optBoolean("enabled", true),
                    ),
                )
            }
        }
    }

    private fun save() {
        val array = JSONArray()
        for (profile in items) {
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("email", profile.email ?: "")
                    .put("createdAt", profile.createdAt)
                    .put("lastUsedAt", profile.lastUsedAt)
                    .put("lastUrl", profile.lastUrl ?: "")
                    .put("claudeLoggedIn", profile.claudeLoggedIn)
                    .put("enabled", profile.enabled),
            )
        }
        file.writeText(array.toString())
    }
}
