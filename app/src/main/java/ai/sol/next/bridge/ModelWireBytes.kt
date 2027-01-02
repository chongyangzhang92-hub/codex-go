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

    private const val HEX = "0123456789abcdef"

    // Copy unescaped spans, including non-ASCII text, straight into the wire buffer.
    // This avoids allocating an escaped copy of long transcripts and tool output.
    private fun Buffer.appendString(text: String) {
        writeByte('"'.code)
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            if (c >= ' ' && c != '"' && c != '\\') continue
            if (i > start) writeUtf8(text, start, i)
            writeByte('\\'.code)
            when (c) {
                '"', '\\' -> writeByte(c.code)
                '\b' -> writeByte('b'.code)
                '\t' -> writeByte('t'.code)
                '\n' -> writeByte('n'.code)
                '\u000c' -> writeByte('f'.code)
                '\r' -> writeByte('r'.code)
                else -> {
                    writeUtf8("u00")
                    writeByte(HEX[c.code ushr 4].code)
                    writeByte(HEX[c.code and 15].code)
                }
            }
            start = i + 1
        }
        if (start < text.length) writeUtf8(text, start, text.length)
        writeByte('"'.code)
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
                if (value.isString) appendString(value.content)
                else writeUtf8(value.toString())
            }
        }
    }
}
