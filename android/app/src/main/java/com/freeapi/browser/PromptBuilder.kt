package com.freeapi.browser

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Claude's web endpoint takes one prompt string instead of an OpenAI message
 * array, so this mirrors the prompt shaping the original prototype used.
 */
object PromptBuilder {

    data class ModelTarget(val alias: String, val claudeModel: String, val effort: String)

    /**
     * Optional OpenAI request settings that need prompt-level instructions
     * because the Claude web endpoint accepts one prompt string only.
     */
    data class FormatOptions(
        val parallelToolCalls: Boolean = true,
        val toolChoice: String = "auto",
        val toolChoiceName: String? = null,
        val responseFormat: JSONObject? = null,
        val maxTokens: Int? = null,
        val stopSequences: List<String> = emptyList(),
    ) {
        val hasInstructions: Boolean
            get() = !parallelToolCalls || toolChoice != "auto" || responseFormat != null || maxTokens != null || stopSequences.isNotEmpty()
    }

    val BASE_MODELS = listOf("sonnet-5.5", "sonnet-5", "haiku-5.5")
    val EFFORT_LEVELS = listOf("low", "medium", "high", "extra", "max")
    val ALL_MODELS = BASE_MODELS.flatMap { base -> EFFORT_LEVELS.map { "$base-$it" } }

    private val CLAUDE_MODELS = mapOf(
        "sonnet-5.5" to "claude-sonnet-5-5",
        "sonnet-5" to "claude-sonnet-5",
        "haiku-5.5" to "claude-haiku-5-5",
    )

    fun resolveModel(model: String?): ModelTarget {
        val requested = model?.lowercase()?.trim().orEmpty().ifBlank { BASE_MODELS.first() }
        val suffixEffort = EFFORT_LEVELS.firstOrNull { requested.endsWith("-$it") }
        val base = when {
            requested in BASE_MODELS -> requested
            suffixEffort != null -> requested.removeSuffix("-$suffixEffort")
            else -> ""
        }
        val claudeModel = CLAUDE_MODELS[base]
            ?: throw ApiException(400, "Unknown model: $requested", "model_not_found")
        val effort = suffixEffort ?: "low"
        return ModelTarget("$base-$effort", claudeModel, effort)
    }

    fun format(messages: JSONArray, tools: JSONArray?, options: FormatOptions = FormatOptions()): String {
        if ((tools == null || tools.length() == 0) && messages.length() == 1 && !options.hasInstructions) {
            val onlyMessage = messages.optJSONObject(0)
            if (onlyMessage?.optString("role", "user").equals("user", ignoreCase = true)) {
                return contentText(onlyMessage.opt("content"))
            }
        }

        val systemParts = mutableListOf<String>()
        if (tools != null && tools.length() > 0) {
            if (options.toolChoiceName != null && (0 until tools.length()).none { index ->
                    tools.optJSONObject(index)?.optJSONObject("function")?.optString("name") == options.toolChoiceName
                }) {
                throw ApiException(400, "tool_choice names an unknown function.", "invalid_tool_choice")
            }
            systemParts.add(renderTools(tools, options))
        } else if (options.toolChoice == "required" || options.toolChoice == "function") {
            throw ApiException(400, "tool_choice requires at least one tool.", "invalid_tool_choice")
        }
        options.responseFormat?.let { format -> renderResponseFormat(format)?.let { systemParts.add(it) } }
        if (options.toolChoice == "none") {
            systemParts.add("Do not call any tools. Answer the user directly in plain text.")
        }
        options.maxTokens?.let { limit ->
            systemParts.add(
                "Your entire reply must use at most $limit tokens (roughly ${limit * 3} characters). " +
                    "Stop as soon as the answer is complete; do not add extra explanation.",
            )
        }
        if (options.stopSequences.isNotEmpty()) {
            systemParts.add(
                "Stop generating as soon as any of these exact stop sequences would be completed: " +
                    options.stopSequences.joinToString { JSONObject.quote(it) } + ". Do not include the stop sequence.",
            )
        }

        val callNames = HashMap<String, String>()
        val conversation = mutableListOf<String>()
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            val role = message.optString("role", "user").lowercase()
            val content = contentText(message.opt("content"))
            when (role) {
                "system", "developer" -> if (content.isNotBlank()) systemParts.add(content)
                "user" -> conversation.add("User: $content")
                "assistant" -> {
                    val toolCalls = message.optJSONArray("tool_calls")
                    val legacyCall = message.optJSONObject("function_call")
                    if (toolCalls != null && toolCalls.length() > 0) {
                        val rendered = (0 until toolCalls.length()).mapNotNull { callIndex ->
                            val call = toolCalls.optJSONObject(callIndex)
                            val id = call?.optString("id").orEmpty()
                            val name = call?.optJSONObject("function")?.optString("name").orEmpty()
                            if (id.isNotBlank() && name.isNotBlank()) callNames[id] = name
                            renderToolCall(call)
                        }.joinToString("\n")
                        conversation.add(
                            if (content.isBlank()) "Assistant:\n$rendered" else "Assistant: $content\n$rendered",
                        )
                    } else if (legacyCall != null) {
                        val name = legacyCall.optString("name")
                        val wrapped = JSONObject().put("function", legacyCall)
                        val rendered = renderToolCall(wrapped)
                        if (rendered != null) {
                            if (name.isNotBlank()) callNames[name] = name
                            conversation.add(
                                if (content.isBlank()) "Assistant:\n$rendered" else "Assistant: $content\n$rendered",
                            )
                        } else {
                            conversation.add("Assistant: $content")
                        }
                    } else {
                        conversation.add("Assistant: $content")
                    }
                }
                "tool", "function" -> {
                    // OpenAI allows tool results without a name, but Claude needs one.
                    val name = message.optString("name").ifBlank {
                        callNames[message.optString("tool_call_id")] ?: "tool"
                    }
                    conversation.add(
                        "<tool_response>\n<tool_name>$name</tool_name>\n<output>\n$content\n</output>\n</tool_response>",
                    )
                }
            }
        }

        val sections = mutableListOf<String>()
        if (systemParts.isNotEmpty()) sections.add(systemParts.joinToString("\n\n") + "\n\n")
        sections.addAll(conversation)
        return sections.joinToString("\n\n")
    }

    private fun contentText(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is JSONArray -> (0 until value.length()).mapNotNull { index ->
            when (val part = value.opt(index)) {
                is JSONObject -> when (part.optString("type")) {
                    "text", "input_text" -> part.optString("text")
                    "image_url", "input_image" -> "[Image attached]"
                    else -> part.optString("text").ifBlank { null }
                }
                is String -> part
                else -> null
            }
        }.joinToString("\n")
        else -> value.toString()
    }

    private fun renderTools(tools: JSONArray, options: FormatOptions): String {
        val lines = mutableListOf(
            "In this environment, you have access to a set of tools you can use to answer questions and execute tasks:\n<tools>",
        )
        for (index in 0 until tools.length()) {
            val function = tools.optJSONObject(index)?.optJSONObject("function") ?: continue
            val parameters = function.optJSONObject("parameters") ?: JSONObject()
            val required = parameters.optJSONArray("required") ?: JSONArray()
            val requiredNames = (0 until required.length()).map { required.optString(it) }.toSet()
            val properties = parameters.optJSONObject("properties") ?: JSONObject()

            lines.add("<tool_description>")
            lines.add("<tool_name>${xml(function.optString("name"))}</tool_name>")
            lines.add("<description>${xml(function.optString("description"))}</description>")
            lines.add("<parameters>")
            val keys = properties.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val info = properties.optJSONObject(name) ?: JSONObject()
                lines.add("<parameter>")
                lines.add("<name>${xml(name)}</name>")
                lines.add("<type>${xml(info.optString("type", "string"))}</type>")
                if (info.has("description")) lines.add("<description>${xml(info.optString("description"))}</description>")
                if (name in requiredNames) lines.add("<required>true</required>")
                lines.add("</parameter>")
            }
            lines.add("</parameters>")
            lines.add("</tool_description>")
        }
        lines.add("</tools>")
        when (options.toolChoice) {
            "function" -> options.toolChoiceName?.let { name ->
                lines.add("\nYou must call the tool `$name` on this turn and must not answer with plain text.")
            }
            "required" -> lines.add("\nYou must call at least one of the tools above on this turn.")
        }
        if (!options.parallelToolCalls) {
            lines.add("\nCall at most one tool in a single assistant turn.")
        }
        lines.add(
            "\nTo call a tool, respond with a tool_call block in this format:\n" +
                "<tool_call>\n<tool_name>\$TOOL_NAME</tool_name>\n<parameters>\n" +
                "<\$PARAM_NAME>\$PARAM_VALUE</\$PARAM_NAME>\n</parameters>\n</tool_call>\n" +
                "If you do not need to call any tool, answer directly without any <tool_call> tags.",
        )
        return lines.joinToString("\n")
    }

    private fun renderResponseFormat(format: JSONObject): String? = when (format.optString("type")) {
        "json_object" -> "Respond with a single valid JSON object and nothing else. Do not wrap it in markdown fences."
        "json_schema" -> {
            val schema = format.optJSONObject("json_schema")?.optJSONObject("schema")
                ?: throw ApiException(400, "json_schema response_format requires a schema object.", "invalid_response_format")
            "Respond with a single JSON value that matches this JSON schema and nothing else. " +
                "Do not wrap it in markdown fences.\n$schema"
        }
        else -> throw ApiException(400, "Unsupported response_format type.", "invalid_response_format")
    }

    private fun renderToolCall(call: JSONObject?): String? {
        val function = call?.optJSONObject("function") ?: return null
        val name = function.optString("name").ifBlank { return null }
        val rawArguments = function.opt("arguments")
        val arguments = when (rawArguments) {
            is JSONObject -> rawArguments
            is String -> runCatching { JSONObject(rawArguments) }.getOrNull()
            else -> null
        } ?: JSONObject()
        val params = mutableListOf<String>()
        val keys = arguments.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            params.add("<$key>${xml(arguments.opt(key).toString())}</$key>")
        }
        return "<tool_call>\n<tool_name>$name</tool_name>\n<parameters>\n${params.joinToString("\n")}\n</parameters>\n</tool_call>"
    }

    /** Removes tool_call blocks from the answer and returns them as OpenAI tool calls. */
    fun parseToolCalls(text: String): Pair<String, List<JSONObject>> {
        if (text.isBlank()) return text to emptyList()
        val calls = mutableListOf<JSONObject>()
        val pattern = Regex("<tool_call>\\s*(.*?)\\s*</tool_call>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val blocks = pattern.findAll(text).map { it.groupValues[1].trim() }.toList()
        var cleaned = pattern.replace(text, "").trim()

        for (block in blocks) {
            if (block.startsWith("{")) {
                runCatching {
                    val data = JSONObject(block)
                    val name = data.optString("name").ifBlank {
                        data.optString("tool").ifBlank { data.optString("tool_name") }
                    }
                    if (name.isNotBlank()) {
                        val args = data.opt("arguments") ?: data.opt("parameters") ?: JSONObject()
                        calls.add(toolCall(name, args))
                        return@runCatching
                    }
                }
            }
            val name = Regex("<tool_name>\\s*(.*?)\\s*</tool_name>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                .find(block)?.groupValues?.get(1)?.trim().orEmpty()
            if (name.isBlank()) continue
            val params = JSONObject()
            val paramBlock = Regex("<parameters>\\s*(.*?)\\s*</parameters>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                .find(block)?.groupValues?.get(1).orEmpty()
            Regex("<([a-zA-Z0-9_-]+)>\\s*(.*?)\\s*</\\1>", setOf(RegexOption.DOT_MATCHES_ALL))
                .findAll(paramBlock)
                .forEach { match ->
                    val key = match.groupValues[1]
                    val raw = unescapeXml(match.groupValues[2].trim())
                    params.put(key, parseValue(raw))
                }
            calls.add(toolCall(name, params))
        }

        if (calls.isEmpty()) {
            val markdown = Regex("```(?:tool_call|json:tool_call)\\s*(.*?)\\s*```", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            val blocksMd = markdown.findAll(text).map { it.groupValues[1].trim() }.toList()
            if (blocksMd.isNotEmpty()) {
                cleaned = markdown.replace(text, "").trim()
                for (block in blocksMd) {
                    runCatching {
                        val data = JSONObject(block)
                        val name = data.optString("name").ifBlank { data.optString("tool") }
                        if (name.isNotBlank()) {
                            calls.add(toolCall(name, data.opt("arguments") ?: data.opt("parameters") ?: JSONObject()))
                        }
                    }
                }
            }
        }

        return cleaned to calls
    }

    private fun toolCall(name: String, arguments: Any): JSONObject {
        val args = when (arguments) {
            is String -> runCatching { JSONTokener(arguments).nextValue() }.getOrDefault(arguments)
            else -> arguments
        }
        val argsText = if (args is JSONObject || args is JSONArray) args.toString() else "\"${args.toString().replace("\"", "\\\"")}\""
        return JSONObject()
            .put("id", "call_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}")
            .put("type", "function")
            .put(
                "function",
                JSONObject().put("name", name).put("arguments", argsText),
            )
    }

    private fun parseValue(raw: String): Any {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return raw
        val looksJson = when (trimmed.first()) {
            '{', '[', '"', '-' -> true
            else -> trimmed.first().isDigit() ||
                trimmed == "true" || trimmed == "false" || trimmed == "null"
        }
        if (!looksJson) return raw
        return runCatching {
            val tokener = JSONTokener(trimmed)
            val value = tokener.nextValue()
            // Only keep the parsed value when the whole parameter was valid JSON.
            // Otherwise a value like "total = 0\nfor ..." would be cut to "total".
            if (tokener.nextClean() != 0.toChar()) raw else value
        }.getOrElse { raw }
    }

    private fun unescapeXml(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&amp;", "&")

    private fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
