package me.rerere.ai.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

fun ApiProtocol.displayName(): String = when (this) {
    ApiProtocol.CHAT_COMPLETIONS -> "Chat Completions"
    ApiProtocol.RESPONSES -> "Responses"
    ApiProtocol.ANTHROPIC_MESSAGES -> "Messages"
    ApiProtocol.GEMINI_V1BETA -> "Gemini v1beta"
}

/** 某协议下可用的密钥，按配置顺序；没有单独写协议的密钥跟随 [ProviderSetting.ApiKey.baseProtocol] */
internal fun ProviderSetting.ApiKey.credentialsFor(protocol: ApiProtocol): List<ApiCredential> =
    effectiveCredentials().filter { it.enabled && (it.protocol ?: baseProtocol) == protocol }

/** 这个提供商实际用到的协议，按密钥的配置顺序 */
internal fun ProviderSetting.ApiKey.enabledProtocols(): List<ApiProtocol> =
    effectiveCredentials()
        .filter { it.enabled }
        .map { it.protocol ?: baseProtocol }
        .distinct()

/** 模型没有指定协议时走哪个：第一条启用密钥的协议，没有密钥时用类默认值 */
internal fun ProviderSetting.ApiKey.defaultProtocol(): ApiProtocol =
    enabledProtocols().firstOrNull() ?: baseProtocol

/** 协议地址：优先用单独配置的，缺省回落到 baseUrl；Gemini 的地址必须以 /v1beta 结尾 */
internal fun ProviderSetting.ApiKey.protocolBaseUrl(protocol: ApiProtocol): String {
    protocolBaseUrls[protocol]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.trimEnd('/') }
    val fallback = baseUrl.trim().trimEnd('/')
    return when (protocol) {
        // 原生 Gemini 的地址必须以 /v1beta 结尾；OpenAI 兼容地址（/v1beta/openai）要去掉 /openai
        ApiProtocol.GEMINI_V1BETA -> {
            val native = fallback.removeSuffix("/openai")
            when {
                native.isEmpty() -> native
                native.endsWith("/v1beta") -> native
                native.endsWith("/v1") -> native.dropLast("/v1".length) + "/v1beta"
                else -> "$native/v1beta"
            }
        }

        else -> baseUrl.trim()
    }
}

/** 协议路径：优先用单独配置的，缺省用各协议的标准路径 */
internal fun ProviderSetting.ApiKey.protocolPath(protocol: ApiProtocol): String {
    protocolPaths[protocol]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    return when (protocol) {
        ApiProtocol.CHAT_COMPLETIONS ->
            (this as? ProviderSetting.OpenAI)?.chatCompletionsPath ?: "/chat/completions"

        ApiProtocol.RESPONSES ->
            (this as? ProviderSetting.OpenAI)?.responsesPath ?: "/responses"

        ApiProtocol.ANTHROPIC_MESSAGES ->
            (this as? ProviderSetting.Claude)?.messagesPath ?: "/messages"

        // Gemini 的路径带模型名，由 provider 自己拼
        ApiProtocol.GEMINI_V1BETA -> ""
    }
}

/**
 * 把一条密钥 + 一个协议落成对应协议原生的提供商设置。
 *
 * 现有的三个 provider 实现只认自己的设置类，这里负责给它们一份「就是这个协议」的设置：
 * 密钥换成这条凭据的、地址换成该协议的地址、路径和鉴权方式按协议给默认值。
 * 提供商的专属选项（prompt caching、vertex 等）只在类匹配时沿用，否则取默认值。
 */
internal fun ProviderSetting.ApiKey.endpointFor(
    credential: ApiCredential,
    protocol: ApiProtocol,
): ProviderSetting {
    val url = protocolBaseUrl(protocol)
    return when (protocol) {
        ApiProtocol.CHAT_COMPLETIONS, ApiProtocol.RESPONSES -> ProviderSetting.OpenAI(
            id = id,
            enabled = enabled,
            name = name,
            models = models,
            quotaQuery = quotaQuery,
            customHeaders = customHeaders,
            apiKey = credential.apiKey,
            baseUrl = url,
            chatCompletionsPath = protocolPath(ApiProtocol.CHAT_COMPLETIONS),
            responsesPath = protocolPath(ApiProtocol.RESPONSES),
            useResponseApi = protocol == ApiProtocol.RESPONSES,
            includeHistoryReasoning = (this as? ProviderSetting.OpenAI)?.includeHistoryReasoning ?: true,
        )

        ApiProtocol.ANTHROPIC_MESSAGES -> ProviderSetting.Claude(
            id = id,
            enabled = enabled,
            name = name,
            models = models,
            quotaQuery = quotaQuery,
            customHeaders = customHeaders,
            apiKey = credential.apiKey,
            baseUrl = url,
            promptCaching = (this as? ProviderSetting.Claude)?.promptCaching ?: false,
            promptCacheTtl = (this as? ProviderSetting.Claude)?.promptCacheTtl
                ?: ClaudePromptCacheTtl.FIVE_MINUTES,
            messagesPath = protocolPath(ApiProtocol.ANTHROPIC_MESSAGES),
            useBearerAuth = credential.useBearerAuth ||
                (this as? ProviderSetting.Claude)?.useBearerAuth == true,
        )

        ApiProtocol.GEMINI_V1BETA -> ProviderSetting.Google(
            id = id,
            enabled = enabled,
            name = name,
            models = models,
            quotaQuery = (this as? ProviderSetting.Google)?.quotaQuery
                ?: QuotaQuery(headers = listOf(CustomHeader("x-goog-api-key", "{{apiKey}}"))),
            customHeaders = customHeaders,
            apiKey = credential.apiKey,
            baseUrl = url,
            vertexAI = false,
            useServiceAccount = false,
            useInteractionsApi = false,
        )
    }
}

/**
 * 按协议分发请求的 Provider。
 *
 * 每个方法先确定协议（模型指定 > 提供商默认），再从该协议的密钥里选一条，
 * 用 [endpointFor] 造出协议原生的设置，交给真正的 provider 实现。
 * 没有配置密钥（只有旧版 apiKey 字段）或所有密钥都用同一个协议、且模型没指定协议时，
 * 直接走原来的实现，行为和旧版本完全一致。
 */
internal class MultiProtocolProvider(
    private val manager: ProviderManager,
    private val keyRoulette: KeyRoulette,
) : Provider<ProviderSetting> {

    private data class Route(
        val provider: Provider<ProviderSetting>,
        val setting: ProviderSetting,
        val credential: ApiCredential?,
        val protocol: ApiProtocol,
    )

    /** "提供商 id:会话 id" -> 密钥 id，用于会话固定；只在内存里，进程重启后重新选 */
    private val pins = ConcurrentHashMap<String, Uuid>()
    private val rotation = AtomicInteger()

    /**
     * 每个协议各拉一次模型列表再合并，模型上记下它来自哪个协议。
     *
     * 这样同一个提供商下配了不同协议的密钥时，用户能看到所有密钥能拿到的模型，
     * 添加进来后请求也会自动走对应的密钥。
     */
    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> {
        val apiKey = providerSetting as? ProviderSetting.ApiKey
        if (apiKey == null || apiKey.credentials.isEmpty()) {
            val modelRoute = fallbackRoute(providerSetting)
            return modelRoute.provider.listModels(modelRoute.setting)
        }
        val merged = LinkedHashMap<String, Model>()
        var lastError: Throwable? = null
        for (protocol in apiKey.enabledProtocols()) {
            val credential = apiKey.credentialsFor(protocol).firstOrNull() ?: continue
            val modelRoute = route(apiKey, credential, protocol)
            val models = try {
                modelRoute.provider.listModels(modelRoute.setting)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 某个协议不支持列模型（比如中转站的 Messages 接口）时，其他协议的模型照常显示
                lastError = e
                continue
            }
            models.forEach { model ->
                merged.putIfAbsent(model.modelId, model.copy(apiProtocol = protocol))
            }
        }
        if (merged.isEmpty() && lastError != null) throw lastError!!
        return merged.values.toList()
    }

    override suspend fun getQuota(providerSetting: ProviderSetting): ProviderQuota? {
        val route = fallbackRoute(providerSetting)
        return route.provider.getQuota(route.setting)
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var last: Throwable? = null
        for (route in routes(providerSetting, params.model, params.sessionId)) {
            try {
                return route.provider.generateText(route.setting, messages, params)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!e.canSwitchCredential()) throw e
                last = e
                forgetPin(providerSetting, params.sessionId, route)
            }
        }
        throw last ?: IllegalStateException("No usable credential")
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        var last: Throwable? = null
        for (route in routes(providerSetting, params.model, params.sessionId)) {
            var emitted = false
            try {
                route.provider.streamText(route.setting, messages, params).collect { chunk ->
                    emitted = true
                    emit(chunk)
                }
                return@flow
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 已经开始输出就不能换密钥重来：会重复计费，工具调用也可能重复执行
                if (emitted || !e.canSwitchCredential()) throw e
                last = e
                forgetPin(providerSetting, params.sessionId, route)
            }
        }
        throw last ?: IllegalStateException("No usable credential")
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult = fallbackRoute(providerSetting).let {
        it.provider.generateEmbedding(it.setting, params)
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = imageRoute(providerSetting).let {
        it.provider.generateImage(it.setting, params)
    }

    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
    ): Flow<ImageGenerationItem> = imageRoute(providerSetting).let {
        it.provider.editImage(it.setting, params)
    }

    /** 聊天请求：协议由模型决定，密钥按轮换策略有序，失败时依次尝试后面的 */
    private fun routes(
        providerSetting: ProviderSetting,
        model: Model?,
        sessionId: String?,
    ): List<Route> {
        val apiKey = providerSetting as? ProviderSetting.ApiKey ?: return listOf(legacyRoute(providerSetting))
        if (apiKey.credentials.isEmpty()) return listOf(legacyRoute(providerSetting))

        val protocol = model?.preferredProtocol(apiKey) ?: apiKey.defaultProtocol()
        val all = apiKey.credentialsFor(protocol)
        if (all.isEmpty()) {
            val available = apiKey.enabledProtocols().joinToString(", ") { it.displayName() }
            error(
                "No ${protocol.displayName()} credential for this provider; " +
                    "configured protocols: ${available.ifEmpty { "none" }}. " +
                    "Add a ${protocol.displayName()} key to this provider."
            )
        }
        val first = pickPrimary(apiKey, all, sessionId)
        return (listOf(first) + all.filter { it.id != first.id }).map { route(apiKey, it, protocol) }
    }

    /** 不需要模型上下文的操作（查额度）：用第一条启用密钥所在的协议 */
    private fun fallbackRoute(providerSetting: ProviderSetting): Route {
        val apiKey = providerSetting as? ProviderSetting.ApiKey
            ?: return legacyRoute(providerSetting)
        if (apiKey.credentials.isEmpty()) return legacyRoute(providerSetting)
        val protocol = apiKey.defaultProtocol()
        val credential = apiKey.credentialsFor(protocol).firstOrNull()
            ?: return legacyRoute(providerSetting)
        return route(apiKey, credential, protocol)
    }

    /** 图片和向量接口是 OpenAI 形状的，优先用 Chat Completions 的密钥 */
    private fun imageRoute(providerSetting: ProviderSetting): Route {
        val apiKey = providerSetting as? ProviderSetting.ApiKey
            ?: return legacyRoute(providerSetting)
        if (apiKey.credentials.isEmpty()) return legacyRoute(providerSetting)
        val protocol = listOf(ApiProtocol.CHAT_COMPLETIONS, ApiProtocol.RESPONSES)
            .firstOrNull { apiKey.credentialsFor(it).isNotEmpty() }
            ?: return fallbackRoute(providerSetting)
        return route(apiKey, apiKey.credentialsFor(protocol).first(), protocol)
    }

    private fun pickPrimary(
        apiKey: ProviderSetting.ApiKey,
        candidates: List<ApiCredential>,
        sessionId: String?,
    ): ApiCredential {
        val pinKey = pinKey(apiKey, sessionId)
        // 已固定的会话优先，固定关系不复存在时重新挑
        if (apiKey.keyRotation == KeyRotation.CONVERSATION_FIXED) {
            pins[pinKey]?.let { pinned ->
                candidates.firstOrNull { it.id == pinned }?.let { return it }
            }
        }
        return when (apiKey.keyRotation) {
            KeyRotation.ALWAYS_FIRST -> candidates.first()

            // 交给 provider 自己的 LRU 轮换选一条，选出哪条就固定用哪条
            KeyRotation.PER_REQUEST -> {
                val keys = candidates.joinToString("\n") { it.apiKey }
                val picked = keyRoulette.next(keys, apiKey.id.toString())
                candidates.firstOrNull { it.apiKey == picked }
                    ?: candidates[rotation.getAndIncrement().mod(candidates.size)]
            }

            KeyRotation.CONVERSATION_FIXED -> {
                // 会话会一直累积，固定关系只在内存里有意义，攒多了整体丢掉重新选
                if (pins.size >= MAX_PINS) pins.clear()
                candidates.first().also { pins[pinKey] = it.id }
            }
        }
    }

    private fun route(
        apiKey: ProviderSetting.ApiKey,
        credential: ApiCredential,
        protocol: ApiProtocol,
    ): Route {
        val endpoint = apiKey.endpointFor(credential, protocol)
        return Route(manager.concreteProvider(endpoint), endpoint, credential, protocol)
    }

    private fun legacyRoute(providerSetting: ProviderSetting): Route = Route(
        manager.concreteProvider(providerSetting),
        providerSetting,
        null,
        (providerSetting as? ProviderSetting.ApiKey)?.baseProtocol ?: ApiProtocol.CHAT_COMPLETIONS,
    )

    private fun forgetPin(providerSetting: ProviderSetting, sessionId: String?, route: Route) {
        val apiKey = providerSetting as? ProviderSetting.ApiKey ?: return
        if (apiKey.keyRotation == KeyRotation.PER_REQUEST) return
        val credential = route.credential ?: return
        pins.remove(pinKey(apiKey, sessionId), credential.id)
    }

    private fun pinKey(apiKey: ProviderSetting.ApiKey, sessionId: String?) =
        "${apiKey.id}:${sessionId.orEmpty()}"
}

/** 只有「换个密钥可能就好了」的 HTTP 失败才切换：鉴权、欠费、限流、服务端临时错误 */
private fun Throwable.canSwitchCredential(): Boolean =
    this is ProviderHttpException && isCredentialFailure

private const val MAX_PINS = 256
