package com.freeapi.browser

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class ApiException(
    val status: Int,
    override val message: String,
    val code: String = "api_error",
    val retryAfterMs: Long = 0L,
) : Exception(message)

data class ChatOutcome(
    val text: String,
    val toolCalls: List<JSONObject>,
    val model: String,
    val claudeModel: String,
    val responseModel: String?,
    val account: String,
    val finishReason: String = "stop",
)

/**
 * Picks accounts round-robin and retries on rate limits, expired logins and
 * browser-session failures. A failed account gets a cooldown so the next
 * request skips it until the window passes.
 *
 * Text is forwarded while Claude is still producing it. Once some text has
 * reached the client we cannot silently switch accounts, so fallback is only
 * allowed before the first visible delta.
 */
class ChatRouter(
    private val store: ProfileStore,
    private val bridge: BrowserSessionBridge,
) {

    fun complete(
        prompt: String,
        model: String,
        claudeModel: String,
        effort: String,
        onAccountSelected: (Profile) -> Unit = {},
        onDelta: ((String) -> Unit)? = null,
    ): ChatOutcome {
        val all = store.all()
        val accounts = all.filter { it.claudeLoggedIn && it.enabled }
        all.filterNot { it.claudeLoggedIn }.forEach { profile ->
            ServerState.recordAccountEvent(
                profile.email ?: profile.name,
                "Skipped",
                "Claude not logged in",
            )
        }
        val switchedOff = all.filter { it.claudeLoggedIn && !it.enabled }
        switchedOff.forEach { profile ->
            ServerState.recordAccountEvent(
                profile.email ?: profile.name,
                "Skipped",
                "Turned off in dashboard",
            )
        }
        if (accounts.isEmpty()) {
            val message = if (switchedOff.isNotEmpty()) {
                "All Claude accounts are turned off. Turn one on in the dashboard, then retry."
            } else {
                "No Claude account is logged in. Open a profile, sign in to claude.ai, then retry."
            }
            throw ApiException(503, message, "account_unavailable")
        }

        val count = accounts.size
        // Reserve a slot up front so parallel requests spread over accounts.
        val start = Math.floorMod(ServerState.rotationIndex.getAndIncrement(), count)
        var limited = 0
        var unavailable = 0
        var attempted = 0
        var errors = mutableListOf<String>()
        var lastStatus = 0

        for (offset in 0 until count) {
            val index = Math.floorMod(start + offset, count)
            val profile = accounts[index]
            val cooldown = ServerState.cooldownRemaining(profile.id)
            if (cooldown > 0) {
                ServerState.recordAccountEvent(
                    profile.email ?: profile.name,
                    "Skipped",
                    "Cooling down · ${cooldown / 1000}s left",
                )
                limited++
                continue
            }

            val state = bridge.status(profile.id)
            val loginPage = state.url?.contains("claude.ai/login", ignoreCase = true) == true ||
                state.url?.contains("claude.ai/log-in", ignoreCase = true) == true
            if (state.connected && !state.signedIn && loginPage) {
                ServerState.recordAccountEvent(
                    profile.email ?: profile.name,
                    "Skipped",
                    "Browser page is not signed in",
                )
                unavailable++
                errors.add("${profile.name}: browser page is not signed in")
                continue
            }

            var emitted = 0
            try {
                onAccountSelected(profile)
                val accountName = profile.email ?: profile.name
                val route = if (attempted == 0) "Round-robin" else "Fallback"
                attempted++
                ServerState.recordAccountEvent(accountName, route, "Request started · ${model}")
                val outcome = execute(profile, prompt, model, claudeModel, effort) { delta ->
                    if (onDelta != null) {
                        emitted += delta.length
                        onDelta(delta)
                    }
                }
                ServerState.lastAccount = accountName
                ServerState.lastError = null
                ServerState.clearCooldown(profile.id)
                store.touch(profile.id)
                ServerState.recordAccountEvent(accountName, "Success", "Used ${outcome.claudeModel}")
                ServerState.successRequests.incrementAndGet()
                return outcome
            } catch (error: ApiException) {
                if (error.code == "interrupted") {
                    ServerState.recordAccountEvent(profile.email ?: profile.name, "Interrupted", "Request stopped")
                    ServerState.failedRequests.incrementAndGet()
                    throw error
                }
                lastStatus = error.status
                errors.add("${profile.name}: ${error.message}")
                ServerState.recordAccountEvent(
                    profile.email ?: profile.name,
                    "Failed · HTTP ${error.status}",
                    error.message.take(120),
                )
                if (error.status == 401) {
                    // A single 401 can be transient or come from one endpoint, so
                    // it is not proof that the browser login is gone. The page
                    // level check owns the saved flag; here we only cool down.
                    android.util.Log.w("FreeapiRouter", "Account ${profile.email} returned 401")
                }
                val cooldownMs = when {
                    error.retryAfterMs > 0 -> error.retryAfterMs.coerceIn(5_000L, 24 * 60 * 60_000L)
                    error.status == 401 -> 10 * 60_000L
                    error.status == 403 -> 5 * 60_000L
                    error.status == 429 -> 60_000L
                    else -> 15_000L
                }
                ServerState.markLimited(profile.id, cooldownMs)
                ServerState.lastError = error.message
                if (emitted > 0) {
                    // Part of this answer is already on the wire. Switching accounts now
                    // would splice two different replies together.
                    ServerState.failedRequests.incrementAndGet()
                    throw error
                }
                if (attempted < count) {
                    ServerState.recordAccountEvent(
                        profile.email ?: profile.name,
                        "Fallback",
                        "Trying the next account",
                    )
                }
            }
        }

        ServerState.failedRequests.incrementAndGet()
        val detail = errors.take(4).joinToString("; ")
        val status = when {
            limited == count -> 429
            lastStatus != 0 -> lastStatus
            unavailable == count -> 503
            else -> 502
        }
        val message = when {
            limited == count -> "All Claude accounts are cooling down after rate limits. Try again shortly."
            unavailable == count -> "Claude browser sessions are not signed in. Open the profiles and sign in again."
            detail.isNotBlank() -> "All Claude accounts failed. $detail"
            else -> "Claude request failed on every account."
        }
        throw ApiException(status, message, if (status == 429) "rate_limit_exceeded" else "account_unavailable")
    }

    private fun execute(
        profile: Profile,
        prompt: String,
        model: String,
        claudeModel: String,
        effort: String,
        onDelta: (String) -> Unit,
    ): ChatOutcome {
        android.util.Log.i("FreeapiRouter", "Loading organizations for ${profile.email ?: profile.name}")
        val organizations = request(profile, "GET", "/api/organizations")
        val orgId = parseOrganizationId(organizations)
            ?: throw ApiException(401, "Could not read the Claude organization list.", "auth_error")

        android.util.Log.i("FreeapiRouter", "Creating conversation in $orgId")
        val chatId = UUID.randomUUID().toString()
        val createBody = JSONObject().put("uuid", chatId).put("name", "")
        val create = request(
            profile,
            "POST",
            "/api/organizations/$orgId/chat_conversations",
            createBody,
        )
        ensureSuccess(create, "create conversation")

        val conversationParams = JSONObject()
            .put("name", "")
            .put("model", claudeModel)
            .put("include_conversation_preferences", true)
            .put("paprika_mode", JSONObject.NULL)
            .put("compass_mode", JSONObject.NULL)
            .put("tool_search_mode", "auto")
            .put("is_temporary", false)
            .put("chat_memory_mode", "enabled")
            .put("enabled_imagine", true)

        val humanMessageId = UUID.randomUUID().toString()
        val assistantMessageId = UUID.randomUUID().toString()
        val completionBody = JSONObject()
            .put("attachments", JSONArray())
            .put("files", JSONArray())
            .put("prompt", prompt)
            .put("locale", java.util.Locale.getDefault().toLanguageTag())
            .put("timezone", java.util.TimeZone.getDefault().id)
            .put("turn_message_uuids", JSONObject()
                .put("human_message_uuid", humanMessageId)
                .put("assistant_message_uuid", assistantMessageId))
            .put("model", claudeModel)
            .put("effort", effort)
            .put("thinking_mode", "auto")
            .put("sync_sources", JSONArray())
            .put("completion_request_id", UUID.randomUUID().toString())
            .put("rendering_mode", "messages")
            .put("create_conversation_params", conversationParams)

        android.util.Log.i("FreeapiRouter", "Sending completion with model=$claudeModel effort=$effort")
        val parser = CompletionStreamParser(onDelta)
        val completion = try {
            request(
                profile,
                "POST",
                "/api/organizations/$orgId/chat_conversations/$chatId/completion",
                completionBody,
                timeoutSeconds = 120,
                onChunk = parser::feed,
            )
        } finally {
            parser.finish()
            // Keep the account's conversation list clean; cleanup failures are harmless.
            runCatching {
                bridge.request(
                    profile,
                    "DELETE",
                    "/api/organizations/$orgId/chat_conversations/$chatId",
                    null,
                    timeoutSeconds = 10,
                )
            }
        }

        ensureSuccess(completion, "completion")
        parser.error?.let { throw parserFailure(it) }
        val parsed = parseCompletion(completion.body)
        val answer = parsed.first
        if (answer.isBlank()) {
            throw ApiException(502, "Claude returned an empty response.", "empty_response")
        }
        val (text, toolCalls) = PromptBuilder.parseToolCalls(answer)
        if (text.isBlank() && toolCalls.isEmpty()) {
            throw ApiException(502, "Claude returned an empty response.", "empty_response")
        }
        return ChatOutcome(
            text = text,
            toolCalls = toolCalls,
            model = model,
            claudeModel = claudeModel,
            responseModel = parsed.second,
            account = profile.email ?: profile.name,
            finishReason = if (toolCalls.isNotEmpty()) "tool_calls" else "stop",
        )
    }

    private fun request(
        profile: Profile,
        method: String,
        path: String,
        body: JSONObject? = null,
        timeoutSeconds: Long = 45,
        onChunk: (String) -> Unit = {},
    ): BrowserSessionBridge.Reply {
        val future = bridge.request(
            profile,
            method,
            path,
            body,
            timeoutSeconds = timeoutSeconds,
            onChunk = onChunk,
        )
        return try {
            future.get(timeoutSeconds + 10, TimeUnit.SECONDS)
        } catch (error: TimeoutException) {
            throw ApiException(504, "Claude browser request timed out while requesting $method $path.", "timeout")
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is TimeoutException) {
                throw ApiException(504, "Claude browser request timed out while requesting $method $path.", "timeout")
            }
            throw ApiException(502, cause?.message ?: "Claude browser request failed.", "browser_error")
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ApiException(502, "Claude request was interrupted.", "interrupted")
        }
    }

    private fun ensureSuccess(reply: BrowserSessionBridge.Reply, step: String) {
        if (reply.status in 200..299) return
        val snippet = reply.body.take(400)
        if (reply.status == 429) {
            throw ApiException(
                429,
                "Claude rate limit while trying to $step: $snippet",
                "rate_limit_exceeded",
                reply.retryAfterMs,
            )
        }
        if (reply.status == 401 || reply.status == 403) {
            throw ApiException(
                reply.status,
                "Claude login was rejected while trying to $step. Sign in again in this profile. $snippet",
                "auth_error",
            )
        }
        throw ApiException(502, "Claude returned HTTP ${reply.status} while trying to $step.", "upstream_error")
    }

    private fun parseOrganizationId(reply: BrowserSessionBridge.Reply): String? {
        if (reply.status !in 200..299) {
            if (reply.status == 401 || reply.status == 403) {
                throw ApiException(reply.status, "Claude session is no longer valid.", "auth_error")
            }
            throw ApiException(502, "Could not load Claude organizations (HTTP ${reply.status}).", "upstream_error")
        }
        return runCatching {
            val array = JSONArray(reply.body)
            array.optJSONObject(0)?.optString("uuid")?.ifBlank { null }
        }.getOrNull()
    }

    private fun parseCompletion(raw: String): Pair<String, String?> {
        val text = StringBuilder()
        var sawData = false
        var error: String? = null
        var responseModel: String? = null
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) continue
            sawData = true
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val json = runCatching { JSONObject(data) }.getOrNull() ?: continue
            if (responseModel == null) responseModel = findModel(json)
            if (json.has("completion")) text.append(json.optString("completion"))
            if (json.has("error")) {
                error = json.opt("error")?.toString()
            }
            val delta = json.optJSONObject("delta")
            if (delta != null && delta.has("text")) text.append(delta.optString("text"))
        }
        if (error != null) throw parserFailure(error)
        if (!sawData) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("{")) {
                val json = runCatching { JSONObject(trimmed) }.getOrNull()
                if (json != null) {
                    responseModel = findModel(json)
                    if (json.has("completion")) return json.optString("completion").trim() to responseModel
                    if (json.has("error")) throw parserFailure(json.opt("error").toString())
                }
            }
            return trimmed to responseModel
        }
        return text.toString().trim() to responseModel
    }

    private fun findModel(value: Any?): String? {
        when (value) {
            is JSONObject -> {
                val direct = value.optString("model")
                if (direct.startsWith("claude")) return direct
                val keys = value.keys()
                while (keys.hasNext()) {
                    val found = findModel(value.opt(keys.next()))
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (index in 0 until value.length()) {
                    val found = findModel(value.opt(index))
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun parserFailure(error: String): ApiException {
        val lower = error.lowercase()
        return if ("rate" in lower || "overloaded" in lower || "limit" in lower) {
            ApiException(429, error, "rate_limit_exceeded")
        } else {
            ApiException(502, error, "upstream_error")
        }
    }

    /**
     * Claude streams SSE frames. Frames can be split across browser chunks, so
     * complete lines are buffered before they are parsed.
     */
    private class CompletionStreamParser(private val onDelta: (String) -> Unit) {
        private val pending = StringBuilder()

        @Volatile
        var error: String? = null
            private set

        @Synchronized
        fun feed(chunk: String) {
            if (chunk.isEmpty()) return
            pending.append(chunk)
            while (true) {
                val newline = pending.indexOf("\n")
                if (newline < 0) return
                val line = pending.substring(0, newline).trimEnd('\r')
                pending.delete(0, newline + 1)
                consume(line)
            }
        }

        @Synchronized
        fun finish() {
            if (pending.isNotEmpty()) {
                val line = pending.toString().trimEnd('\r')
                pending.setLength(0)
                consume(line)
            }
        }

        private fun consume(line: String) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return
            val json = runCatching { JSONObject(data) }.getOrNull() ?: return
            if (json.has("error")) {
                error = json.opt("error")?.toString()
                return
            }
            val delta = json.optJSONObject("delta")
            val piece = when {
                json.has("completion") -> json.optString("completion")
                delta != null && delta.has("text") -> delta.optString("text")
                else -> ""
            }
            if (piece.isNotEmpty()) onDelta(piece)
        }
    }
}
