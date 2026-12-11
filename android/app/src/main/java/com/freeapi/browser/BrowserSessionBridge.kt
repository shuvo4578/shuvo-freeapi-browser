package com.freeapi.browser

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

/**
 * Runs authenticated Claude requests inside an isolated Gecko profile session.
 * The page itself performs the fetch, so Cloudflare sees the same browser that
 * signed in and the session cookies never leave the engine.
 */
class BrowserSessionBridge(private val app: App) {

    data class Reply(val status: Int, val body: String, val retryAfterMs: Long = 0L)
    data class Status(
        val sessionStarted: Boolean,
        val connected: Boolean,
        val signedIn: Boolean,
        val loginVerified: Boolean,
        val url: String?,
        val error: String?,
    )

    private data class Pending(
        val future: CompletableFuture<Reply>,
        val onStart: (Int) -> Unit,
        val onChunk: (String) -> Unit,
        val body: StringBuilder = StringBuilder(),
        var status: Int = 0,
        var retryAfterMs: Long = 0,
    )

    private class Holder(val profile: Profile, val session: GeckoSession) {
        @Volatile
        var port: WebExtension.Port? = null

        @Volatile
        var connected = false

        @Volatile
        var signedIn = profile.claudeLoggedIn

        @Volatile
        var loginVerified = false

        @Volatile
        var lastUrl: String? = null

        @Volatile
        var lastError: String? = null
        val queued = ArrayDeque<Pair<String, JSONObject>>()
        val pending = ConcurrentHashMap<String, Pending>()
    }

    private val main = Handler(Looper.getMainLooper())
    private val holders = ConcurrentHashMap<String, Holder>()
    private val lock = Any()

    fun request(
        profile: Profile,
        method: String,
        path: String,
        body: JSONObject? = null,
        timeoutSeconds: Long = 120,
        onStart: (Int) -> Unit = {},
        onChunk: (String) -> Unit = {},
    ): CompletableFuture<Reply> {
        val result = CompletableFuture<Reply>()
        val requestId = UUID.randomUUID().toString()
        val pending = Pending(result, onStart, onChunk)
        val timeoutTask = Runnable {
            if (result.completeExceptionally(TimeoutException("Claude request timed out"))) {
                holders[profile.id]?.pending?.remove(requestId)
                android.util.Log.w("FreeapiBridge", "Timeout after ${timeoutSeconds}s: $method $path")
            }
        }
        main.postDelayed(timeoutTask, timeoutSeconds * 1000)
        result.whenComplete { _, _ -> main.removeCallbacks(timeoutTask) }

        app.withAccountBridge { extension ->
            if (extension == null) {
                result.completeExceptionally(IllegalStateException("Browser request bridge could not be installed"))
                return@withAccountBridge
            }
            if (result.isDone) return@withAccountBridge
            val holder = getOrCreateHolder(profile, extension)
            holder.pending[requestId] = pending
            android.util.Log.i("FreeapiBridge", "Send $method $path via ${holder.profile.id} (port=${holder.port != null})")
            val message = JSONObject()
                .put("type", "request")
                .put("id", requestId)
                .put("method", method)
                .put("path", path)
            if (body != null) message.put("body", body)
            main.post {
                synchronized(holder) {
                    val port = holder.port
                    if (port == null) {
                        holder.queued.addLast(requestId to message)
                    } else {
                        runCatching { port.postMessage(message) }
                            .onFailure {
                                holder.pending.remove(requestId)
                                result.completeExceptionally(it)
                            }
                    }
                }
            }
        }
        return result
    }

    fun status(profileId: String): Status {
        val holder = holders[profileId] ?: return Status(false, false, false, false, null, null)
        return synchronized(holder) {
            Status(
                sessionStarted = true,
                connected = holder.connected && holder.port != null,
                signedIn = holder.signedIn,
                loginVerified = holder.loginVerified,
                url = holder.lastUrl,
                error = holder.lastError,
            )
        }
    }

    /** Starts hidden Claude pages so the saved login state can be re-checked. */
    fun warm(profiles: List<Profile>) {
        for (profile in profiles.filter {
            it.enabled && (it.claudeLoggedIn || it.lastUrl?.contains("claude.ai") == true)
        }) {
            if (holders.containsKey(profile.id)) continue
            app.withAccountBridge { extension ->
                if (extension != null) getOrCreateHolder(profile, extension)
            }
        }
    }

    /** Reloads a profile session so a fresh login is picked up by the hidden page. */
    fun refresh(profile: Profile) {
        val holder = holders[profile.id]
        if (holder != null) {
            main.post { holder.session.reload() }
            return
        }
        warm(listOf(profile))
    }

    private fun getOrCreateHolder(profile: Profile, extension: WebExtension): Holder {
        holders[profile.id]?.let { return it }
        synchronized(lock) {
            holders[profile.id]?.let { return it }
            check(Looper.myLooper() == Looper.getMainLooper()) { "Gecko sessions must be created on the main thread" }
            val session = GeckoSession(
                GeckoSessionSettings.Builder()
                    .contextId(profile.id)
                    .allowJavascript(true)
                    .build(),
            )
            val holder = Holder(profile, session)
            holders[profile.id] = holder
            android.util.Log.i("FreeapiBridge", "Creating hidden session for ${profile.email ?: profile.name}")
            session.webExtensionController.setMessageDelegate(extension, nativeDelegate, NATIVE_APP)
            session.navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean,
                ) {
                    val current = url ?: return
                    val previous = holder.lastUrl
                    holder.lastUrl = current
                    android.util.Log.i("FreeapiBridge", "Page loaded: $current")
                    if (previous == null || previous.substringBefore('#') != current.substringBefore('#')) {
                        app.profiles.setLastUrl(profile.id, current)
                    }
                }

                override fun onLoadError(
                    session: GeckoSession,
                    uri: String?,
                    error: org.mozilla.geckoview.WebRequestError,
                ): GeckoResult<String>? {
                    holder.lastError = "Page load failed: ${error.code}"
                    android.util.Log.w("FreeapiBridge", "Page load failed: $uri code=${error.code}")
                    return null
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest,
                ): GeckoResult<AllowOrDeny>? {
                    val host = runCatching { java.net.URI(request.uri).host?.lowercase() }.getOrNull()
                    val allowed = host == "claude.ai" ||
                        host?.endsWith(".claude.ai") == true ||
                        host == "accounts.google.com" ||
                        host?.endsWith(".google.com") == true
                    if (allowed) {
                        return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
            }
            session.open(app.runtime)
            session.setActive(true)
            session.loadUri(CLAUDE_HOME)
            return holder
        }
    }

    private val nativeDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            val session = port.sender.session ?: return
            val holder = holders.values.firstOrNull { it.session === session } ?: return
            synchronized(holder) {
                holder.port = port
                holder.connected = true
                android.util.Log.i("FreeapiBridge", "Request bridge connected at ${holder.lastUrl ?: "unknown URL"}")
                port.setDelegate(portDelegate)
                while (holder.queued.isNotEmpty()) {
                    val (id, message) = holder.queued.removeFirst()
                    if (holder.pending.containsKey(id)) {
                        runCatching { port.postMessage(message) }
                            .onFailure { holder.pending.remove(id)?.future?.completeExceptionally(it) }
                    }
                }
            }
        }

        override fun onMessage(
            nativeApp: String,
            message: Any,
            sender: WebExtension.MessageSender,
        ): GeckoResult<Any>? {
            val session = sender.session ?: return null
            val holder = holders.values.firstOrNull { it.session === session } ?: return null
            val payload = message as? JSONObject ?: return null
            if (payload.optString("type") != "identity") return null
            if (!sender.isTopLevel) return null
            val host = payload.optString("host")
            if (host != "claude.ai" && !host.endsWith(".claude.ai")) return null

            val signedIn = payload.optBoolean("claudeLoggedIn")
            val loginVerified = payload.optBoolean("loginVerified")
            if (signedIn) {
                holder.signedIn = true
            }
            if (loginVerified) {
                holder.signedIn = signedIn
                holder.loginVerified = true
            }
            holder.lastUrl = payload.optString("url").ifBlank { holder.lastUrl }
            val profileId = holder.profile.id
            if (signedIn) {
                val latest = app.profiles.get(profileId)
                app.profiles.setIdentity(profileId, latest?.email, claudeLoggedIn = true)
            } else if (loginVerified) {
                // The page called Claude's own API and got 401, so the saved
                // session is genuinely gone.
                app.profiles.setClaudeLoginStatus(profileId, false)
            }
            return null
        }
    }

    private val portDelegate = object : WebExtension.PortDelegate {
        override fun onPortMessage(message: Any, port: WebExtension.Port) {
            val session = port.sender.session ?: return
            val holder = holders.values.firstOrNull { it.session === session } ?: return
            val event = message as? JSONObject ?: return
            if (event.optString("type") == "ready") {
                holder.connected = true
                if (event.optBoolean("loginVerified")) {
                    holder.signedIn = event.optBoolean("signedIn", holder.signedIn)
                    holder.loginVerified = true
                }
                holder.lastUrl = event.optString("url").ifBlank { holder.lastUrl }
                holder.lastError = null
                return
            }
            val id = event.optString("id")
            val pending = holder.pending[id] ?: return
            when (event.optString("type")) {
                "response-start" -> {
                    pending.status = event.optInt("status", 0)
                    android.util.Log.i("FreeapiBridge", "Received upstream HTTP ${pending.status}")
                    pending.retryAfterMs = event.optLong("retryAfterMs", 0)
                    runCatching { pending.onStart(pending.status) }
                }
                "response-chunk" -> {
                    val chunk = event.optString("data")
                    pending.body.append(chunk)
                    runCatching { pending.onChunk(chunk) }
                }
                "response-done" -> {
                    android.util.Log.i("FreeapiBridge", "Response complete, ${pending.body.length} chars")
                    val response = Reply(pending.status, pending.body.toString(), pending.retryAfterMs)
                    holder.pending.remove(id)
                    pending.future.complete(response)
                }
                "response-error" -> {
                    holder.pending.remove(id)
                    android.util.Log.w("FreeapiBridge", "Request failed: ${event.optString("message")}")
                    pending.future.completeExceptionally(
                        IllegalStateException(event.optString("message", "Claude request failed")),
                    )
                }
            }
        }

        override fun onDisconnect(port: WebExtension.Port) {
            val session = port.sender.session ?: return
            val holder = holders.values.firstOrNull { it.session === session } ?: return
            val waiting = synchronized(holder) {
                if (holder.port !== port) return
                holder.port = null
                holder.connected = false
                holder.pending.values.toList().also { holder.pending.clear() }
            }
            waiting.forEach {
                it.future.completeExceptionally(IllegalStateException("Claude browser connection closed"))
            }
        }
    }

    fun closeProfile(profileId: String) {
        val holder = holders.remove(profileId) ?: return
        val close = Runnable {
            synchronized(holder) {
                holder.port?.disconnect()
                holder.port = null
                holder.pending.values.forEach {
                    it.future.completeExceptionally(IllegalStateException("Profile was removed"))
                }
                holder.pending.clear()
                holder.queued.clear()
                holder.session.close()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) close.run() else main.post(close)
    }

    fun closeAll() {
        val ids = holders.keys.toList()
        for (id in ids) closeProfile(id)
    }

    companion object {
        private const val NATIVE_APP = "browser"
        private const val CLAUDE_HOME = "https://claude.ai/new"
    }
}
