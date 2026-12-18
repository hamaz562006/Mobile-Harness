// [FORK-OWNED: fallback-gateway]
package com.jarves.mh.runtime

import com.jarves.mh.model.FreeModelCatalog
import com.jarves.mh.model.ProviderKind

import com.jarves.mh.model.ProviderProfile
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
                val upstream = callProvider(toOpenAi(anthropic))
                if (upstream.first !in 200..299) {
                    Log.w(TAG, "Provider returned HTTP ${upstream.first}: ${providerError(upstream.second)}")
                    writeJson(output, upstream.first, errorJson("api_error", providerError(upstream.second)))
                } else {
                    val translated = fromOpenAi(JSONObject(upstream.second), anthropic.optString("model", profile.model))
                    if (anthropic.optBoolean("stream", false)) writeStream(output, translated) else writeJson(output, 200, translated.toString())
                }
            }.onFailure { error ->
                writeJson(output, 502, errorJson("api_error", error.message ?: "Provider request failed"))
            }
            path.endsWith("/chat/completions") || path.endsWith("/completions") -> runCatching {
                // OpenAI-compatible clients (e.g. DeepSeek Harness free models) speak
                // chat/completions directly; still walk the shared Fallbacks chain.
                val openAi = JSONObject(bodyText)
                val upstream = callProvider(openAi)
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
        source.opt("system")?.let { system ->
            val text = when (system) {
                is JSONArray -> contentText(system)
                else -> system.toString()
            }
            if (text.isNotBlank()) messages.put(JSONObject().put("role", "system").put("content", text))
        }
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
                        .put("content", valueText(part.opt("content")))
                }
            }
            if (text.isNotBlank() || toolCalls.length() > 0) {
                val converted = JSONObject().put("role", role).put("content", text.ifBlank { JSONObject.NULL })
                if (toolCalls.length() > 0) converted.put("tool_calls", toolCalls)
                messages.put(converted)
            }
            toolResults.forEach(messages::put)
        }
        target.put("messages", messages)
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
        val message = source.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: JSONObject()
        val content = JSONArray()
        // [FORK-START: fork-null-text-guard]
        val rawContent = if (message.isNull("content")) "" else message.optString("content").takeUnless { it == "null" }.orEmpty()
        val calls = message.optJSONArray("tool_calls") ?: JSONArray()
        val reasoningFallback = if (rawContent.isBlank() && calls.length() == 0 && !message.isNull("reasoning_content")) {
            message.optString("reasoning_content").takeUnless { it == "null" }.orEmpty()
        } else ""
        val text = rawContent.ifBlank { reasoningFallback }
        if (text.isNotBlank()) {
            content.put(JSONObject().put("type", "text").put("text", text))
        } else if (calls.length() == 0) {
            content.put(JSONObject().put("type", "text").put("text", " "))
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

    private fun callProvider(body: JSONObject): Pair<Int, String> {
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
        var last: Pair<Int, String> = 502 to errorJson("api_error", "No upstream attempted")
        for ((index, upstream) in chain.withIndex()) {
            val attempts = if (fallbackEnabled) (fallbackRetries + 1).coerceIn(1, 6) else 1
            var attempt = 0
            while (attempt < attempts) {
                attempt++
                val requestBody = JSONObject(body.toString()).put("model", normalizeModel(upstream.model))
                last = callUpstreamOnce(upstream, requestBody)
                val code = last.first
                if (code in 200..299) {
                    if (index > 0) {
                        Log.i(TAG, "Fallback succeeded with ${upstream.label} after primary failure")
                    }
                    return last
                }
                val quota = isQuotaExhausted(code, last.second)
                val temporary = isTemporaryFailure(code, last.second)
                Log.w(TAG, "Upstream ${upstream.label} failed code=$code attempt=$attempt/$attempts quota=$quota temp=$temporary")
                if (quota) break // switch immediately to next model
                if (!temporary) break // non-retryable
                // temporary: retry same upstream before switching
            }
        }
        return last
    }

    private fun callUpstreamOnce(upstream: FallbackUpstream, body: JSONObject): Pair<Int, String> {
        val endpoint = upstream.baseUrl.trimEnd('/') + "/chat/completions"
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
            val key = upstream.apiKey.trim()
            if (key.isNotBlank() &&
                !key.equals("keyless", ignoreCase = true) &&
                !key.equals("no-key-required", ignoreCase = true)
            ) {
                connection.setRequestProperty("Authorization", "Bearer $key")
            }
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
        if (code == 402) return true
        if (code != 429) return false
        val lower = body.lowercase()
        return listOf("quota", "insufficient", "billing", "credit", "balance", "limit exceeded", "rate limit exceeded")
            .any { it in lower }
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
            val item = array.optJSONObject(index) ?: continue
            // [FORK-START: fork-null-text-guard]
            if (item.optString("type") == "text" && !item.isNull("text")) append(item.optString("text").takeUnless { it == "null" }.orEmpty())
            // [FORK-END: fork-null-text-guard]
        }
    }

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
    }
}
