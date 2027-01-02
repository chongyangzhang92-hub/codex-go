// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.util.zip.Deflater
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ByteString
import okio.GzipSink

/** In-memory encoding of a single, size-checked managed chat. No shared compression state. */
internal class ManagedChatGzip private constructor(private val bytes: ByteString) : RequestBody() {
    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }

    companion object {
        const val MIN_BYTES = 8 * 1024

        // This is a response capability, never a JSON option or a global preference.
        // Reject duplicate fields, combined lists and all alternate origins or paths.
        fun offeredBy(response: Response, authenticated: Boolean): Boolean {
            val ticket = SolModelServiceProtocol.ticketUrl
            val chat = SolModelServiceProtocol.chatUrl
            return authenticated && response.isSuccessful && response.request.method == "POST" &&
                response.request.url == ticket && ticket.isHttps && chat.isHttps &&
                ticket.host == chat.host && ticket.port == chat.port &&
                response.headers("X-Codex-Go-Chat-Encoding").singleOrNull() == "gzip"
        }

        suspend fun compress(raw: ByteString): ManagedChatGzip? {
            if (raw.size < MIN_BYTES) return null
            val context = currentCoroutineContext()
            context.ensureActive()
            val input = Buffer().write(raw)
            val output = Buffer()
            GzipSink(output).use { gzip ->
                gzip.deflater.setLevel(Deflater.BEST_SPEED)
                while (input.size > 0L) {
                    context.ensureActive()
                    gzip.write(input, minOf(input.size, 64L * 1024))
                }
            }
            context.ensureActive()
            return if (output.size < raw.size) ManagedChatGzip(output.readByteString()) else null
        }
    }
}
