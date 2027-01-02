// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import okio.ByteString

/**
 * Produce the same UTF-8 bytes as JsonElement.toString(), without building an
 * intermediate string for each ancestor of a screenshot. A normal serializer
 * may rewrite numbers such as 1.00 or -0. Keep their parsed spelling intact.
 * The buffer is private to this request, with no cross-turn payload cache.
 */
internal object ModelWireBytes {
    fun encode(value: JsonElement): ByteString {
        val sink = Buffer()
        sink.appendElement(value)
        return sink.readByteString()
    }

    private fun Buffer.appendString(text: String, element: JsonPrimitive? = null) {
        // Inline pictures and schema names are usually plain ASCII. All escaping,
        // including control characters and Unicode, stays with kotlinx.serialization.
        for (c in text) {
            if (c < ' ' || c > '~' || c == '"' || c == '\\') {
                writeUtf8((element ?: JsonPrimitive(text)).toString())
                return
            }
        }
        writeByte('"'.code).writeUtf8(text).writeByte('"'.code)
    }

    private fun Buffer.appendElement(value: JsonElement) {
        when (value) {
            is JsonObject -> {
                writeByte('{'.code)
                var first = true
                for ((name, child) in value) {
                    if (!first) writeByte(','.code)
                    first = false
                    appendString(name)
                    writeByte(':'.code)
                    appendElement(child)
                }
                writeByte('}'.code)
            }
            is JsonArray -> {
                writeByte('['.code)
                for (i in value.indices) {
                    if (i != 0) writeByte(','.code)
                    appendElement(value[i])
                }
                writeByte(']'.code)
            }
            is JsonPrimitive -> {
                if (value.isString) appendString(value.content, value)
                else writeUtf8(value.toString())
            }
        }
    }
}
