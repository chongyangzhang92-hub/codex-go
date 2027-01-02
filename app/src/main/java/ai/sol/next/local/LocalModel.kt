/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import ai.sol.next.core.net.OnDeviceRoute
import java.io.File

/** Each revision points at one immutable LiteRT-LM artifact, never a moving branch. */
enum class LocalModel(
    val id: String,
    val displayName: String,
    val minRamGb: Int,
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    private val revision: String,
    private val mirrorRevision: String,
) {
    E4B(
        "gemma-4-e4b-it", "Gemma 4 E4B", 8, "gemma-4-E4B-it.litertlm", 3_486_040_064L,
        "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d",
        "b36a48015f01c40eb6f973fc4dd3b7e67d1f734e",
        "4a4f53952d0b502a9e20dd429c5a21a5d4a3b056",
    ),
    E2B(
        "gemma-4-e2b-it", "Gemma 4 E2B", 6, "gemma-4-E2B-it.litertlm", 2_481_831_936L,
        "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
        "c6a1202a829ddd234650c1adaebfa7215c935c8b",
        "1972057aebe9dc5887a7b510d9478ba555cd0f43",
    );

    val acceptsPhoto: Boolean get() = this == E4B
    val inputModalities: List<String> get() = if (acceptsPhoto) listOf("text", "image") else listOf("text")
    val profileId = "device_gemma4_" + name.lowercase()
    val baseUrl = OnDeviceRoute.baseUrl(id)
    val url = "https://huggingface.co/litert-community/gemma-4-" + name +
        "-it-litert-lm/resolve/" + revision + "/" + fileName
    // Different immutable commits, identical file length and digest. Each transfer
    // starts at a canonical URL. Expiring CDN redirects never become saved links.
    val urls: List<String> get() = listOf(
        url,
        "https://modelscope.cn/models/litert-community/gemma-4-" + name +
            "-it-litert-lm/resolve/" + mirrorRevision + "/" + fileName,
    )

    fun file(context: Context): File = File(File(context.noBackupFilesDir, "gemma"), fileName)

    internal fun artifact(context: Context) = ModelArtifact(file(context), urls, bytes, sha256)

    fun contextTokens(context: Context): Int {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return CONTEXT_TOKENS
        val mem = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(mem)
        return contextTokens(mem.totalMem)
    }

    internal fun contextTokens(totalBytes: Long): Int {
        val largeWindowThreshold = if (this == E4B) 9_000_000_000L else 7_200_000_000L
        return if (totalBytes >= largeWindowThreshold) 8192 else CONTEXT_TOKENS
    }

    // Cold start headroom depends on graph size, not just the weight file.
    // Keep a system reserve in addition to checking ActivityManager.lowMemory.
    internal fun minimumAvailableBytes(totalBytes: Long, vision: Boolean, systemThreshold: Long): Long {
        require(!vision || acceptsPhoto)
        val large = contextTokens(totalBytes) > CONTEXT_TOKENS
        val graph = when (this) {
            E2B -> if (large) 2_900_000_000L else 2_300_000_000L
            E4B -> if (large) 4_250_000_000L else 3_750_000_000L
        }
        val visual = if (vision) 500_000_000L else 0L
        return graph + visual + maxOf(500_000_000L, systemThreshold)
    }

    fun compatible(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val mem = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(mem)
        return compatible(mem.totalMem, manager.isLowRamDevice, Build.SUPPORTED_64_BIT_ABIS.toList())
    }

    // Android reports memory available to the kernel after hardware reservations.
    internal fun compatible(totalBytes: Long, lowRam: Boolean, abis: List<String>): Boolean =
        !lowRam && abis.any { it == "arm64-v8a" || it == "x86_64" } &&
            totalBytes >= minRamGb * 900_000_000L

    fun recommended(context: Context): Boolean = entries.firstOrNull { it.compatible(context) } == this

    companion object {
        const val CONTEXT_TOKENS = 4096
        const val OUTPUT_TOKENS = 1024
        // These are local reasoning limits, not cloud model quality tiers.
        val thinkingBudgets: Map<String, Int> = linkedMapOf(
            "none" to 0, "low" to 64, "medium" to 128, "high" to 256, "xhigh" to 512,
        )

        fun effort(value: String?): String =
            value?.trim()?.lowercase()?.takeIf { it in thinkingBudgets } ?: "none"

        internal fun thinkingLimit(value: String?, maxOutput: Int): Int =
            thinkingBudgets.getValue(effort(value)).coerceAtMost(maxOutput.coerceAtLeast(0) / 2)

        fun forProfile(profileId: String) = entries.firstOrNull { it.profileId == profileId }
        fun forEndpoint(endpoint: String) = entries.firstOrNull { it.baseUrl == endpoint.trimEnd('/') }
    }
}
