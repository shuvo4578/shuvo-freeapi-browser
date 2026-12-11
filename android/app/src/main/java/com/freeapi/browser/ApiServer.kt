package com.freeapi.browser

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object ServerState {
    const val PORT = 8787

    @Volatile
    var running: Boolean = false

    val rotationIndex = AtomicInteger(0)
    val successRequests = AtomicLong(0)
    val failedRequests = AtomicLong(0)

    @Volatile
    var lastAccount: String? = null

    @Volatile
    var lastError: String? = null

    data class AccountEvent(val time: String, val account: String, val stage: String, val detail: String)

    private val eventLock = Any()
    private val accountEvents = ArrayDeque<AccountEvent>()

    fun recordAccountEvent(account: String, stage: String, detail: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        synchronized(eventLock) {
            accountEvents.addLast(AccountEvent(time, account, stage, detail))
            while (accountEvents.size > 80) accountEvents.removeFirst()
        }
    }

    fun recentAccountEvents(): List<AccountEvent> = synchronized(eventLock) { accountEvents.toList() }

    private val cooldowns = ConcurrentHashMap<String, Long>()

    fun markLimited(profileId: String, durationMs: Long) {
        cooldowns[profileId] = System.currentTimeMillis() + durationMs.coerceAtLeast(1_000)
    }

    fun cooldownRemaining(profileId: String): Long {
        val until = cooldowns[profileId] ?: return 0L
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0) cooldowns.remove(profileId, until)
        return remaining.coerceAtLeast(0L)
    }

    fun clearCooldown(profileId: String) {
        cooldowns.remove(profileId)
    }

    fun clearRemovedProfiles(profiles: List<Profile>) {
        val valid = profiles.mapTo(mutableSetOf()) { it.id }
        cooldowns.keys.removeIf { it !in valid }
    }
}

/** Local OpenAI-compatible API backed by Claude sessions in GeckoView. */
class ApiServer(
    private val store: ProfileStore,
    private val router: ChatRouter,
    private val apiKey: String,
    port: Int = ServerState.PORT,
) : NanoHTTPD("127.0.0.1", port) {

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.trimEnd('/').ifBlank { "/" }
        if (session.method == Method.OPTIONS) return withCors(newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", ""))
        if (!isAuthorized(session)) {
            return withCors(
                json(401, errorJson("Invalid API key.", "authentication_error", "invalid_api_key")),
            )
        }

        return try {
            val response = when {
                session.method == Method.GET && path == "/" ->
                    json(200, JSONObject().put("status", "ok").put("service", "freeapi-browser"))

                session.method == Method.GET && path == "/health" ->
                    json(200, JSONObject().put("status", "ok").put("service", "freeapi-browser"))

                session.method == Method.GET && path == "/status" -> json(200, statusJson())

                session.method == Method.GET && (path == "/v1/accounts" || path == "/accounts") ->
                    json(200, accountsJson())

                session.method == Method.GET && (path == "/v1/models" || path == "/models") ->
                    json(200, modelsJson())

                session.method == Method.GET && (path.startsWith("/v1/models/") || path.startsWith("/models/")) ->
                    json(200, modelJson(path.substringAfterLast('/')))

                session.method == Method.POST && (path == "/v1/chat/completions" || path == "/chat/completions") ->
                    handleChat(session)

                else -> json(404, errorJson("Route not found.", "not_found_error", "not_found"))
            }
            withCors(response)
        } catch (error: ApiException) {
            withCors(json(error.status, errorJson(error.message, error.code, error.code)))
        } catch (error: Exception) {
            android.util.Log.e("FreeapiApi", "Request failed: $path", error)
            withCors(json(500, errorJson("Internal API error.", "server_error", "internal_error")))
        }
    }

    private data class StreamEvent(val bytes: ByteArray? = null, val end: Boolean = false)

    private fun handleChat(session: IHTTPSession): Response {
        val declaredLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (declaredLength > MAX_REQUEST_CHARS) {
            throw ApiException(413, "Request body is too large.", "request_too_large")
        }
        val bodyText = readRequestBody(session)
        if (bodyText.toByteArray(StandardCharsets.UTF_8).size > MAX_REQUEST_CHARS) {
            throw ApiException(413, "Request body is too large.", "request_too_large")
        }
        val body = try {
            JSONObject(bodyText)
        } catch (_: Exception) {
            throw ApiException(400, "Invalid JSON request body.", "invalid_json")
        }

        val messages = body.optJSONArray("messages")
            ?: throw ApiException(400, "The messages field must be an array.", "invalid_messages")
        if (messages.length() == 0) throw ApiException(400, "The messages array is empty.", "invalid_messages")
        if (messages.length() > MAX_MESSAGES) throw ApiException(413, "Too many messages.", "too_many_messages")
        validateRequestOptions(body)

        val model = body.optString("model", PromptBuilder.ALL_MODELS.first())
        val target = PromptBuilder.resolveModel(model)

        val functions = body.optJSONArray("functions")
        val tools = body.optJSONArray("tools")?.takeIf { it.length() > 0 }
            ?: legacyTools(functions)
        val choiceRaw = body.opt("tool_choice").takeIf { it != null && it != JSONObject.NULL }
            ?: body.opt("function_call")
        val choice = parseToolChoice(choiceRaw)
        val promptTools = if (choice.mode == "none") null else tools
        if (choice.mode == "function" && promptTools == null) {
            throw ApiException(400, "A named tool was required, but no tools were provided.", "invalid_tool_choice")
        }

        val responseFormat = body.optJSONObject("response_format")
        val maxTokens = when {
            body.has("max_completion_tokens") -> body.optInt("max_completion_tokens", -1)
            body.has("max_tokens") -> body.optInt("max_tokens", -1)
            else -> null
        }
        if (maxTokens != null && maxTokens < 1) {
            throw ApiException(400, "max_tokens must be a positive integer.", "invalid_max_tokens")
        }
        val stop = parseStop(body.opt("stop"))
        val parallel = parseParallel(body.opt("parallel_tool_calls"))
        val options = PromptBuilder.FormatOptions(
            parallelToolCalls = parallel,
            toolChoice = choice.mode,
            toolChoiceName = choice.name,
            responseFormat = responseFormat,
            maxTokens = maxTokens,
            stopSequences = stop,
        )

        val prompt = PromptBuilder.format(messages, promptTools, options)
        if (prompt.isBlank()) throw ApiException(400, "Prompt is empty.", "empty_prompt")
        if (prompt.length > MAX_PROMPT_CHARS) throw ApiException(413, "Prompt is too large.", "prompt_too_large")

        val effort = overrideEffort(body, target.effort)
        val claudeModel = target.claudeModel

        if (body.optBoolean("stream", false)) {
            return streamingResponse(
                prompt,
                target.alias,
                claudeModel,
                effort,
                canStreamText = promptTools == null && stop.isEmpty() && maxTokens == null,
                maxTokens = maxTokens,
                stop = stop,
                choice = choice,
                parallel = parallel,
            )
        }
        val outcome = finalizeOutcome(
            completeWithToolRetry(prompt, target.alias, claudeModel, effort, choice),
            maxTokens,
            stop,
            parallel,
        )
        return json(200, completionJson(outcome))
    }

    private data class ToolChoice(val mode: String = "auto", val name: String? = null)

    private fun legacyTools(functions: JSONArray?): JSONArray? {
        if (functions == null || functions.length() == 0) return null
        val converted = JSONArray()
        for (index in 0 until functions.length()) {
            val function = functions.optJSONObject(index) ?: continue
            converted.put(JSONObject().put("type", "function").put("function", function))
        }
        return converted.takeIf { it.length() > 0 }
    }

    private fun parseToolChoice(value: Any?): ToolChoice {
        if (value == null || value == JSONObject.NULL) return ToolChoice()
        if (value is String) {
            return when (value.lowercase()) {
                "auto" -> ToolChoice()
                "none" -> ToolChoice(mode = "none")
                "required" -> ToolChoice(mode = "required")
                else -> throw ApiException(400, "Invalid tool_choice value.", "invalid_tool_choice")
            }
        }
        if (value is JSONObject) {
            val function = value.optJSONObject("function")
            val name = function?.optString("name")?.takeIf { it.isNotBlank() }
                ?: value.optString("name").takeIf { it.isNotBlank() }
                ?: throw ApiException(400, "tool_choice function name is missing.", "invalid_tool_choice")
            return ToolChoice(mode = "function", name = name)
        }
        throw ApiException(400, "Invalid tool_choice value.", "invalid_tool_choice")
    }

    private fun parseParallel(value: Any?): Boolean = when (value) {
        null, JSONObject.NULL -> true
        is Boolean -> value
        else -> throw ApiException(400, "parallel_tool_calls must be a boolean.", "invalid_parallel_tool_calls")
    }

    private fun parseStop(value: Any?): List<String> = when (value) {
        null, JSONObject.NULL -> emptyList()
        is String -> listOf(value).also {
            if (value.isEmpty()) throw ApiException(400, "stop must not be empty.", "invalid_stop")
        }
        is JSONArray -> (0 until value.length()).map { index ->
            val item = value.opt(index) as? String
            item?.takeIf { it.isNotEmpty() }
                ?: throw ApiException(400, "stop must contain non-empty strings.", "invalid_stop")
        }.also {
            if (it.isEmpty()) throw ApiException(400, "stop must not be an empty array.", "invalid_stop")
        }
        else -> throw ApiException(400, "stop must be a string or array of strings.", "invalid_stop")
    }

    private fun overrideEffort(body: JSONObject, default: String): String {
        val reasoning = body.optJSONObject("reasoning")
        val requested = when {
            body.has("reasoning_effort") -> body.optString("reasoning_effort")
            reasoning?.has("effort") == true -> reasoning.optString("effort")
            else -> return default
        }.lowercase()
        val mapped = when (requested) {
            "minimal" -> "low"
            "xhigh" -> "extra"
            else -> requested
        }
        if (mapped !in PromptBuilder.EFFORT_LEVELS) {
            throw ApiException(400, "Unsupported reasoning effort: $requested", "invalid_reasoning_effort")
        }
        return mapped
    }

    private fun completeWithToolRetry(
        prompt: String,
        model: String,
        claudeModel: String,
        effort: String,
        choice: ToolChoice,
        onAccountSelected: (Profile) -> Unit = {},
        onDelta: ((String) -> Unit)? = null,
    ): ChatOutcome {
        val outcome = router.complete(prompt, model, claudeModel, effort, onAccountSelected, onDelta)
        if (choice.mode != "function" && choice.mode != "required") return outcome
        if (outcome.toolCalls.isNotEmpty()) return outcome
        val target = if (choice.mode == "function") {
            "You must call the tool `${choice.name}` now. Reply with only a <tool_call> block."
        } else {
            "You must call one of the available tools now. Reply with only a <tool_call> block."
        }
        ServerState.recordAccountEvent("api", "Retry", "Tool call missing; asking again")
        return router.complete(
            "$prompt\n\n$target",
            model,
            claudeModel,
            effort,
            onAccountSelected,
            onDelta,
        )
    }

    private fun finalizeOutcome(
        outcome: ChatOutcome,
        maxTokens: Int?,
        stop: List<String>,
        parallel: Boolean = true,
    ): ChatOutcome {
        val calls = if (!parallel && outcome.toolCalls.size > 1) outcome.toolCalls.take(1) else outcome.toolCalls
        if (calls.isNotEmpty()) return outcome.copy(toolCalls = calls)
        var text = outcome.text
        var finishReason = outcome.finishReason
        val stopAt = stop.mapNotNull { sequence -> text.indexOf(sequence).takeIf { it >= 0 } }
            .minOrNull()
        if (stopAt != null) {
            text = text.substring(0, stopAt)
            finishReason = "stop"
        }
        if (maxTokens != null) {
            // Claude's web completion endpoint does not expose a token budget.
            // Bound the returned text to a conservative token-to-character estimate.
            val maxChars = maxTokens.toLong().times(3).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (text.length > maxChars) {
                val prefix = text.substring(0, maxChars)
                val boundary = prefix.lastIndexOfAny(charArrayOf(' ', '\n', '\t'))
                text = if (boundary > 0) prefix.substring(0, boundary) else prefix
                finishReason = "length"
            }
        }
        return outcome.copy(text = text, finishReason = finishReason)
    }

    private fun validateRequestOptions(body: JSONObject) {
        val nValue = body.opt("n")
        if (nValue != null && nValue != JSONObject.NULL) {
            val n = nValue as? Number
                ?: throw ApiException(400, "n must be an integer.", "invalid_n")
            if (n.toInt() != 1 || n.toDouble() != 1.0) {
                throw ApiException(400, "Claude web supports only n=1.", "unsupported_parameter")
            }
        }
        for (field in listOf("temperature", "top_p")) {
            val value = body.opt(field)
            if (value != null && value != JSONObject.NULL && value !is Number) {
                throw ApiException(400, "$field must be a number.", "invalid_parameter")
            }
        }
    }

    private fun streamingResponse(
        prompt: String,
        model: String,
        claudeModel: String,
        effort: String,
        canStreamText: Boolean,
        maxTokens: Int?,
        stop: List<String>,
        choice: ToolChoice,
        parallel: Boolean,
    ): Response {
        val queue: BlockingQueue<StreamEvent> = LinkedBlockingQueue()
        val responseId = "chatcmpl-${java.util.UUID.randomUUID()}"
        val created = System.currentTimeMillis() / 1000
        val deltaSink: ((String) -> Unit)? = if (canStreamText) {
            { delta ->
                offerStreamEvent(
                    queue,
                    streamChunk(responseId, created, model, JSONObject().put("content", delta), null),
                )
            }
        } else {
            null
        }
        val producer = Thread({
            try {
                offerStreamEvent(
                    queue,
                    streamChunk(responseId, created, model, JSONObject().put("role", "assistant"), null),
                )
                val outcome = finalizeOutcome(
                    completeWithToolRetry(
                        prompt,
                        model,
                        claudeModel,
                        effort,
                        choice,
                        onAccountSelected = { profile -> ServerState.lastAccount = profile.email ?: profile.name },
                        onDelta = deltaSink,
                    ),
                    maxTokens,
                    stop,
                    parallel,
                )
                if (outcome.toolCalls.isNotEmpty()) {
                    outcome.toolCalls.forEachIndexed { index, call ->
                        val function = call.optJSONObject("function") ?: JSONObject()
                        val tool = JSONObject()
                            .put("index", index)
                            .put("id", call.optString("id"))
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", function.optString("name"))
                                    .put("arguments", function.optString("arguments")),
                            )
                        offerStreamEvent(
                            queue,
                            streamChunk(
                                responseId,
                                created,
                                model,
                                JSONObject().put("tool_calls", JSONArray().put(tool)),
                                null,
                            ),
                        )
                    }
                    offerStreamEvent(
                        queue,
                        streamChunk(responseId, created, model, JSONObject(), "tool_calls"),
                    )
                } else {
                    // When tools or limits are present text is buffered instead of
                    // streamed live, so it can be trimmed before it reaches the client.
                    if (!canStreamText) {
                        for (piece in splitForStream(outcome.text)) {
                            offerStreamEvent(
                                queue,
                                streamChunk(responseId, created, model, JSONObject().put("content", piece), null),
                            )
                        }
                    }
                    offerStreamEvent(
                        queue,
                        streamChunk(responseId, created, model, JSONObject(), outcome.finishReason),
                    )
                }
                offerStreamEvent(queue, "data: [DONE]\n\n")
            } catch (error: Exception) {
                val apiError = error as? ApiException
                val event = JSONObject()
                    .put(
                        "error",
                        JSONObject()
                            .put("message", apiError?.message ?: "Claude streaming request failed")
                            .put("type", apiError?.code ?: "api_error")
                            .put("code", apiError?.code ?: "api_error"),
                    )
                offerStreamEvent(queue, "data: $event\n\n")
                offerStreamEvent(queue, "data: [DONE]\n\n")
            } finally {
                queue.offer(StreamEvent(end = true))
            }
        }, "freeapi-stream-producer")
        producer.isDaemon = true
        producer.start()

        val input = object : java.io.InputStream() {
            private var current = ByteArray(0)
            private var offset = 0

            @Volatile
            private var done = false

            override fun read(): Int {
                val one = ByteArray(1)
                val count = read(one, 0, 1)
                return if (count < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (offset >= current.size) {
                    if (done) return -1
                    val event = try {
                        queue.take()
                    } catch (error: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Stream interrupted", error)
                    }
                    if (event.end) {
                        done = true
                        return -1
                    }
                    current = event.bytes ?: ByteArray(0)
                    offset = 0
                }
                val count = minOf(len, current.size - offset)
                System.arraycopy(current, offset, buffer, off, count)
                offset += count
                return count
            }

            override fun close() {
                done = true
                queue.clear()
                queue.offer(StreamEvent(end = true))
                producer.interrupt()
                super.close()
            }
        }
        val response = newChunkedResponse(Response.Status.OK, "text/event-stream; charset=utf-8", input)
        response.addHeader("Cache-Control", "no-cache")
        response.addHeader("X-Accel-Buffering", "no")
        return response
    }

    private fun offerStreamEvent(queue: BlockingQueue<StreamEvent>, data: String) {
        queue.offer(StreamEvent(data.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun splitForStream(text: String): List<String> =
        Regex("\\S+\\s*|\\s+").findAll(text).map { it.value }.toList()

    private fun streamChunk(
        id: String,
        created: Long,
        model: String,
        delta: JSONObject,
        finishReason: String?,
    ): String {
        val choice = JSONObject().put("index", 0).put("delta", delta)
        if (finishReason == null) choice.put("finish_reason", JSONObject.NULL)
        else choice.put("finish_reason", finishReason)
        return "data: " + JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice)) + "\n\n"
    }

    private fun readRequestBody(session: IHTTPSession): String {
        val files = HashMap<String, String>()
        return try {
            session.parseBody(files)
            files["postData"] ?: ""
        } catch (error: Exception) {
            throw ApiException(400, "Could not read request body.", "invalid_body")
        }
    }

    private fun completionJson(outcome: ChatOutcome): JSONObject {
        val message = JSONObject()
            .put("role", "assistant")
            .put("content", if (outcome.toolCalls.isEmpty()) outcome.text else JSONObject.NULL)
        if (outcome.toolCalls.isNotEmpty()) {
            val toolCalls = JSONArray()
            outcome.toolCalls.forEach(toolCalls::put)
            message.put("tool_calls", toolCalls)
        }
        val promptTokens = (outcome.text.length / 4).coerceAtLeast(1)
        val completionTokens = (outcome.text.length / 4).coerceAtLeast(1)
        return JSONObject()
            .put("id", "chatcmpl-${java.util.UUID.randomUUID()}")
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000)
            .put("model", outcome.model)
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put("message", message)
                        .put("finish_reason", outcome.finishReason),
                ),
            )
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", promptTokens)
                    .put("completion_tokens", completionTokens)
                    .put("total_tokens", promptTokens + completionTokens),
            )
    }

    private fun statusJson(): JSONObject {
        val profiles = store.all()
        ServerState.clearRemovedProfiles(profiles)
        val ready = profiles.count { it.claudeLoggedIn }
        return JSONObject()
            .put("status", if (ServerState.running) "online" else "stopped")
            .put("service", "freeapi-browser")
            .put("api_base", "http://127.0.0.1:${ServerState.PORT}/v1")
            .put("total_profiles", profiles.size)
            .put("logged_in", ready)
            .put("active", profiles.count { it.claudeLoggedIn && it.enabled })
            .put("rotation_index", ServerState.rotationIndex.get())
            .put("last_account", ServerState.lastAccount ?: JSONObject.NULL)
            .put("last_error", ServerState.lastError ?: JSONObject.NULL)
            .put("success_requests", ServerState.successRequests.get())
            .put("failed_requests", ServerState.failedRequests.get())
            .put("accounts", accountArray(profiles))
    }

    private fun accountsJson(): JSONObject {
        val profiles = store.all()
        return JSONObject()
            .put("object", "list")
            .put("total", profiles.size)
            .put("logged_in", profiles.count { it.claudeLoggedIn })
            .put("active", profiles.count { it.claudeLoggedIn && it.enabled })
            .put("rotation_index", ServerState.rotationIndex.get())
            .put("data", accountArray(profiles))
    }

    private fun accountArray(profiles: List<Profile>): JSONArray {
        val accounts = JSONArray()
        for (profile in profiles) {
            val cooldown = ServerState.cooldownRemaining(profile.id)
            accounts.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("email", profile.email ?: JSONObject.NULL)
                    .put("claude_logged_in", profile.claudeLoggedIn)
                    .put("enabled", profile.enabled)
                    .put("state", when {
                        !profile.enabled -> "disabled"
                        !profile.claudeLoggedIn -> "logged_out"
                        cooldown > 0 -> "cooldown"
                        else -> "ready"
                    })
                    .put("cooldown_ms", cooldown)
                    .put("last_used_at", profile.lastUsedAt)
                    .put("last_url", profile.lastUrl ?: JSONObject.NULL),
            )
        }
        return accounts
    }

    private fun modelsJson(): JSONObject {
        val data = JSONArray()
        PromptBuilder.ALL_MODELS.forEach { model -> data.put(modelJson(model)) }
        return JSONObject().put("object", "list").put("data", data)
    }

    private fun modelJson(id: String): JSONObject = JSONObject()
        .put("id", id)
        .put("object", "model")
        .put("created", 0)
        .put("owned_by", "anthropic")

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val path = session.uri.trimEnd('/').ifBlank { "/" }
        if (path == "/" || path == "/health" || path == "/status") return true
        val authorization = session.headers["authorization"]?.trim().orEmpty()
        val token = if (authorization.startsWith("Bearer ", ignoreCase = true)) {
            authorization.substring(7).trim()
        } else {
            session.headers["x-api-key"]?.trim().orEmpty()
        }
        if (token.isBlank()) return false
        return java.security.MessageDigest.isEqual(
            token.toByteArray(StandardCharsets.UTF_8),
            apiKey.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun errorJson(message: String, type: String, code: String): JSONObject =
        JSONObject().put(
            "error",
            JSONObject()
                .put("message", message)
                .put("type", type)
                .put("code", code),
        )

    private fun json(status: Int, body: JSONObject): Response {
        val code: Response.IStatus = Response.Status.lookup(status) ?: object : Response.IStatus {
            override fun getDescription(): String = "$status ${if (status == 504) "Gateway Timeout" else "Bad Gateway"}"
            override fun getRequestStatus(): Int = status
        }
        return newFixedLengthResponse(code, "application/json; charset=utf-8", body.toString())
    }

    private fun withCors(response: Response): Response {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key")
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    companion object {
        private const val MAX_REQUEST_CHARS = 1_000_000
        private const val MAX_PROMPT_CHARS = 500_000
        private const val MAX_MESSAGES = 200
    }
}
