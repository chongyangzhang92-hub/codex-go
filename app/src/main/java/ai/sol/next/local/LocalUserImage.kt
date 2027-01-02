/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.SharedMemory
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** One inline upload, never a URI, file name, or image returned by a tool. */
internal class LocalUserImage private constructor(val bytes: ByteArray) {
    fun share(): SharedMemory {
        val memory = SharedMemory.create("codex-image", bytes.size)
        try {
            val view = memory.mapReadWrite()
            try { view.put(bytes) } finally { SharedMemory.unmap(view) }
            check(memory.setProtect(OsConstants.PROT_READ))
            return memory
        } catch (e: Throwable) {
            memory.close()
            throw e
        }
    }

    companion object {
        const val TOKENS = 280
        private const val MAX_BYTES = 5 * 1024 * 1024
        private const val MAX_SIDE = 512
        private val prefix = Regex("^data:image/(png|jpeg|jpg|webp);base64,", RegexOption.IGNORE_CASE)

        fun isImage(part: JsonObject) = part.str("type") == "image_url" || part.str("type") == "input_image"

        fun onUser(item: JsonObject) = item.str("role") == "user" &&
            (item["content"] as? JsonArray)?.any { it is JsonObject && isImage(it) } == true

        fun parse(item: JsonObject): LocalUserImage {
            require(onUser(item))
            val part = (item["content"] as JsonArray).single { it is JsonObject && isImage(it) } as JsonObject
            require(part.keys.all { it == "type" || it == "image_url" || it == "detail" })
            val block = part["image_url"] as? JsonObject
            require(block == null || block.keys.all { it == "url" || it == "detail" })
            val url = block?.str("url") ?: part.str("image_url")
            val match = requireNotNull(prefix.find(url))
            val offset = match.value.length
            val length = url.length - offset
            require(length in 16..((MAX_BYTES + 2) / 3 * 4) && length % 4 == 0)
            val raw = Base64.getDecoder().decode(url.substring(offset))
            require(raw.size in 12..MAX_BYTES)
            when (match.groupValues[1].lowercase()) {
                "png" -> checkPng(raw)
                "jpeg", "jpg" -> require(raw[0] == 0xff.toByte() && raw[1] == 0xd8.toByte() &&
                    raw[2] == 0xff.toByte() && raw[raw.size - 2] == 0xff.toByte() && raw.last() == 0xd9.toByte())
                "webp" -> require(raw.size >= 21 && raw.decodeToString(0, 4) == "RIFF" &&
                    raw.decodeToString(8, 12) == "WEBP" &&
                    !(raw.decodeToString(12, 16) == "VP8X" && raw[20].toInt() and 2 != 0))
            }
            return LocalUserImage(raw)
        }

        // Android may decode animated PNGs as just the first frame. The APNG
        // animation control chunk precedes the first image data chunk.
        private fun checkPng(raw: ByteArray) {
            val png = ByteBuffer.wrap(raw)
            require(png.long == 0x89504e470d0a1a0aUL.toLong())
            while (png.remaining() >= 12) {
                val size = png.int
                val type = png.int
                require(size >= 0 && size <= png.remaining() - 4 && type != 0x6163544c) // acTL
                if (type == 0x49444154) return // IDAT
                png.position(png.position() + size + 4)
            }
            throw IllegalArgumentException("Invalid PNG")
        }

        fun targetSize(width: Int, height: Int): Pair<Int, Int> {
            require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 24_000_000)
            val side = maxOf(width, height, MAX_SIDE)
            return (width * MAX_SIDE / side).coerceAtLeast(1) to (height * MAX_SIDE / side).coerceAtLeast(1)
        }

        /** Runs in the isolated worker. Decode bounded pixels and strip metadata before JNI. */
        fun normalize(memory: SharedMemory): ByteArray {
            require(memory.size in 12..MAX_BYTES)
            val view = memory.mapReadOnly()
            val bitmap = try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(view)) { decoder, info, _ ->
                    require(!info.isAnimated && info.mimeType in setOf("image/png", "image/jpeg", "image/webp"))
                    val (w, h) = targetSize(info.size.width, info.size.height)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSize(w, h)
                }
            } finally { SharedMemory.unmap(view) }
            return try {
                require(maxOf(bitmap.width, bitmap.height) <= MAX_SIDE)
                val encoded = ByteArrayOutputStream()
                require(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, encoded))
                require(encoded.size() in 1..512 * 1024)
                encoded.toByteArray()
            } finally { bitmap.recycle() }
        }
    }
}
