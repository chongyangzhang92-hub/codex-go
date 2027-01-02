/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
@file:OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)

package ai.sol.next.local

import android.app.ActivityManager
import android.content.Context
import com.google.ai.edge.litertlm.*
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.ToNumberPolicy
import com.google.gson.GsonBuilder
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** Owned by the single inference worker in :gemma. No sockets, command executors or credentials. */
internal class GemmaEngine(private val context: Context) : Closeable {
    private var running: LocalModel? = null
    private var visionEnabled = false
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    private var engine: Engine? = null
    private val gson: Gson = GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create()

    /** True only if this request had to load the engine. */
    fun prepare(model: LocalModel, vision: Boolean): Boolean {
        require(!vision || model == LocalModel.E4B)
        check(model.compatible(context) && model.artifact(context).installed())
        if (model == running && visionEnabled == vision) return false
        close()
        val mem = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(mem)
        val minFree = model.minimumAvailableBytes(mem.totalMem, vision, mem.threshold)
        if (mem.lowMemory || mem.availMem < minFree) throw InsufficientMemory()
        ExperimentalFlags.enableBenchmark = true
        ExperimentalFlags.visualTokenBudget = if (vision) LocalUserImage.TOKENS else null
        val cpu = Backend.CPU(threadCount = threads)
        val prepared = Engine(EngineConfig(
            modelPath = model.file(context).absolutePath,
            backend = cpu,
            visionBackend = if (vision) cpu else null,
            maxNumImages = if (vision) 1 else null,
            maxNumTokens = model.contextTokens(context),
            // Reuse packed weights across graphs without writing a second model to disk.
            cacheDir = ":memory",
        ))
        try {
            prepared.initialize()
        } catch (e: Throwable) {
            runCatching { prepared.close() }
            throw e
        }
        engine = prepared
        running = model
        visionEnabled = vision
        return true
    }

    class InsufficientMemory : IOException()

    class Ticket {
        private val cancelled = AtomicBoolean()
        private val lock = Any()
        private var active: Conversation? = null

        fun checkOpen() { if (cancelled.get()) throw IOException("Cancelled") }

        fun cancel() {
            cancelled.set(true)
            synchronized(lock) { runCatching { active?.cancelProcess() } }
        }

        fun start(conversation: Conversation, start: () -> Unit) = synchronized(lock) {
            checkOpen()
            active = conversation
            start()
        }

        fun done() { synchronized(lock) { active = null } }
    }

    fun generate(
        prompt: LocalChatPrompt, ticket: Ticket, image: ByteArray?,
        startedNanos: Long, coldStart: Boolean, emit: (String) -> Unit,
    ): LocalModelSpeed? {
        val model = checkNotNull(running)
        prompt.checkImage(model, image != null)
        check(visionEnabled == (image != null))
        val result = LocalCompletion(model, prompt, emit)
        val turns = prompt.messages.map { message(it, image) }
        val budget = LocalModel.thinkingLimit(prompt.effort, prompt.maxTokens)
        val thinking = ThinkingConfig(enableThinking = budget > 0, thinkingTokenBudget = budget)
        val cfg = ConversationConfig(
            systemInstruction = Contents.of(prompt.system),
            initialMessages = turns.dropLast(1),
            tools = prompt.tools.map { definition ->
                tool(object : OpenApiTool {
                    override fun getToolDescriptionJsonString() = definition.toString()
                    override fun execute(paramsJsonString: String): String = error("Only the Codex host runs tools")
                })
            },
            automaticToolCalling = false,
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
            prefillPrefaceOnInit = false,
            extraContext = mapOf("enable_thinking" to (budget > 0)),
            maxOutputToken = prompt.maxTokens,
            thinkingConfig = thinking,
        )
        ticket.checkOpen()
        return checkNotNull(engine).createConversation(cfg).use { conversation ->
            val finished = CountDownLatch(1)
            val error = AtomicReference<Throwable?>()
            var firstTextNanos: Long? = null
            var receivedThought = false
            var hasTools = prompt.messages.any { it.role == "tool" || it.calls.isNotEmpty() }
            var reason: String? = null
            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    if (error.get() != null) return
                    try {
                        ticket.checkOpen()
                        // Only retain that a reasoning event occurred. Never render
                        // or persist hidden channels, even during a speed check.
                        if (!message.channels["thought"].isNullOrEmpty()) receivedThought = true
                        val text = message.contents.toString()
                        if (firstTextNanos == null && text.isNotBlank()) firstTextNanos = System.nanoTime() - startedNanos
                        result.text(text)
                        message.toolCalls.forEach {
                            hasTools = true
                            result.request(it.name, Json.parseToJsonElement(gson.toJson(it.arguments)).jsonObject)
                        }
                        if (message.finishReason != null) reason = message.finishReason
                    } catch (e: Throwable) {
                        // JNI callbacks must never throw across a native thread boundary.
                        error.compareAndSet(null, e)
                    }
                }

                override fun onDone() = finished.countDown()
                override fun onError(throwable: Throwable) {
                    error.compareAndSet(null, throwable)
                    finished.countDown()
                }
            }
            try {
                ticket.start(conversation) {
                    conversation.sendMessageStream(turns.last(), callback, thinkingConfig = thinking)
                }
                finished.await()
            } finally {
                ticket.done()
            }
            ticket.checkOpen()
            error.get()?.let { throw it }
            val metrics = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            result.finish(reason, metrics?.lastDecodeTokenCount ?: 0, metrics?.lastPrefillTokenCount ?: 0)
            ticket.checkOpen()
            val cut = reason == "max_tokens" || (metrics?.lastDecodeTokenCount ?: 0) >= prompt.maxTokens
            // Only the dedicated check intentionally stops at 64 tokens. A
            // truncated chat or tool call is never promoted to a good sample.
            if (cut && !prompt.speedCheck) null
            else LocalModelSpeed.from(model, metrics, image != null, hasTools, coldStart, threads, firstTextNanos)
                ?.copy(speedCheck = prompt.speedCheck, thoughtLimit = budget, receivedThought = receivedThought)
        }
    }

    private fun message(turn: LocalChatPrompt.Turn, image: ByteArray?): Message = when (turn.role) {
        "user" -> gemmaUserMessage(turn, image)
        "assistant" -> Message.model(
            if (turn.text.isEmpty()) Contents.of(emptyList()) else Contents.of(turn.text),
            turn.calls.map { call ->
                @Suppress("UNCHECKED_CAST")
                val args = gson.fromJson(call.args.toString(), Map::class.java) as Map<String, Any?>
                ToolCall(call.name, args)
            },
        )
        "tool" -> {
            val value = runCatching { JsonParser.parseString(turn.text).takeIf { it.isJsonObject } }.getOrNull()
                ?: gson.toJsonTree(mapOf("result" to turn.text))
            Message.tool(Contents.of(Content.ToolResponse(turn.name, value)))
        }
        else -> error("Unsupported local message role")
    }

    override fun close() {
        val old = engine
        running = null
        visionEnabled = false
        engine = null
        old?.close()
    }
}

internal fun gemmaUserMessage(turn: LocalChatPrompt.Turn, image: ByteArray?): Message {
    require(turn.role == "user")
    if (!turn.hasImage) return Message.user(turn.text)
    return Message.user(Contents.of(buildList {
        add(Content.ImageBytes(requireNotNull(image)))
        if (turn.text.isNotBlank()) add(Content.Text(turn.text))
    }))
}
