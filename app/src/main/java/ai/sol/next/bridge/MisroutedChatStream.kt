// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

/** A Responses relay can return Chat SSE on the very same POST. Only a complete,
 * unambiguous first frame selects the Chat decoder. No searching past keepalives. */
internal object MisroutedChatStream {
    private const val LIMIT = 16_384L
    private const val CHUNK = "chat.completion.chunk"
    private val bom = "\uFEFF".encodeUtf8()
    private val dataField = "data:".encodeUtf8()
    private val eventField = "event:".encodeUtf8()
    private val events = listOf("message", CHUNK, "delta").map { it.encodeUtf8() }
    private val nativeKeys = listOf("\"type\"", "\"response\"", "\"error\"", "\"sequence_number\"").map { it.encodeUtf8() }
    private val fields = setOf("object", "choices", "id", "created", "model", "usage",
        "service_tier", "system_fingerprint")
    private val choiceFields = setOf("index", "delta", "finish_reason", "logprobs")
    private val deltaFields = setOf("role", "content", "reasoning", "reasoning_content", "refusal", "tool_calls")
    private val callFields = setOf("index", "id", "type", "function")
    private val callId = Regex("[A-Za-z0-9_.:/+@-]{1,192}")
    private val functionName = Regex("[A-Za-z0-9_-]{1,64}")

    fun matches(source: BufferedSource): Boolean = source.peek().use { probe ->
        try {
            firstFrame(probe)
        } catch (_: CharacterCodingException) {
            false
        }
    }

    private fun firstFrame(probe: BufferedSource): Boolean {
        var left = LIMIT
        if (!probe.request(1)) return false
        if (probe.buffer[0] == bom[0] && probe.rangeEquals(0, bom)) {
            probe.skip(3)
            left -= 3
        }
        var afterCr = false
        var labeled = false
        val payload = StringBuilder()
        while (left > 0 && probe.request(1)) {
            val first = probe.buffer[0].toInt()
            if (afterCr && first == 10) {
                afterCr = false
                probe.skip(1)
                left--
                continue
            }
            if (first == 10 || first == 13) return payload.isNotEmpty() && validChunk(payload.toString())
            val field = when {
                first == 'd'.code && left > dataField.size && probe.rangeEquals(0, dataField) -> dataField
                first == 'e'.code && !labeled && payload.isEmpty() && left > eventField.size &&
                    probe.rangeEquals(0, eventField) -> eventField
                else -> return false
            }
            val start = field.size.toLong()
            val value = skipSpaces(probe, start, left)
            if (value >= left || !probe.request(value + 1)) return false
            // Reject native event names and the usual data-only Responses prefix
            // even when the upstream stops writing partway through that line.
            if (field == eventField) {
                if (events.none { probe.buffer[value] == it[0] && value + it.size < left &&
                        probe.rangeEquals(value, it) }) return false
            } else if (payload.isEmpty()) {
                if (probe.buffer[value].toInt() != '{'.code) return false
                val key = skipSpaces(probe, value + 1, left)
                if (nativeKeys.any { key + it.size < left && probe.rangeEquals(key, it) }) return false
            }
            var end = value
            while (end < left && probe.request(end + 1)) {
                val ch = probe.buffer[end].toInt()
                if (ch == 10 || ch == 13) break
                end++
            }
            if (end >= left || probe.buffer.size <= end) return false
            afterCr = probe.buffer[end].toInt() == 13
            probe.skip(start)
            val line = probe.readByteArray(end - start).decodeToString(throwOnInvalidSequence = true)
            probe.skip(1)
            left -= end + 1
            if (field == eventField) {
                if (events.none { it.utf8() == line.trim() }) return false
                labeled = true
            } else {
                if (payload.isNotEmpty()) payload.append('\n')
                payload.append(line.removePrefix(" "))
            }
        }
        return false
    }

    private fun skipSpaces(probe: BufferedSource, start: Long, limit: Long): Long {
        var i = start
        while (i < limit && probe.request(i + 1)) {
            val ch = probe.buffer[i].toInt()
            if (ch != 32 && ch != 9) break
            i++
        }
        return i
    }

    private fun validChunk(raw: String): Boolean {
        // Also rejects duplicate (including escaped) keys anywhere in the tree.
        val root = try { ChatCompletionValidation.requireArguments(raw) }
            catch (_: IllegalArgumentException) { return false }
        if (root["object"] != JsonPrimitive(CHUNK) || root.keys.any { it !in fields }) return false
        if ("id" in root && (root.text("id")?.length ?: 0) !in 1..256) return false
        for (key in listOf("model", "system_fingerprint", "service_tier")) {
            if (root.present(key) && root.text(key) == null) return false
        }
        if ("created" in root && !count(root["created"])) return false
        if (root.present("usage")) {
            val usage = root["usage"] as? JsonObject ?: return false
            if (usage.any { (key, value) ->
                    when (key) {
                        "prompt_tokens", "completion_tokens", "total_tokens" -> !count(value)
                        "prompt_tokens_details", "completion_tokens_details" ->
                            value != JsonNull && (value !is JsonObject ||
                                value.any { !it.key.endsWith("_tokens") || !count(it.value) })
                        else -> true
                    }
                }) return false
        }
        val choice = (root["choices"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return false
        if (choice.keys.any { it !in choiceFields } || choice.present("logprobs") ||
            "index" in choice && choice["index"] != JsonPrimitive(0))
            return false
        val delta = choice["delta"] as? JsonObject ?: return false
        if (delta.keys.any { it !in deltaFields } || delta.present("refusal") ||
            "role" in delta && delta.text("role") != "assistant") return false
        for (key in listOf("content", "reasoning", "reasoning_content")) {
            if (delta.present(key) && delta.text(key) == null) return false
        }
        val tools = delta.present("tool_calls")
        if (tools && !toolStart(delta["tool_calls"] as? JsonArray ?: return false)) return false
        val text = !delta.text("content").isNullOrEmpty()
        return when (choice["finish_reason"]) {
            null, JsonNull -> "role" in delta || text || tools ||
                !delta.text("reasoning").isNullOrEmpty() || !delta.text("reasoning_content").isNullOrEmpty()
            JsonPrimitive("stop") -> text && !tools
            JsonPrimitive("tool_calls") -> tools
            else -> false
        }
    }

    // Validate only the opening envelope. The stream decoder checks assembled
    // arguments, the advertised tool catalog, finish reason and termination.
    private fun toolStart(calls: JsonArray): Boolean {
        if (calls.size !in 1..128) return false
        val ids = hashSetOf<String>()
        calls.forEachIndexed { index, item ->
            val call = item as? JsonObject ?: return false
            val id = call.text("id") ?: return false
            if (!callId.matches(id) || !ids.add(id) || call.text("type") != "function" ||
                "index" in call && call["index"] != JsonPrimitive(index) ||
                call.keys.any { it !in callFields }) return false
            val fn = call["function"] as? JsonObject ?: return false
            if (fn.keys.any { it != "name" && it != "arguments" } || !functionName.matches(fn.text("name").orEmpty()) ||
                "arguments" in fn && fn.text("arguments") == null) return false
        }
        return true
    }

    private fun count(value: JsonElement?) =
        value is JsonPrimitive && !value.isString && (value.content.toLongOrNull() ?: -1) >= 0
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.present(key: String) = key in this && this[key] != JsonNull
}
