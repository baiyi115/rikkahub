package me.rerere.ai.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

fun ApiProtocol.displayName(): String = when (this) {
    ApiProtocol.CHAT_COMPLETIONS -> "Chat Completions"
    ApiProtocol.RESPONSES -> "Responses"
    ApiProtocol.ANTHROPIC_MESSAGES -> "Messages"
    ApiProtocol.GEMINI_V1BETA -> "Gemini v1beta"
}

/**
 * 协议的显示名，带上提供商上下文。
 *
 * Vertex AI 上的 Gemini 和 AI Studio 的 Gemini 请求体一样、地址和鉴权不同，
 * 标成 `Gemini (Vertex AI)` 免得用户以为一条密钥能两边通用。
 */
fun ApiProtocol.displayName(provider: ProviderSetting?): String =
    if (this == ApiProtocol.GEMINI_V1BETA && (provider as? ProviderSetting.Google)?.vertexAI == true) {
        "Gemini (Vertex AI)"
    } else {
        displayName()
    }

/** 某协议下可用的密钥，按配置顺序；没有单独写协议的密钥跟随 [ProviderSetting.ApiKey.baseProtocol] */
internal fun ProviderSetting.ApiKey.credentialsFor(protocol: ApiProtocol): List<ApiCredential> =
    effectiveCredentials().filter { it.enabled && (it.protocol ?: baseProtocol) == protocol }

/**
 * 模型是从哪条密钥的模型列表里加进来的。
 *
 * 密钥被删掉或改成别的密钥后返回 null，界面据此提示「密钥已删除」。
 */
fun Model.boundCredential(provider: ProviderSetting?): ApiCredential? {
    val apiKey = provider as? ProviderSetting.ApiKey ?: return null
    val credentialId = apiCredentialId ?: return null
    return apiKey.effectiveCredentials().firstOrNull { it.id == credentialId }
}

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
            // Vertex AI 的地址由 project/location 拼出来，baseUrl 不参与，别给它补 /v1beta
            if ((this as? ProviderSetting.Google)?.vertexAI == true) return fallback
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

        ApiProtocol.GEMINI_V1BETA -> {
            // Vertex AI 的地址、鉴权和区域都在 GoogleProvider 里按这些字段拼，
            // 换了密钥也不能把它们丢掉，否则 Vertex 的密钥会被当成 AI Studio 的请求发出去
            val google = this as? ProviderSetting.Google
            ProviderSetting.Google(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                quotaQuery = google?.quotaQuery
                    ?: QuotaQuery(headers = listOf(CustomHeader("x-goog-api-key", "{{apiKey}}"))),
                customHeaders = customHeaders,
                apiKey = credential.apiKey,
                baseUrl = url,
                vertexAI = google?.vertexAI ?: false,
                useServiceAccount = google?.useServiceAccount ?: false,
                privateKey = google?.privateKey.orEmpty(),
                serviceAccountEmail = google?.serviceAccountEmail.orEmpty(),
                location = google?.location?.takeIf { it.isNotBlank() } ?: "us-central1",
                projectId = google?.projectId.orEmpty(),
                useInteractionsApi = google?.useInteractionsApi ?: false,
            )
        }
    }
}

/**
 * 按协议分发请求的 Provider。
 *
 * 每个方法先确定协议（模型绑定的密钥 > 模型指定的协议 > 第一条启用密钥的协议），再从该协议的密钥里
 * 按「模型绑定的密钥 > 这个会话上次成功的密钥 > 配置顺序」尝试，用 [endpointFor] 造出协议原生的设置，
 * 交给真正的 provider 实现。
 * 没有结构化密钥（只有旧版 apiKey 字段）时直接走原来的实现，行为和旧版本完全一致。
 */
internal class MultiProtocolProvider(
    private val manager: ProviderManager,
) : Provider<ProviderSetting> {

    private data class Route(
        val provider: Provider<ProviderSetting>,
        val setting: ProviderSetting,
        val credential: ApiCredential?,
        val protocol: ApiProtocol,
    )

    /** "提供商 id:会话 id" -> 上次成功的密钥 id；只在内存里，进程重启后重新选 */
    private val pins = ConcurrentHashMap<String, Uuid>()

    /**
     * 每条启用的密钥各拉一次模型列表，模型上记下它来自哪条密钥和哪个协议。
     *
     * 这样同一个提供商下配了不同协议的密钥时，用户能看到所有密钥能拿到的模型，
     * 而且同一个模型 ID 由不同协议的密钥返回时会各出现一条，添加进来后请求也走对应的密钥。
     * 协议相同的多条密钥返回同一个模型时只保留先出现的那条，避免密钥轮换时列表重复。
     */
    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> {
        val apiKey = providerSetting as? ProviderSetting.ApiKey
        val credentials = apiKey?.effectiveCredentials()?.filter { it.enabled }.orEmpty()
        if (apiKey == null || credentials.isEmpty()) {
            val modelRoute = fallbackRoute(providerSetting)
            return modelRoute.provider.listModels(modelRoute.setting)
        }
        val result = ArrayList<Model>()
        val seen = HashSet<Pair<ApiProtocol, String>>()
        var lastError: Throwable? = null
        var succeeded = false
        for (credential in credentials) {
            val protocol = credential.protocol ?: apiKey.baseProtocol
            val modelRoute = route(apiKey, credential, protocol)
            val models = try {
                modelRoute.provider.listModels(modelRoute.setting)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 某条密钥不支持列模型（比如中转站的 Messages 接口）时，其他密钥的模型照常显示
                lastError = e
                continue
            }
            succeeded = true
            models.forEach { model ->
                if (!seen.add(protocol to model.modelId)) return@forEach
                result += model.copy(apiProtocol = protocol, apiCredentialId = credential.id)
            }
        }
        if (!succeeded && lastError != null) throw lastError!!
        return result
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
                val result = route.provider.generateText(route.setting, messages, params)
                rememberPin(providerSetting, params.sessionId, route)
                return result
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
                rememberPin(providerSetting, params.sessionId, route)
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

    /**
     * 聊天请求：协议由模型决定，密钥按「模型绑定的密钥 > 这个会话上次成功的密钥 > 配置顺序」尝试，
     * 失败时换下一条同协议的密钥。
     */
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
            // 模型是从某条密钥加进来的，但那条密钥被删了或改了协议：说清楚，别让人以为密钥没配
            val boundHint = model?.apiCredentialId
                ?.let { id -> apiKey.effectiveCredentials().firstOrNull { it.id == id } }
                ?.displayName
                ?.let { "; the key \"$it\" this model was added from no longer uses ${protocol.displayName()}" }
                .orEmpty()
            error(
                "No ${protocol.displayName()} credential for this provider$boundHint; " +
                    "configured protocols: ${available.ifEmpty { "none" }}. " +
                    "Add a ${protocol.displayName()} key to this provider."
            )
        }
        // 模型绑定的密钥排最前：从哪条密钥加进来的模型就从哪条密钥请求
        val bound = model?.apiCredentialId?.let { id -> all.firstOrNull { it.id == id } }
        // 没有绑定时用这个会话上次成功的密钥：换过密钥的会话不会每次都先撞失效的那条
        val preferred = bound ?: pins[pinKey(apiKey, sessionId)]?.let { id -> all.firstOrNull { it.id == id } }
        val ordered = if (preferred != null) {
            all.sortedByDescending { it.id == preferred.id }
        } else {
            all
        }
        return ordered.map { route(apiKey, it, protocol) }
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

    /** 记住这个会话成功的密钥，后续请求从它开始；会话会一直累积，攒多了整体丢掉 */
    private fun rememberPin(providerSetting: ProviderSetting, sessionId: String?, route: Route) {
        val apiKey = providerSetting as? ProviderSetting.ApiKey ?: return
        val credential = route.credential ?: return
        if (pins.size >= MAX_PINS) pins.clear()
        pins[pinKey(apiKey, sessionId)] = credential.id
    }

    private fun forgetPin(providerSetting: ProviderSetting, sessionId: String?, route: Route) {
        val apiKey = providerSetting as? ProviderSetting.ApiKey ?: return
        val credential = route.credential ?: return
        pins.remove(pinKey(apiKey, sessionId), credential.id)
    }

    private fun pinKey(apiKey: ProviderSetting.ApiKey, sessionId: String?) =
        "${apiKey.id}:${sessionId.orEmpty()}"
}

/** 只有「换个密钥可能就好了」的 HTTP 失败才切换：鉴权、欠费、限流、服务端临时错误 */
private fun Throwable.canSwitchCredential(): Boolean {
    val code = (this as? HttpException)?.statusCode ?: return false
    return code in 400..599 && code !in NON_CREDENTIAL_CODES
}

// 400 参数错误、404 地址错误、405/406/415 方法或格式不对、422 语义错误：换密钥不会好
private val NON_CREDENTIAL_CODES = setOf(400, 404, 405, 406, 415, 422)

private const val MAX_PINS = 256
