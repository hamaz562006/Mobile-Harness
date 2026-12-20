// [FORK-OWNED: fallback-gateway]
package com.jarves.mh.runtime

import com.jarves.mh.model.FreeModelCatalog
import com.jarves.mh.model.ProviderKind

import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.ProviderProtocol
import com.jarves.mh.model.parseCustomProviderHeaders
import com.jarves.mh.model.providerProtocolForAgent
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Small loopback-only Anthropic-to-OpenAI compatibility bridge for Claude Code.
 *
 * When [fallbackEnabled] and [fallbackChain] are set, upstream quota/rate-limit/5xx
 * errors walk the backup models in order (with retries for temporary failures).
 */
internal class LocalFormatGateway(
    private val profile: ProviderProfile,
    private val apiKey: String,
    private val fallbackEnabled: Boolean = false,
    private val fallbackRetries: Int = 3,
    private val fallbackChain: List<FallbackUpstream> = emptyList(),
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val url: String = "http://127.0.0.1:${server.localPort}"
    // [FORK-START: fork-gateway-responses]
    private val isResponsesApi: Boolean =
        providerProtocolForAgent(profile, AgentKind.CLAUDE_CODE) == ProviderProtocol.OPENAI_RESPONSES
    // [FORK-END: fork-gateway-responses]

    fun start(): LocalFormatGateway = apply {
        Thread({ acceptLoop() }, "mh-format-gateway").apply { isDaemon = true; start() }
    }

    private fun acceptLoop() {
        while (running.get()) {
            runCatching { server.accept() }.getOrNull()?.let { socket ->
                runCatching { socket.soTimeout = SOCKET_TIMEOUT_MS }
                Thread({ socket.use(::handle) }, "mh-format-request").apply { isDaemon = true; start() }
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val split = line.indexOf(':')
            if (split > 0) headers[line.substring(0, split).lowercase()] = line.substring(split + 1).trim()
        }
        val output = BufferedOutputStream(socket.getOutputStream())
        if (!isAuthorized(headers)) {
            writeJson(output, 401, errorJson("authentication_error", "Missing or invalid credentials"))
            return
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 0..MAX_REQUEST_BYTES) {
            writeJson(output, 413, errorJson("invalid_request_error", "Request body is too large"))
            return
        }
        val bodyBytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bodyBytes, offset, length - offset)
            if (count < 0) break
            offset += count
        }
        val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
        if (path.endsWith("/count_tokens")) {
            val approximate = bodyBytes.decodeToString().length / 4 + 1
            writeJson(output, 200, JSONObject().put("input_tokens", approximate).toString())
            return
        }
        val bodyText = bodyBytes.decodeToString()
        when {
            path.endsWith("/messages") -> runCatching {
                val anthropic = JSONObject(bodyText)
                // [FORK-START: fork-gateway-responses]
                val chatPayload = toOpenAi(anthropic)
                val responsesPayload = if (isResponsesApi) toOpenAiResponses(anthropic) else null
                val (statusCode, responseBody, usedResponses) = callProvider(
                    chatBody = chatPayload,
                    responsesBody = responsesPayload,
                )
                val upstream = statusCode to responseBody
                if (upstream.first !in 200..299) {
                    Log.w(TAG, "Provider returned HTTP ${upstream.first}: ${providerError(upstream.second)}")
                    writeJson(output, upstream.first, errorJson("api_error", providerError(upstream.second)))
                } else {
                    // [FORK-START: fork-gateway-deep-parse]
                    val rawBody = upstream.second.trim()
                    val parsedJson = if (rawBody.startsWith("{")) {
                        JSONObject(rawBody)
                    } else if (rawBody.contains("data:")) {
                        assembleSseToJson(rawBody)
                    } else {
                        JSONObject()
                    }
                    val unwrapped = parsedJson.optJSONObject("data")?.takeIf {
                        it.has("choices") || it.has("output") || it.has("content")
                    } ?: parsedJson
                    val embeddedError = extractEmbeddedError(unwrapped)
                    if (embeddedError != null && !unwrapped.has("choices") && !unwrapped.has("output")) {
                        Log.w(TAG, "Upstream returned HTTP ${upstream.first} with error body: $embeddedError")
                        val apiLabel = if (isResponsesApi) "Responses" else "Chat Completions"
                        writeJson(output, 502, errorJson("api_error", "$embeddedError [api=$apiLabel, model=${profile.model}]"))
                    } else {
                        val model = anthropic.optString("model", profile.model)
                        val translated = when {
                            usedResponses && unwrapped.has("output") -> fromOpenAiResponses(unwrapped, model)
                            !usedResponses && unwrapped.has("choices") -> fromOpenAi(unwrapped, model)
                            unwrapped.has("output") || unwrapped.has("output_text") -> fromOpenAiResponses(unwrapped, model)
                            unwrapped.has("choices") -> fromOpenAi(unwrapped, model)
                            unwrapped.optJSONArray("content") != null -> fromAnthropicPassthrough(unwrapped, model)
                            else -> if (usedResponses) fromOpenAiResponses(unwrapped, model) else fromOpenAi(unwrapped, model)
                        }
                        if (translated.optJSONArray("content")?.length() == 0) {
                            val apiLabel = if (isResponsesApi) "Responses" else "Chat Completions"
                            val finishReason = unwrapped.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason").orEmpty()
                            val keys = unwrapped.keys().asSequence().toList().joinToString(",")
                            val snippet = rawBody.replace(Regex("\\s+"), " ").take(260)
                            val detail = buildString {
                                append("Provider returned an empty $apiLabel response for model ${profile.model}")
                                if (finishReason.isNotBlank()) append(" [finish_reason=$finishReason]")
                                if (keys.isNotBlank()) append(" [keys=$keys]")
                                if (snippet.isNotBlank()) append(" [body=$snippet]")
                            }
                            Log.w(TAG, detail)
                            writeJson(output, 502, errorJson("api_error", detail))
                        } else if (anthropic.optBoolean("stream", false)) {
                            writeStream(output, translated)
                        } else {
                            writeJson(output, 200, translated.toString())
                        }
                    }
                    // [FORK-END: fork-gateway-deep-parse]
                }
                // [FORK-END: fork-gateway-responses]
            }.onFailure { error ->
                writeJson(output, 502, errorJson("api_error", error.message ?: "Provider request failed"))
            }
            path.endsWith("/chat/completions") || path.endsWith("/completions") -> runCatching {
                // OpenAI-compatible clients (e.g. DeepSeek Harness free models) speak
                // chat/completions directly; still walk the shared Fallbacks chain.
                val openAi = JSONObject(bodyText)
                val (sc, sb, _) = callProvider(chatBody = openAi, responsesBody = null)
                val upstream = sc to sb
                if (upstream.first !in 200..299) {
                    Log.w(TAG, "Provider returned HTTP ${upstream.first}: ${providerError(upstream.second)}")
                    writeJson(output, upstream.first, errorJson("api_error", providerError(upstream.second)))
                } else {
                    writeJson(output, 200, upstream.second)
                }
            }.onFailure { error ->
                writeJson(output, 502, errorJson("api_error", error.message ?: "Provider request failed"))
            }
            else -> writeJson(output, 404, errorJson("not_found", "Unsupported gateway endpoint"))
        }
    }

    private fun toOpenAi(source: JSONObject): JSONObject {
        val target = JSONObject()
            .put("model", normalizeModel(profile.model))
            .put("stream", false)
            .put("max_tokens", source.optInt("max_tokens", 4096))
        if (source.has("temperature")) target.put("temperature", source.get("temperature"))
        val messages = JSONArray()
        // [FORK-START: fork-response-language]
        val langDirective = persianDirectiveIfNeeded(source)
        val baseSystemChat = source.opt("system")?.let { system ->
            when (system) {
                is JSONArray -> contentText(system)
                else -> system.toString()
            }
        }.orEmpty()
        val finalSystemChat = listOf(baseSystemChat.trim(), langDirective).filter { it.isNotBlank() }.joinToString("\n\n")
        if (finalSystemChat.isNotBlank()) {
            messages.put(JSONObject().put("role", "system").put("content", finalSystemChat))
        }
        // [FORK-END: fork-response-language]
        val sourceMessages = source.optJSONArray("messages") ?: JSONArray()
        for (index in 0 until sourceMessages.length()) {
            val message = sourceMessages.getJSONObject(index)
            val role = message.optString("role")
            val content = message.opt("content")
            if (content !is JSONArray) {
                messages.put(JSONObject().put("role", role).put("content", content ?: ""))
                continue
            }
            val text = contentText(content)
            val toolCalls = JSONArray()
            val toolResults = mutableListOf<JSONObject>()
            for (partIndex in 0 until content.length()) {
                val part = content.optJSONObject(partIndex) ?: continue
                when (part.optString("type")) {
                    "tool_use" -> toolCalls.put(
                        JSONObject().put("id", part.optString("id"))
                            .put("type", "function")
                            .put("function", JSONObject().put("name", part.optString("name")).put("arguments", part.optJSONObject("input")?.toString() ?: "{}")),
                    )
                    "tool_result" -> toolResults += JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", part.optString("tool_use_id"))
                        .put("content", clipToolOutput(valueText(part.opt("content"))))
                }
            }
            if (text.isNotBlank() || toolCalls.length() > 0) {
                val converted = JSONObject().put("role", role).put("content", text.ifBlank { JSONObject.NULL })
                if (toolCalls.length() > 0) converted.put("tool_calls", toolCalls)
                messages.put(converted)
            }
            toolResults.forEach(messages::put)
        }
        target.put("messages", compactMessagesForContext(messages, MAX_GATEWAY_CONTEXT_CHARS))
        source.optJSONArray("tools")?.let { tools ->
            val converted = JSONArray()
            for (index in 0 until tools.length()) {
                val tool = tools.getJSONObject(index)
                converted.put(JSONObject().put("type", "function").put("function", JSONObject()
                    .put("name", tool.optString("name"))
                    .put("description", tool.optString("description"))
                    .put("parameters", tool.optJSONObject("input_schema") ?: JSONObject().put("type", "object"))))
            }
            target.put("tools", converted).put("tool_choice", "auto")
        }
        return target
    }

    private fun fromOpenAi(source: JSONObject, model: String): JSONObject {
        val choice = source.optJSONArray("choices")?.optJSONObject(0) ?: JSONObject()
        val message = choice.optJSONObject("message")
            ?: choice.optJSONObject("delta")
            ?: JSONObject()
        val content = JSONArray()
        // [FORK-START: fork-null-text-guard]
        val rawContent = when (val c = message.opt("content")) {
            null, JSONObject.NULL -> ""
            is JSONArray -> contentText(c)
            else -> c.toString().takeUnless { it == "null" }.orEmpty()
        }.ifBlank {
            choice.optString("text").takeUnless { it.isBlank() || it == "null" }.orEmpty()
        }.ifBlank {
            message.optString("refusal").takeUnless { it.isBlank() || it == "null" }.orEmpty()
        }
        val calls = JSONArray()
        message.optJSONArray("tool_calls")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(calls::put)
        }
        if (calls.length() == 0) {
            message.optJSONObject("function_call")?.let { fn ->
                calls.put(JSONObject().put("id", "tool_${UUID.randomUUID()}").put("function", fn))
            }
        }
        val reasoningFallback = if (rawContent.isBlank() && calls.length() == 0) {
            extractReasoningText(message)
        } else ""
        val text = rawContent.ifBlank { reasoningFallback }
        if (text.isNotBlank()) {
            content.put(JSONObject().put("type", "text").put("text", text))
        }
        // [FORK-END: fork-null-text-guard]
        for (index in 0 until calls.length()) {
            val call = calls.getJSONObject(index)
            val function = call.optJSONObject("function") ?: JSONObject()
            val arguments = runCatching { JSONObject(function.optString("arguments", "{}")) }.getOrDefault(JSONObject())
            content.put(JSONObject().put("type", "tool_use")
                .put("id", call.optString("id").ifBlank { "tool_${UUID.randomUUID()}" })
                .put("name", function.optString("name"))
                .put("input", arguments))
        }
        val usage = source.optJSONObject("usage") ?: JSONObject()
        return JSONObject().put("id", source.optString("id").ifBlank { "msg_${UUID.randomUUID()}" })
            .put("type", "message").put("role", "assistant").put("model", model)
            .put("content", content).put("stop_reason", if (calls.length() > 0) "tool_use" else "end_turn")
            .put("stop_sequence", JSONObject.NULL)
            .put("usage", JSONObject().put("input_tokens", usage.optInt("prompt_tokens")).put("output_tokens", usage.optInt("completion_tokens")))
    }

    // [FORK-START: fork-gateway-deep-parse]
    private fun extractReasoningText(message: JSONObject): String {
        for (key in listOf("reasoning_content", "reasoning", "thinking")) {
            val value = message.opt(key)
            val extracted = when (value) {
                is String -> value.takeUnless { it.isBlank() || it == "null" }
                is JSONArray -> contentText(value).takeIf { it.isNotBlank() }
                else -> null
            }
            if (!extracted.isNullOrBlank()) return extracted
        }
        message.optJSONArray("reasoning_details")?.let { details ->
            val buf = StringBuilder()
            for (i in 0 until details.length()) {
                val item = details.optJSONObject(i) ?: continue
                val t = item.optString("text").takeUnless { it.isBlank() || it == "null" }
                    ?: item.optString("summary").takeUnless { it.isBlank() || it == "null" }
                if (!t.isNullOrBlank()) buf.append(t)
            }
            if (buf.isNotEmpty()) return buf.toString()
        }
        return ""
    }

    private fun extractEmbeddedError(json: JSONObject): String? {
        val err = json.opt("error")
        if (err is JSONObject) {
            val msg = err.optString("message").takeUnless { it.isBlank() || it == "null" }
                ?: err.optString("type").takeUnless { it.isBlank() || it == "null" }
                ?: err.toString().take(300)
            return msg
        } else if (err is String && err.isNotBlank() && err != "null") {
            return err
        }
        val code = json.optInt("code", 0)
        if (code >= 400) {
            return json.optString("msg").ifBlank { json.optString("message").ifBlank { "Upstream error code $code" } }
        }
        return null
    }

    private fun fromAnthropicPassthrough(source: JSONObject, model: String): JSONObject {
        val content = JSONArray()
        var hasToolUse = false
        val arr = source.optJSONArray("content") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val t = item.optString("text").takeUnless { it.isBlank() || it == "null" }
                    if (t != null) content.put(JSONObject().put("type", "text").put("text", t))
                }
                "tool_use" -> {
                    hasToolUse = true
                    content.put(item)
                }
            }
        }
        return buildAnthropicMessage(source, model, content, hasToolUse)
    }

    private fun assembleSseToJson(sseBody: String): JSONObject {
        val textBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val streamedFunctionCalls = linkedMapOf<String, JSONObject>()
        val streamedCallArgs = linkedMapOf<String, StringBuilder>()
        val chatToolCalls = linkedMapOf<Int, JSONObject>()
        val chatToolArgs = linkedMapOf<Int, StringBuilder>()
        var completedResponse: JSONObject? = null
        var errorMessage: String? = null
        for (rawLine in sseBody.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isBlank() || data == "[DONE]") continue
            val chunk = runCatching { JSONObject(data) }.getOrNull() ?: continue
            val type = chunk.optString("type")
            when {
                type == "response.output_text.delta" -> {
                    chunk.optString("delta").takeIf { it.isNotEmpty() && it != "null" }?.let(textBuf::append)
                }
                type.startsWith("response.reasoning") && type.endsWith(".delta") -> {
                    chunk.optString("delta").takeIf { it.isNotEmpty() && it != "null" }?.let(reasoningBuf::append)
                }
                type == "response.output_item.added" || type == "response.output_item.done" -> {
                    val item = chunk.optJSONObject("item")
                    if (item != null && item.optString("type") == "function_call") {
                        val key = item.optString("id").ifBlank { item.optString("call_id").ifBlank { "idx_${chunk.optInt("output_index", streamedFunctionCalls.size)}" } }
                        streamedFunctionCalls[key] = JSONObject(item.toString())
                    }
                }
                type == "response.function_call_arguments.delta" -> {
                    val key = chunk.optString("item_id").ifBlank { "idx_${chunk.optInt("output_index", 0)}" }
                    val buf = streamedCallArgs.getOrPut(key) { StringBuilder() }
                    chunk.optString("delta").takeIf { it != "null" }?.let(buf::append)
                }
                type == "response.function_call_arguments.done" -> {
                    val key = chunk.optString("item_id").ifBlank { "idx_${chunk.optInt("output_index", 0)}" }
                    val fullArgs = chunk.optString("arguments")
                    if (fullArgs.isNotBlank() && fullArgs != "null") {
                        streamedCallArgs[key] = StringBuilder(fullArgs)
                    }
                }
                type == "response.completed" -> {
                    completedResponse = chunk.optJSONObject("response")
                }
                type == "response.failed" || type == "response.error" || type == "error" -> {
                    val r = chunk.optJSONObject("response")
                    val e = r?.optJSONObject("error") ?: chunk.optJSONObject("error")
                    errorMessage = e?.optString("message")?.takeIf { it.isNotBlank() && it != "null" }
                        ?: chunk.optString("message").takeIf { it.isNotBlank() && it != "null" }
                        ?: data.take(240)
                }
                else -> {
                    val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
                    val delta = choice?.optJSONObject("delta") ?: choice?.optJSONObject("message")
                    if (delta != null) {
                        when (val c = delta.opt("content")) {
                            is String -> if (c != "null") textBuf.append(c)
                            is JSONArray -> textBuf.append(contentText(c))
                        }
                        val r = extractReasoningText(delta)
                        if (r.isNotBlank()) reasoningBuf.append(r)
                        delta.optJSONArray("tool_calls")?.let { callsArr ->
                            for (ci in 0 until callsArr.length()) {
                                val tc = callsArr.optJSONObject(ci) ?: continue
                                val idx = tc.optInt("index", ci)
                                val entry = chatToolCalls.getOrPut(idx) {
                                    JSONObject()
                                        .put("id", tc.optString("id").ifBlank { "tool_${UUID.randomUUID()}" })
                                        .put("type", "function")
                                        .put("function", JSONObject().put("name", "").put("arguments", ""))
                                }
                                tc.optString("id").takeIf { it.isNotBlank() }?.let { entry.put("id", it) }
                                tc.optJSONObject("function")?.let { fn ->
                                    val targetFn = entry.getJSONObject("function")
                                    fn.optString("name").takeIf { it.isNotBlank() }?.let { targetFn.put("name", it) }
                                    fn.optString("arguments").takeIf { it.isNotEmpty() && it != "null" }?.let {
                                        chatToolArgs.getOrPut(idx) { StringBuilder() }.append(it)
                                    }
                                }
                            }
                        }
                    } else if (type.isEmpty()) {
                        extractEmbeddedError(chunk)?.let { errorMessage = it }
                    }
                }
            }
        }
        if (errorMessage != null && textBuf.isEmpty() && streamedFunctionCalls.isEmpty() && chatToolCalls.isEmpty() && completedResponse == null) {
            return JSONObject().put("error", JSONObject().put("message", errorMessage))
        }
        // ALWAYS prefer completedResponse (it carries ALL function_call/tool_use items + text + usage!).
        // Previously checking `textBuf.isEmpty()` discarded every tool call whenever the model wrote a preamble sentence!
        if (completedResponse != null) {
            if (textBuf.isNotEmpty() && completedResponse.optString("output_text").isBlank()) {
                val outArr = completedResponse.optJSONArray("output") ?: JSONArray()
                val hasMsgText = (0 until outArr.length()).any { i ->
                    val item = outArr.optJSONObject(i)
                    item?.optString("type") == "message" &&
                        (item.optJSONArray("content")?.let { parts ->
                            (0 until parts.length()).any { j ->
                                val p = parts.optJSONObject(j)
                                p?.optString("type") in setOf("output_text", "text") && !p?.optString("text").isNullOrBlank()
                            }
                        } == true)
                }
                if (!hasMsgText) {
                    completedResponse.put("output_text", textBuf.toString())
                }
            }
            return completedResponse
        }
        // Fallback when upstream streamed Responses API items without a final response.completed event.
        if (streamedFunctionCalls.isNotEmpty()) {
            val outputArr = JSONArray()
            if (textBuf.isNotEmpty()) {
                outputArr.put(
                    JSONObject().put("type", "message").put("role", "assistant").put(
                        "content",
                        JSONArray().put(JSONObject().put("type", "output_text").put("text", textBuf.toString())),
                    ),
                )
            }
            for ((key, call) in streamedFunctionCalls) {
                streamedCallArgs[key]?.toString()?.takeIf { it.isNotBlank() }?.let { call.put("arguments", it) }
                outputArr.put(call)
            }
            return JSONObject().put("output", outputArr)
        }
        // Fallback for Chat Completions streamed responses (preserving tool_calls!).
        val message = JSONObject().put("role", "assistant")
        val combined = textBuf.toString().ifBlank { if (chatToolCalls.isEmpty()) reasoningBuf.toString() else "" }
        message.put("content", combined)
        if (chatToolCalls.isNotEmpty()) {
            val assembledCalls = JSONArray()
            chatToolCalls.keys.sorted().forEach { idx ->
                val call = chatToolCalls.getValue(idx)
                chatToolArgs[idx]?.toString()?.takeIf { it.isNotBlank() }?.let {
                    call.getJSONObject("function").put("arguments", it)
                }
                assembledCalls.put(call)
            }
            message.put("tool_calls", assembledCalls)
        }
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
    }
    // [FORK-END: fork-gateway-deep-parse]

    // [FORK-START: fork-gateway-responses]
    private fun toOpenAiResponses(source: JSONObject): JSONObject {
        val requestedMax = source.optInt("max_tokens", 4096).coerceAtLeast(256)
        // Reasoning models (GPT-5/6 family) reject temperature; match FreeLLMRouter and omit it.
        val target = JSONObject()
            .put("model", normalizeModel(profile.model))
            .put("stream", true)
            .put("max_output_tokens", requestedMax)
        // [FORK-START: fork-response-language]
        val langDirectiveResp = persianDirectiveIfNeeded(source)
        val baseSystemResp = source.opt("system")?.let { system ->
            when (system) {
                is JSONArray -> contentText(system)
                else -> system.toString()
            }
        }.orEmpty()
        val finalSystemResp = listOf(baseSystemResp.trim(), langDirectiveResp).filter { it.isNotBlank() }.joinToString("\n\n")
        if (finalSystemResp.isNotBlank()) {
            target.put("instructions", finalSystemResp)
        }
        // [FORK-END: fork-response-language]
        val input = JSONArray()
        val sourceMessages = source.optJSONArray("messages") ?: JSONArray()
        for (index in 0 until sourceMessages.length()) {
            val message = sourceMessages.getJSONObject(index)
            val role = message.optString("role")
            val content = message.opt("content")
            if (content !is JSONArray) {
                val text = content?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty()
                if (text.isNotBlank()) {
                    val partType = if (role == "assistant") "output_text" else "input_text"
                    input.put(
                        JSONObject().put("role", role).put(
                            "content",
                            JSONArray().put(JSONObject().put("type", partType).put("text", text)),
                        ),
                    )
                }
                continue
            }
            val textParts = JSONArray()
            val partType = if (role == "assistant") "output_text" else "input_text"
            val extraItems = mutableListOf<JSONObject>()
            for (partIndex in 0 until content.length()) {
                val part = content.optJSONObject(partIndex) ?: continue
                when (part.optString("type")) {
                    "text" -> {
                        val t = if (part.isNull("text")) "" else part.optString("text").takeUnless { it == "null" }.orEmpty()
                        if (t.isNotBlank()) textParts.put(JSONObject().put("type", partType).put("text", t))
                    }
                    "tool_use" -> extraItems += JSONObject()
                        .put("type", "function_call")
                        .put("call_id", part.optString("id"))
                        .put("name", part.optString("name"))
                        .put("arguments", part.optJSONObject("input")?.toString() ?: "{}")
                    "tool_result" -> extraItems += JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", part.optString("tool_use_id"))
                        .put("output", clipToolOutput(valueText(part.opt("content"))))
                }
            }
            if (textParts.length() > 0) {
                input.put(JSONObject().put("role", role).put("content", textParts))
            }
            extraItems.forEach(input::put)
        }
        target.put("input", compactMessagesForContext(input, MAX_GATEWAY_CONTEXT_CHARS))
        source.optJSONArray("tools")?.let { tools ->
            val converted = JSONArray()
            for (index in 0 until tools.length()) {
                val tool = tools.getJSONObject(index)
                converted.put(
                    JSONObject()
                        .put("type", "function")
                        .put("name", tool.optString("name"))
                        .put("description", tool.optString("description"))
                        .put("parameters", tool.optJSONObject("input_schema") ?: JSONObject().put("type", "object")),
                )
            }
            target.put("tools", converted).put("tool_choice", "auto")
        }
        return target
    }

    private fun fromOpenAiResponses(source: JSONObject, model: String): JSONObject {
        val content = JSONArray()
        var hasToolUse = false
        val output = source.optJSONArray("output") ?: JSONArray()
        val textBuffer = StringBuilder()
        val reasoningBuffer = StringBuilder()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            when (item.optString("type")) {
                "message" -> {
                    val parts = item.optJSONArray("content") ?: continue
                    for (j in 0 until parts.length()) {
                        val part = parts.optJSONObject(j) ?: continue
                        when (part.optString("type")) {
                            "output_text", "text" -> {
                                val t = part.optString("text").takeUnless { it == "null" }.orEmpty()
                                if (t.isNotBlank()) textBuffer.append(t)
                            }
                        }
                    }
                }
                "function_call" -> {
                    hasToolUse = true
                    val arguments = runCatching { JSONObject(item.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                    content.put(
                        JSONObject().put("type", "tool_use")
                            .put("id", item.optString("call_id").ifBlank { item.optString("id").ifBlank { "tool_${UUID.randomUUID()}" } })
                            .put("name", item.optString("name"))
                            .put("input", arguments),
                    )
                }
                "reasoning" -> {
                    val summary = item.optJSONArray("summary") ?: continue
                    for (j in 0 until summary.length()) {
                        val s = summary.optJSONObject(j) ?: continue
                        val t = s.optString("text").takeUnless { it == "null" }.orEmpty()
                        if (t.isNotBlank()) reasoningBuffer.append(t)
                    }
                }
            }
        }
        if (textBuffer.isEmpty()) {
            source.optString("output_text").takeUnless { it.isBlank() || it == "null" }?.let(textBuffer::append)
        }
        val finalText = textBuffer.toString().ifBlank { if (!hasToolUse) reasoningBuffer.toString() else "" }
        if (finalText.isNotBlank()) {
            val withText = JSONArray().put(JSONObject().put("type", "text").put("text", finalText))
            for (i in 0 until content.length()) withText.put(content.getJSONObject(i))
            return buildAnthropicMessage(source, model, withText, hasToolUse)
        }
        return buildAnthropicMessage(source, model, content, hasToolUse)
    }

    private fun buildAnthropicMessage(source: JSONObject, model: String, content: JSONArray, hasToolUse: Boolean): JSONObject {
        val usage = source.optJSONObject("usage") ?: JSONObject()
        return JSONObject().put("id", source.optString("id").ifBlank { "msg_${UUID.randomUUID()}" })
            .put("type", "message").put("role", "assistant").put("model", model)
            .put("content", content).put("stop_reason", if (hasToolUse) "tool_use" else "end_turn")
            .put("stop_sequence", JSONObject.NULL)
            .put(
                "usage",
                JSONObject()
                    .put("input_tokens", usage.optInt("input_tokens", usage.optInt("prompt_tokens")))
                    .put("output_tokens", usage.optInt("output_tokens", usage.optInt("completion_tokens"))),
            )
    }
    // [FORK-END: fork-gateway-responses]

    private fun callProvider(chatBody: JSONObject, responsesBody: JSONObject? = null): Triple<Int, String, Boolean> {
        val resolvedBase = when (profile.kind) {
            ProviderKind.FREE_MODELS -> FreeModelCatalog.baseUrlFor(profile.model)
            else -> profile.resolvedBaseUrl.ifBlank { profile.baseUrl }
        }.trimEnd('/')
        val upstreamKey = when (profile.kind) {
            ProviderKind.FREE_MODELS -> "keyless"
            else -> apiKey
        }
        val primary = FallbackUpstream(
            baseUrl = resolvedBase,
            model = profile.model.ifBlank {
                if (profile.kind == ProviderKind.FREE_MODELS) FreeModelCatalog.DEFAULT_ID else profile.model
            },
            apiKey = upstreamKey,
            label = profile.model,
        )
        val chain = buildList {
            add(primary)
            if (fallbackEnabled) {
                fallbackChain.forEach { candidate ->
                    if (candidate.baseUrl.isNotBlank() && candidate.model.isNotBlank() &&
                        (candidate.baseUrl != primary.baseUrl || candidate.model != primary.model)
                    ) {
                        add(candidate)
                    }
                }
            }
        }
        var last: Triple<Int, String, Boolean> = Triple(502, errorJson("api_error", "No upstream attempted"), false)
        for ((index, upstream) in chain.withIndex()) {
            val useResponses = responsesBody != null && index == 0
            val activeTemplate = if (useResponses) responsesBody!! else chatBody
            val attempts = if (fallbackEnabled) (fallbackRetries + 1).coerceIn(1, 6) else 1
            var attempt = 0
            while (attempt < attempts) {
                attempt++
                val requestBody = JSONObject(activeTemplate.toString()).put("model", normalizeModel(upstream.model))
                val resp = callUpstreamOnce(upstream, requestBody, useResponses = useResponses, isPrimary = index == 0)
                val code = resp.first
                val bodyStr = resp.second
                last = Triple(code, bodyStr, useResponses)
                if (code in 200..299) {
                    val trimmed = bodyStr.trim()
                    val embeddedErr = if (trimmed.startsWith("{")) {
                        runCatching {
                            val obj = JSONObject(trimmed)
                            if (!obj.has("choices") && !obj.has("output")) extractEmbeddedError(obj) else null
                        }.getOrNull()
                    } else null
                    if (embeddedErr == null) {
                        if (index > 0) {
                            Log.i(TAG, "Fallback succeeded with ${upstream.label} after primary failure")
                        }
                        return last
                    }
                    Log.w(TAG, "Upstream ${upstream.label} returned HTTP $code with embedded error: $embeddedErr")
                    val quota = isQuotaExhausted(code, embeddedErr)
                    val temporary = isTemporaryFailure(code, embeddedErr)
                    if (quota || !fallbackEnabled) break
                    if (!temporary) break
                    continue
                }
                val quota = isQuotaExhausted(code, bodyStr)
                val temporary = isTemporaryFailure(code, bodyStr)
                Log.w(TAG, "Upstream ${upstream.label} failed code=$code attempt=$attempt/$attempts quota=$quota temp=$temporary")
                if (quota) break // switch immediately to next model
                if (!temporary) break // non-retryable
                // temporary: retry same upstream before switching
            }
        }
        return last
    }

    private fun callUpstreamOnce(upstream: FallbackUpstream, body: JSONObject, useResponses: Boolean = false, isPrimary: Boolean = true): Pair<Int, String> {
        // [FORK-START: fork-gateway-responses]
        var base = upstream.baseUrl.trim().trimEnd('/')
        base = base
            .removeSuffix("/chat/completions")
            .removeSuffix("/responses")
            .removeSuffix("/messages")
            .removeSuffix("/models")
            .trimEnd('/')
        if (base.isNotEmpty() && !base.startsWith("http://") && !base.startsWith("https://")) {
            base = "https://$base"
        }
        if (base.equals("https://inference.freepi.ai", ignoreCase = true)) {
            base = "https://inference.freepi.ai/v1"
        }
        val endpoint = if (useResponses) "$base/responses" else "$base/chat/completions"
        // [FORK-END: fork-gateway-responses]
        if (!com.jarves.mh.network.LocalNetwork.isPlainHttpAllowed(endpoint)) {
            return 400 to errorJson("invalid_request_error", "Plain http:// is only allowed for local network addresses")
        }
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 20_000
            connection.readTimeout = 180_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("User-Agent", "1code-harness/1.0")
            if (useResponses) {
                connection.setRequestProperty("Accept", "text/event-stream")
            }
            val key = upstream.apiKey.trim()
            if (key.isNotBlank() &&
                !key.equals("keyless", ignoreCase = true) &&
                !key.equals("no-key-required", ignoreCase = true)
            ) {
                connection.setRequestProperty("Authorization", "Bearer $key")
            }
            // [FORK-START: fork-gateway-responses]
            if (isPrimary && profile.kind == ProviderKind.CUSTOM && profile.customHeaders.isNotBlank()) {
                parseCustomProviderHeaders(profile.customHeaders)?.forEach { (name, value) ->
                    connection.setRequestProperty(name, value)
                }
            }
            // [FORK-END: fork-gateway-responses]
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            connection.disconnect()
        }
    }

    private fun isQuotaExhausted(code: Int, body: String): Boolean {
        if (code == 402 || code == 429) return true
        val lower = body.lowercase()
        return listOf(
            "quota", "insufficient", "billing", "credit", "balance",
            "limit exceeded", "rate limit", "too many requests", "exhausted",
            "subscription", "model is not supported", "no quota", "out of credits",
        ).any { it in lower }
    }

    private fun isTemporaryFailure(code: Int, body: String): Boolean {
        if (code in setOf(408, 425, 429, 500, 502, 503, 504, 529)) return true
        val lower = body.lowercase()
        return listOf("timeout", "temporarily", "overloaded", "try again", "unavailable", "capacity")
            .any { it in lower }
    }


    private fun writeStream(output: BufferedOutputStream, message: JSONObject) {
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
        output.write(headers.toByteArray())
        fun event(name: String, data: JSONObject) { output.write("event: $name\ndata: $data\n\n".toByteArray()) }
        val content = message.getJSONArray("content")
        event("message_start", JSONObject().put("type", "message_start").put("message", JSONObject(message.toString()).put("content", JSONArray()).put("stop_reason", JSONObject.NULL)))
        for (index in 0 until content.length()) {
            val block = content.getJSONObject(index)
            val type = block.getString("type")
            val start = if (type == "text") JSONObject().put("type", "text").put("text", "") else JSONObject().put("type", "tool_use").put("id", block.getString("id")).put("name", block.getString("name")).put("input", JSONObject())
            event("content_block_start", JSONObject().put("type", "content_block_start").put("index", index).put("content_block", start))
            val delta = if (type == "text") JSONObject().put("type", "text_delta").put("text", block.getString("text")) else JSONObject().put("type", "input_json_delta").put("partial_json", block.getJSONObject("input").toString())
            event("content_block_delta", JSONObject().put("type", "content_block_delta").put("index", index).put("delta", delta))
            event("content_block_stop", JSONObject().put("type", "content_block_stop").put("index", index))
        }
        event("message_delta", JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", message.getString("stop_reason")).put("stop_sequence", JSONObject.NULL)).put("usage", message.getJSONObject("usage")))
        event("message_stop", JSONObject().put("type", "message_stop"))
        output.flush()
    }

    private fun writeJson(output: BufferedOutputStream, code: Int, body: String) {
        val bytes = body.toByteArray()
        val reason = if (code in 200..299) "OK" else "Error"
        output.write("HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        output.write(bytes)
        output.flush()
    }

    /**
     * Only forward requests that present the provider key Claude Code was configured with.
     *
     * Binding to 127.0.0.1 keeps this server off the network, but it does not make it
     * private: on Android any app with the INTERNET permission can connect to a loopback
     * port. Without this check, another installed app could have its requests forwarded
     * upstream on the user's key.
     */
    private fun isAuthorized(headers: Map<String, String>): Boolean {
        // Keyless free-model gateway: accept any credential Claude Code presents (or none).
        if (apiKey.isBlank() ||
            apiKey.equals("keyless", ignoreCase = true) ||
            apiKey.equals("no-key-required", ignoreCase = true)
        ) {
            return true
        }
        val presented = headers["x-api-key"]
            ?: headers["authorization"]?.removePrefix("Bearer ")?.trim()
            ?: return false
        return MessageDigest.isEqual(presented.toByteArray(), apiKey.toByteArray())
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ArrayList<Byte>()
        while (true) {
            val value = input.read()
            if (value < 0) return if (bytes.isEmpty()) null else bytes.toByteArray().decodeToString()
            if (value == '\n'.code) return bytes.toByteArray().decodeToString().trimEnd('\r')
            bytes += value.toByte()
        }
    }

    private fun contentText(array: JSONArray): String = buildString {
        for (index in 0 until array.length()) {
            // [FORK-START: fork-null-text-guard]
            val raw = array.opt(index)
            if (raw is String) {
                if (raw != "null") append(raw)
                continue
            }
            val item = raw as? JSONObject ?: continue
            val type = item.optString("type")
            if (type == "text" || type == "output_text" || type == "input_text" || type.isBlank()) {
                if (!item.isNull("text")) append(item.optString("text").takeUnless { it == "null" }.orEmpty())
            }
            // [FORK-END: fork-null-text-guard]
        }
    }

    // [FORK-START: fork-response-language]
    private fun persianDirectiveIfNeeded(source: JSONObject): String {
        val raw = source.optJSONArray("messages")?.toString().orEmpty()
        return if (Regex("[\\u0600-\\u06FF]").containsMatchIn(raw)) {
            "CRITICAL LANGUAGE RULE: Always write ALL user-facing explanations, progress updates, summaries, and final answers in natural Persian (Farsi), even after reading English source code, logs, or tool outputs. Keep only code, commands, file paths, and identifiers in English."
        } else {
            ""
        }
    }
    // [FORK-END: fork-response-language]

    // [FORK-START: fork-context-guard]
    private fun clipToolOutput(raw: String): String {
        if (raw.length <= MAX_SINGLE_TOOL_OUTPUT_CHARS) return raw
        val head = raw.take(MAX_SINGLE_TOOL_OUTPUT_CHARS / 2)
        val tail = raw.takeLast(MAX_SINGLE_TOOL_OUTPUT_CHARS / 2 - 200)
        return "$head\n...[output truncated: ${raw.length} chars]...\n$tail"
    }

    private fun compactMessagesForContext(items: JSONArray, maxChars: Int): JSONArray {
        val total = (0 until items.length()).sumOf { items.optJSONObject(it)?.toString()?.length ?: 0 }
        if (total <= maxChars || items.length() <= 4) return items
        val headCount = if (items.optJSONObject(0)?.optString("role") == "system") 1 else 0
        var used = 0
        for (i in 0 until headCount) used += items.optJSONObject(i)?.toString()?.length ?: 0
        val tail = ArrayDeque<JSONObject>()
        for (i in items.length() - 1 downTo headCount) {
            val obj = items.optJSONObject(i) ?: continue
            val len = obj.toString().length
            if (tail.size >= 2 && used + len > maxChars) break
            tail.addFirst(obj)
            used += len
        }
        val result = JSONArray()
        for (i in 0 until headCount) items.optJSONObject(i)?.let(result::put)
        if (headCount + tail.size < items.length()) {
            val dropped = items.length() - headCount - tail.size
            val marker = JSONObject().put("role", "user").put(
                "content",
                "[...$dropped earlier message(s) trimmed to fit the model context window...]",
            )
            result.put(marker)
        }
        tail.forEach(result::put)
        return result
    }
    // [FORK-END: fork-context-guard]

    private fun valueText(value: Any?): String = when (value) {
        is String -> value
        is JSONArray -> contentText(value).ifBlank { value.toString() }
        null, JSONObject.NULL -> ""
        else -> value.toString()
    }

    private fun providerError(body: String): String = runCatching {
        JSONObject(body).optJSONObject("error")?.optString("message").orEmpty().ifBlank { body.take(500) }
    }.getOrDefault(body.take(500))

    private fun normalizeModel(model: String): String = model
        .removePrefix("models/")
        .removePrefix("anthropic/")
        .substringBefore('[')
        .trim()

    private fun errorJson(type: String, message: String) = JSONObject().put("type", "error").put("error", JSONObject().put("type", type).put("message", message)).toString()

    override fun close() {
        running.set(false)
        runCatching { server.close() }
    }

    private companion object {
        private const val TAG = "LocalFormatGateway"
        const val MAX_REQUEST_BYTES = 8 * 1024 * 1024
        const val SOCKET_TIMEOUT_MS = 30_000
        // [FORK-START: fork-context-guard]
        const val MAX_SINGLE_TOOL_OUTPUT_CHARS = 12_000
        const val MAX_GATEWAY_CONTEXT_CHARS = 90_000
        // [FORK-END: fork-context-guard]
    }
}
