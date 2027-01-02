/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.local

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolTrialGatewayClient.TrialState
import ai.sol.next.core.net.OnDeviceRoute
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource

/** Keep the exact settings that produced the delete-and-switch confirmation in memory only. */
internal class LocalRemoval(
    val model: LocalModel, val profiles: CcSwitchState, private val active: Boolean, private val trial: TrialState?,
) {
    fun matches(current: CcSwitchState, selected: Boolean, gateway: TrialState?): Boolean =
        profiles === current && active == selected && (!active || trial == gateway)

    enum class Outcome { REMOVED, CHANGED, FILE_ERROR, SETTINGS_ERROR }

    suspend fun commit(
        current: () -> Boolean, erase: suspend () -> Boolean, detach: () -> Boolean,
    ): Outcome {
        currentCoroutineContext().ensureActive()
        if (!current()) return Outcome.CHANGED
        // Once deletion starts, closing the sheet must not release the reservation
        // or interrupt the settings update. Never switch away on a failed erase.
        return withContext(NonCancellable) {
            if (!erase()) return@withContext Outcome.FILE_ERROR
            val known = profiles.profiles.any { it.id == model.profileId && it.baseUrl == model.baseUrl }
            if (known && (!current() || !detach())) Outcome.SETTINGS_ERROR else Outcome.REMOVED
        }
    }
}

/** The only entry point for selecting, serving and removing verified on-device profiles. */
object LocalModelAccess {
    private val changes = Mutex()
    private val json = "application/json; charset=utf-8".toMediaType()
    private val sse = "text/event-stream; charset=utf-8".toMediaType()

    fun install(app: SolNextApp) {
        OnDeviceRoute.register { serve(app, it) }
        LocalModelDownloads.restore(app)
    }

    fun isActive(app: SolNextApp, model: LocalModel): Boolean {
        val snapshot = app.ccSwitch.state.value
        return snapshot.activeChatProfileId == model.profileId && snapshot.profiles.any {
            it.id == model.profileId && it.baseUrl == model.baseUrl && it.chatModel == model.id
        }
    }

    private fun error(app: SolNextApp, zh: String, en: String): Result<Unit> =
        Result.failure(IOException(if (app.resources.configuration.locales.get(0).language == "zh") zh else en))

    suspend fun activate(app: SolNextApp, model: LocalModel): Result<Unit> = withContext(Dispatchers.IO) {
        changes.withLock {
            if (!model.compatible(app) || !model.artifact(app).installed()) {
                return@withLock error(app, "请先完成兼容模型的下载和校验。", "Download and verify a compatible model first.")
            }
            val owner = app.auth.account.value?.uid
            val previous = app.settings.primaryRouteConfig.value
            val subscription = app.settings.codexSubscriptionOwner.value
            val managed = app.activeManagedModel()
            val existing = app.ccSwitch.state.value.profiles.firstOrNull { it.id == model.profileId }
            if (existing != null && existing.baseUrl != model.baseUrl) {
                return@withLock error(app, "模型配置名称冲突，已保留原配置。", "Profile conflict. Your settings were kept.")
            }
            try {
                // Never change the selected route until the actual runtime has accepted the file.
                LocalInferenceClient.open(app, model, null).use { check(it.exhausted()) }
                ensureActive()
                if (app.auth.account.value?.uid != owner || app.settings.primaryRouteConfig.value != previous ||
                    app.settings.codexSubscriptionOwner.value != subscription || app.activeManagedModel() !== managed) {
                    return@withLock error(app, "当前对话已切换，请重新选择。", "The active model changed. Select it again.")
                }
                app.ccSwitch.upsertProfile(
                    id = model.profileId, name = model.displayName, kind = "local", category = "chat",
                    baseUrl = model.baseUrl, protocol = SolProviderGateway.PROTO_AUTO_CHAT,
                    apiKey = "", chatModel = model.id, agentModel = model.id, activateFor = "chat",
                    fetchedModels = listOf(model.id), thinkingEffort = "none", inFailoverQueue = false,
                    modelMetadata = listOf(SolProviderGateway.ModelMetadata(
                        id = model.id, contextWindow = model.contextTokens(app).toLong(),
                        maxOutputTokens = LocalModel.OUTPUT_TOKENS.toLong(),
                        inputModalities = model.inputModalities, outputModalities = listOf("text"),
                        supportsReasoning = true, reasoningEfforts = LocalModel.thinkingBudgets.keys.toList(),
                        supportsTools = true,
                        advertisedWire = SolProviderGateway.PROTO_OPENAI,
                    )),
                )
                check(isActive(app, model) && app.settings.primaryRouteConfig.value.baseUrl == model.baseUrl)
                managed?.let(app::clearManagedModel)
                check(app.activeManagedModel() == null && app.resolvePrimaryRouteSnapshot().baseUrl == model.baseUrl)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LocalInferenceClient.LowMemory) {
                error(app, "可用内存不足，请关闭其他应用或选择轻量版。", "Free some memory or choose the smaller model.")
            } catch (_: Exception) {
                error(app, "未能启用本地模型，请检查可用内存和模型文件。", "Couldn’t activate the model. Check free memory and the model file.")
            }
        }
    }

    internal suspend fun remove(app: SolNextApp, removal: LocalRemoval): Result<Unit> = withContext(Dispatchers.IO) {
        changes.withLock {
            val model = removal.model
            if (!LocalInferenceClient.beginRemoval(model)) {
                return@withLock error(app, "模型仍在回复，结束对话后再移除。", "Wait for the current reply to finish before removing the model.")
            }
            try {
                val outcome = removal.commit(
                    current = {
                        val selected = isActive(app, model) && app.activeManagedModel() == null &&
                            !app.settings.usesCodexSubscription(app.auth.account.value?.uid.orEmpty())
                        removal.matches(app.ccSwitch.state.value, selected, if (selected) app.trialGateway.state.value else null)
                    },
                    erase = { LocalModelDownloads.deleteAndAwait(app, model) },
                    detach = { app.ccSwitch.deleteProfile(model.profileId, removal.profiles) },
                )
                when (outcome) {
                    LocalRemoval.Outcome.REMOVED -> Result.success(Unit)
                    LocalRemoval.Outcome.CHANGED -> error(app, "模型设置已变化，请重新确认删除。", "Model settings changed. Review the deletion again.")
                    LocalRemoval.Outcome.FILE_ERROR -> error(app, "未能移除文件，请重试。", "Couldn’t remove the file. Try again.")
                    LocalRemoval.Outcome.SETTINGS_ERROR -> error(app, "文件已删除，关联配置尚未移除。请检查模型设置后重试。",
                        "Files deleted. Check Model settings and try again to remove the profile.")
                }
            } finally {
                LocalInferenceClient.endRemoval(model)
            }
        }
    }

    private fun serve(app: SolNextApp, chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
        fun response(status: Int, content: ResponseBody): Response = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(status)
            .message(if (status == 200) "OK" else "On-device model")
            .header("Content-Type", content.contentType().toString())
            .header("Cache-Control", "no-store")
            .body(content).build()
        fun reject(status: Int, message: String): Response = response(status, buildJsonObject {
            putJsonObject("error") {
                put("code", "local_model")
                put("message", message)
            }
        }.toString().toResponseBody(json))
        val model = LocalModel.entries.firstOrNull { url.startsWith(it.baseUrl + "/") }
            ?: return reject(404, "本地模型不存在。")
        val path = url.removePrefix(model.baseUrl)
        if (!model.artifact(app).installed()) return reject(409, "请先下载并校验本地模型。")
        if (request.method == "GET" && path == "/models") {
            val data = buildJsonObject {
                put("object", "list")
                putJsonArray("data") {
                    addJsonObject {
                        put("object", "model")
                        put("id", model.id)
                        put("context_length", model.contextTokens(app))
                        put("max_output_tokens", LocalModel.OUTPUT_TOKENS)
                    }
                }
            }
            return response(200, data.toString().toResponseBody(json))
        }
        if (request.method != "POST" || path != "/chat/completions") {
            return reject(404, "此本地模型仅支持文字对话和工具调用。")
        }
        val activeAgent = app.ccSwitch.state.value.let { state ->
            state.activeAgentProfileId == model.profileId && state.profiles.any {
                it.id == model.profileId && it.baseUrl == model.baseUrl && it.agentModel == model.id
            }
        }
        if (!activeAgent && !isActive(app, model)) return reject(409, "请先在模型设置中启用本地模型。")
        val body = request.body ?: return reject(400, "未收到对话内容。")
        if (body.contentLength() > 8_388_608L) return reject(413, "内容过长，请缩短后重试。")
        return try {
            val data = Buffer().also { body.writeTo(it) }
            if (data.size > 8_388_608L) return reject(413, "内容过长，请缩短后重试。")
            val config = Json.parseToJsonElement(data.readUtf8()).jsonObject
            if (config.str("model") != model.id) return reject(409, "所选本地模型已更改，请重新选择。")
            val prompt = LocalChatPrompt.parse(config, model.contextTokens(app), model)
            if (chain.call().isCanceled()) throw IOException("Canceled")
            val result = requireDeviceReply(LocalInferenceClient.open(app, model, prompt, chain.call()))
            response(200, result.asResponseBody(if (prompt.stream) sse else json))
        } catch (_: LocalInferenceClient.LowMemory) {
            reject(409, "可用内存不足，请关闭其他应用或选择轻量版。")
        } catch (_: LocalInferenceClient.InvalidImage) {
            reject(400, "对话内容超出本地模型支持的范围，请缩短输入或新建对话。")
        } catch (_: UnsupportedOperationException) {
            reject(400, "本地模型当前仅支持文字输入。")
        } catch (e: IOException) {
            if (chain.call().isCanceled()) throw e
            reject(409, "本地模型未能运行，请检查可用内存，必要时选择轻量版。")
        } catch (_: RuntimeException) {
            reject(400, "对话内容超出本地模型支持的范围，请缩短输入或新建对话。")
        }
    }
}

// A ready engine can still be reclaimed during prompt prefill. Commit to an OK
// response only after it has produced a byte; peek without consuming that byte.
internal fun requireDeviceReply(source: BufferedSource): BufferedSource {
    try {
        if (!source.request(1)) throw IOException("Local model stopped before its first output")
        return source
    } catch (failure: Throwable) {
        runCatching { source.close() }
        throw failure
    }
}
