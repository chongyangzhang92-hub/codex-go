// Copyright 2027 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.superapp.CustomSetup
import kotlinx.serialization.json.*

/**
 * Some local Responses servers accept a namespace with HTTP 200 but silently
 * drop the entire group. Send ordinary function declarations on that wire.
 * The CLI still sees its original catalog; NativeScreenResponse restores it.
 */
internal object LocalResponseTools {
    private val fullName = Regex("[A-Za-z0-9_-]{1,64}")

    fun onWire(baseUrl: String, payload: JsonObject): JsonObject {
        // Only stream=true routes both SSE and upstream JSON through tool
        // name restoration. Non-streaming JSON is forwarded byte for byte.
        if (payload["stream"] != JsonPrimitive(true)) return payload
        if (!CustomSetup.keylessLocal(baseUrl) || !ResponsesRelayPolicy.canAdapt(payload)) return payload
        val tools = payload["tools"] as? JsonArray ?: return payload
        if (tools.none { (it as? JsonObject)?.get("type") == JsonPrimitive("namespace") }) return payload
        val restore = NativeScreenResponse.forRequest(payload) ?: return payload
        val flattened = mutableListOf<JsonElement>()
        val mapping = mutableMapOf<Pair<String, String>, String>()
        for (entry in tools) {
            val ns = entry as? JsonObject
            if (ns == null || ns["type"] != JsonPrimitive("namespace") || ns["defer_loading"] == JsonPrimitive(true)) {
                flattened += entry
                continue
            }
            val group = ns.text("name") ?: return payload
            val children = ns["tools"] as? JsonArray ?: return payload
            val retained = mutableListOf<JsonElement>()
            for (child in children) {
                val tool = child as? JsonObject
                if (tool == null || tool["type"] != JsonPrimitive("function") || tool["defer_loading"] == JsonPrimitive(true)) {
                    retained += child
                    continue
                }
                val name = tool.text("name") ?: return payload
                val wire = group + "__" + name
                if (!fullName.matches(wire)) {
                    retained += child
                    continue
                }
                // A flat plugin export can already own that spelling. Do not
                // re-route it or change history in an ambiguous catalog.
                val roundTrip = restore.repair(buildJsonObject { put("type", "function_call"); put("name", wire) })
                if (roundTrip.text("namespace") != group || roundTrip.text("name") != name) return payload
                mapping[group to name] = wire
                flattened += JsonObject(tool + ("name" to JsonPrimitive(wire)))
            }
            if (retained.isNotEmpty()) flattened += JsonObject(ns + ("tools" to JsonArray(retained)))
        }
        if (mapping.isEmpty()) return payload
        val updated = payload.toMutableMap()
        updated["tools"] = JsonArray(flattened)
        (payload["input"] as? JsonArray)?.let { history ->
            updated["input"] = JsonArray(history.map { original ->
                val call = original as? JsonObject ?: return@map original
                if (call["type"] != JsonPrimitive("function_call")) return@map original
                val group = call.text("namespace") ?: return@map original
                val name = call.text("name") ?: return@map original
                val wire = mapping[group to name] ?: return@map original
                JsonObject(call - "namespace" + ("name" to JsonPrimitive(wire)))
            })
        }
        return JsonObject(updated)
    }

    private fun JsonObject.text(k: String) = (get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
