/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import java.util.UUID
import kotlinx.serialization.json.*

/** Serialize engine events as ordinary Chat Completions for the existing Codex bridge. */
internal class LocalCompletion(
    private val model: LocalModel,
    private val prompt: LocalChatPrompt,
    private val emit: (String) -> Unit,
) {
    private val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "")
    private val created = System.currentTimeMillis() / 1000
    private val output = StringBuilder()
    private val actions = mutableListOf<JsonObject>()
    private val seen = mutableSetOf<Pair<String, JsonObject>>()
    private var ended = false

    fun text(value: String) {
        check(!ended)
        if (value.isEmpty()) return
        val initial = output.isEmpty()
        output.append(value)
        if (prompt.stream) packet(buildJsonObject {
            if (initial) put("role", "assistant")
            put("content", value)
        })
    }

    fun request(name: String, args: JsonObject) {
        check(!ended)
        val definition = prompt.tools.single { it.str("name") == name }
        val schema = definition.getValue("parameters").jsonObject
        require(valid(schema, args))
        val fn = buildJsonObject {
            put("name", name)
            put("arguments", args.toString())
        }
        require(seen.add(name to args))
        actions += buildJsonObject {
            if (prompt.stream) put("index", actions.size)
            put("type", "function")
            put("id", "call_" + UUID.randomUUID().toString().replace("-", ""))
            put("function", fn)
        }
    }

    fun finish(reason: String?, generated: Int, input: Int) {
        check(!ended)
        ended = true
        check(reason == "stop" || reason == "max_tokens" || reason == "tool_calls")
        check(reason != "tool_calls" || actions.isNotEmpty())
        val truncated = reason == "max_tokens" || generated >= prompt.maxTokens
        // Do not release an unverified or truncated tool invocation to the CLI.
        check(actions.isEmpty() || !truncated)
        check(actions.isNotEmpty() || (!prompt.required && output.isNotBlank()))
        val status = when {
            truncated -> "length"
            actions.isNotEmpty() -> "tool_calls"
            else -> "stop"
        }
        val message = buildJsonObject {
            if (!prompt.stream || output.isEmpty()) put("role", "assistant")
            if (!prompt.stream) put("content", if (output.isEmpty()) JsonNull else JsonPrimitive(output.toString()))
            if (actions.isNotEmpty()) put("tool_calls", JsonArray(actions))
        }
        if (prompt.stream) {
            if (actions.isNotEmpty()) packet(message)
            packet(buildJsonObject {}, status, generated, input)
            emit("data: [DONE]\n\n")
        } else packet(message, status, generated, input)
    }

    private fun valid(rule: JsonObject, value: JsonElement): Boolean {
        val declared = rule["type"]
        if (declared != null) {
            val types = if (declared is JsonArray) declared.map { it.jsonPrimitive.content } else listOf(declared.jsonPrimitive.content)
            val matches = types.any {
                when (it) {
                    "null" -> value == JsonNull
                    "object" -> value is JsonObject
                    "array" -> value is JsonArray
                    "string" -> value is JsonPrimitive && value.isString
                    "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true
                    "integer" -> value is JsonPrimitive && !value.isString &&
                        value.doubleOrNull?.let { n -> n.isFinite() && n % 1.0 == 0.0 } == true
                    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
                    else -> false
                }
            }
            if (!matches) return false
        }
        if (rule["enum"]?.jsonArray?.contains(value) == false) return false
        if (rule.containsKey("const") && rule["const"] != value) return false
        if (rule["anyOf"]?.jsonArray?.none { valid(it.jsonObject, value) } == true) return false
        if (rule["oneOf"]?.jsonArray?.count { valid(it.jsonObject, value) }?.let { it != 1 } == true) return false
        if (rule["allOf"]?.jsonArray?.any { !valid(it.jsonObject, value) } == true) return false
        if (value is JsonObject) {
            val properties = rule["properties"] as? JsonObject
            val required = (rule["required"] as? JsonArray).orEmpty()
            if (required.any { it.jsonPrimitive.content !in value }) return false
            for ((name, v) in value) {
                val nested = properties?.get(name) ?: rule["additionalProperties"]
                if (nested == JsonPrimitive(false) || (nested is JsonObject && !valid(nested, v))) return false
            }
        }
        if (value is JsonArray) {
            val items = rule["items"] as? JsonObject
            if (items != null && !value.all { valid(items, it) }) return false
        }
        return true
    }

    private fun packet(data: JsonObject, finish: String? = null, generated: Int = 0, input: Int = 0) {
        val body = buildJsonObject {
            put("id", id)
            put("object", if (prompt.stream) "chat.completion.chunk" else "chat.completion")
            put("created", created)
            put("model", model.id)
            putJsonArray("choices") {
                addJsonObject {
                    put("index", 0)
                    put(if (prompt.stream) "delta" else "message", data)
                    put("finish_reason", finish?.let { JsonPrimitive(it) } ?: JsonNull)
                }
            }
            if (finish != null && generated > 0 && input > 0) {
                putJsonObject("usage") {
                    put("prompt_tokens", input)
                    put("completion_tokens", generated)
                    put("total_tokens", generated + input)
                }
            }
        }.toString()
        emit(if (prompt.stream) "data: $body\n\n" else body)
    }
}
