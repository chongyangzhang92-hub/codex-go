/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.app.ActivityManager
import android.content.Context
import android.util.AtomicFile
import com.google.ai.edge.litertlm.BenchmarkInfo
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Latest completed local inference per model. Never persist model input, output or identifiers for a chat. */
@Serializable
internal data class LocalModelSpeed(
    val model: LocalModel,
    val decodeTokens: Int,
    val decodeTokensPerSecond: Double,
    val prefillTokens: Int,
    val prefillTokensPerSecond: Double?,
    val ttftSeconds: Double?,
    val firstTextSeconds: Double?,
    val hasImage: Boolean,
    val hasTools: Boolean,
    val coldStart: Boolean,
    val threads: Int,
    val timestampMillis: Long,
    val maxTokens: Int?,
    val speedCheck: Boolean = false,
    val ramMiB: Long = 0L,
    val thoughtLimit: Int = 0,
    val receivedThought: Boolean = false,
) {
    val shortSample: Boolean get() = decodeTokens < 32

    init {
        require(thoughtLimit in 0..LocalModel.OUTPUT_TOKENS / 2 && (!speedCheck || thoughtLimit == 0))
        require(ramMiB >= 0L && (!speedCheck || (!hasTools && !hasImage)))
        require(maxTokens == null || maxTokens in 1..131_072)
        require(decodeTokens in 1..LocalModel.OUTPUT_TOKENS && decodeTokens <= (maxTokens ?: 131_072))
        require(prefillTokens in 0..(maxTokens ?: 131_072))
        require(decodeTokensPerSecond > 0 && decodeTokensPerSecond <= 1_000_000)
        require(prefillTokensPerSecond == null || prefillTokens > 0 &&
            prefillTokensPerSecond > 0 && prefillTokensPerSecond <= 100_000_000)
        require(ttftSeconds == null || ttftSeconds > 0 && ttftSeconds <= 3600)
        require(firstTextSeconds == null || firstTextSeconds > 0 && firstTextSeconds <= 3600)
        require(!hasImage || model == LocalModel.E4B)
        require(threads in 1..4 && timestampMillis > 0)
    }

    /** Avoid attributing a result to another hardware configuration after migration. */
    internal fun matchesMemory(nowMiB: Long): Boolean =
        ramMiB > 0L && kotlin.math.abs(ramMiB - nowMiB) <= ramMiB / 20

    /** Storage errors never fail a reply. */
    fun save(context: Context) {
        runCatching {
            val bytes = Json.encodeToString(copy(ramMiB = memoryMiB(context))).toByteArray()
            require(bytes.size in 1..MAX_BYTES)
            withFile(context, model) { file ->
                // Deleting the model can race the worker closing its reply pipe.
                if (!model.artifact(context).installed()) return@withFile
                val out = file.startWrite()
                try {
                    out.write(bytes)
                    file.finishWrite(out)
                } catch (failure: Throwable) {
                    file.failWrite(out)
                    throw failure
                }
            }
        }
    }

    companion object {
        private const val MAX_BYTES = 2048

        // AtomicFile recovery may touch an in-progress temporary file. Serialize
        // both processes around the tiny read/write, including backup recovery.
        @Synchronized
        private fun <T> withFile(context: Context, model: LocalModel, block: (AtomicFile) -> T): T {
            val dir = context.noBackupFilesDir
            val file = AtomicFile(File(dir, "gemma-speed-${model.id}.json"))
            return RandomAccessFile(File(dir, "gemma-speed.lock"), "rw").channel.use { channel ->
                channel.lock().use { block(file) }
            }
        }

        private fun memoryMiB(context: Context): Long {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
            return info.totalMem ushr 20
        }

        fun clear(context: Context, model: LocalModel) {
            runCatching { withFile(context, model) { it.delete() } }
        }

        /** Read on an IO dispatcher. A missing, damaged or mismatched record is unavailable. */
        fun read(context: Context, model: LocalModel): LocalModelSpeed? = runCatching {
            withFile(context, model) { file ->
                file.openRead().use { input ->
                    val length = input.channel.size()
                    require(length in 1L..MAX_BYTES.toLong())
                    val bytes = ByteArray(length.toInt())
                    DataInputStream(input).readFully(bytes)
                    decode(bytes, model)?.takeIf { it.matchesMemory(memoryMiB(context)) }
                }
            }
        }.getOrNull()

        internal fun decode(bytes: ByteArray, model: LocalModel): LocalModelSpeed? = runCatching {
            require(bytes.size in 1..MAX_BYTES)
            Json.decodeFromString<LocalModelSpeed>(bytes.decodeToString(throwOnInvalidSequence = true)).also {
                require(it.model == model && it.timestampMillis <= System.currentTimeMillis() + 60_000)
            }
        }.getOrNull()

        /** LiteRT measures token throughput directly. Worker-to-text latency uses a separate monotonic clock. */
        fun from(
            model: LocalModel, metrics: BenchmarkInfo?, hasImage: Boolean, hasTools: Boolean,
            coldStart: Boolean, threads: Int, firstTextNanos: Long?,
        ): LocalModelSpeed? {
            if (metrics == null) return null
            return runCatching {
                LocalModelSpeed(
                    model, metrics.lastDecodeTokenCount, metrics.lastDecodeTokensPerSecond,
                    metrics.lastPrefillTokenCount, metrics.lastPrefillTokensPerSecond.takeUnless { it == 0.0 },
                    metrics.timeToFirstTokenInSecond.takeUnless { it == 0.0 }, firstTextNanos?.div(1e9),
                    hasImage, hasTools, coldStart, threads, System.currentTimeMillis(),
                    metrics.maxNumTokens.takeUnless { it == 0 },
                )
            }.getOrNull()
        }
    }
}
