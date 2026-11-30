package me.rerere.ai.provider

import androidx.compose.runtime.Composable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.uuid.Uuid

/** 账号登录得到的 OAuth 凭据 */
@Serializable
data class OAuthCredential(
    val accessToken: String,
    val refreshToken: String? = null,
    // access token 过期时间（毫秒时间戳），0 表示未知
    val expiresAt: Long = 0L,
    // 厂商侧的账号/工作区 ID，ChatGPT 请求需要带上
    val accountId: String? = null,
    // 以下仅用于界面展示
    val email: String? = null,
    val plan: String? = null,
) {
    override fun toString(): String =
        "OAuthCredential(accessToken=${accessToken.masked()}, refreshToken=${refreshToken?.masked()}, " +
            "expiresAt=$expiresAt, accountId=$accountId, email=$email, plan=$plan)"

    private fun String.masked(): String = if (length <= 8) "***" else "${take(4)}***${takeLast(4)}"
}

@Serializable
enum class ClaudePromptCacheTtl(val apiValue: String?) {
    @SerialName("5m")
    FIVE_MINUTES(null),

    @SerialName("1h")
    ONE_HOUR("1h")
}

/**
 * 一次请求使用的协议形状。
 *
 * 四种协议在地址、鉴权头、请求体、响应体和流式事件上都不同，不能只靠换请求头切换。
 */
@Serializable
enum class ApiProtocol {
    @SerialName("chat")
    CHAT_COMPLETIONS,

    @SerialName("responses")
    RESPONSES,

    @SerialName("anthropic")
    ANTHROPIC_MESSAGES,

    @SerialName("gemini")
    GEMINI_V1BETA,
}

/** 同一提供商下多个密钥之间怎么选。 */
@Serializable
enum class KeyRotation {
    /** 一个会话固定用一个密钥，请求失败才换下一个：提示词缓存最稳 */
    CONVERSATION_FIXED,

    /** 每次请求按最近最少使用轮换 */
    PER_REQUEST,

    /** 始终用第一个可用密钥，失败才换 */
    ALWAYS_FIRST,
}

/**
 * 提供商下的一条密钥。
 *
 * [protocol] 为空表示跟随提供商的 [ProviderSetting.ApiKey.baseProtocol]，
 * 这样同一个提供商的普通多密钥（同一协议轮换）不需要给每条密钥都写协议。
 */
@Serializable
data class ApiCredential(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val apiKey: String = "",
    val protocol: ApiProtocol? = null,
    val enabled: Boolean = true,
    /** 仅 Anthropic Messages 使用：为 true 时发 Authorization: Bearer，而不是 x-api-key */
    val useBearerAuth: Boolean = false,
) {
    val maskedKey: String
        get() = if (apiKey.length <= 8) "••••••" else "${apiKey.take(4)}…${apiKey.takeLast(4)}"

    /** 界面上显示的名称，没填备注时用脱敏后的密钥 */
    val displayName: String
        get() = name.ifBlank { maskedKey }

    override fun toString(): String =
        "ApiCredential(name=$name, apiKey=$maskedKey, protocol=$protocol, enabled=$enabled)"
}

/**
 * 是否支持模型内置联网搜索（[BuiltInTools.Search]）。
 *
 * OpenAI 兼容提供商只有 Responses API 有 `web_search` 工具，Chat Completions 没有。
 */
val ProviderSetting.supportsBuiltInSearch: Boolean
    get() = when (this) {
        // Claude/Google 自己没有这条限制，它们的默认协议不是 Chat Completions
        is ProviderSetting.ApiKey -> baseProtocol != ApiProtocol.CHAT_COMPLETIONS
        is ProviderSetting.Account -> true
    }

/**
 * 模型实际使用的协议：模型自己指定的优先；模型要用内置搜索但没有指定协议时，
 * 如果这个提供商下有 Responses 密钥就用 Responses，否则用提供商默认协议。
 */
fun Model.preferredProtocol(provider: ProviderSetting?): ApiProtocol {
    val apiKey = provider as? ProviderSetting.ApiKey
    apiProtocol?.let { return it }
    if (apiKey == null) {
        return when (provider) {
            is ProviderSetting.Claude -> ApiProtocol.ANTHROPIC_MESSAGES
            is ProviderSetting.Google -> ApiProtocol.GEMINI_V1BETA
            else -> ApiProtocol.CHAT_COMPLETIONS
        }
    }
    val defaultProtocol = apiKey.defaultProtocol()
    val wantsWebSearch = BuiltInTools.Search in tools
    if (wantsWebSearch &&
        defaultProtocol == ApiProtocol.CHAT_COMPLETIONS &&
        apiKey.credentialsFor(ApiProtocol.RESPONSES).isNotEmpty()
    ) {
        return ApiProtocol.RESPONSES
    }
    return defaultProtocol
}

@Serializable
sealed class ProviderSetting {
    abstract val id: Uuid
    abstract val enabled: Boolean
    abstract val name: String
    abstract val models: List<Model>
    abstract val customHeaders: List<CustomHeader>

    abstract val builtIn: Boolean
    abstract val description:
        @Composable()
        () -> Unit
    abstract val shortDescription:
        @Composable()
        () -> Unit

    fun addModel(model: Model): ProviderSetting = copyProvider(models = models + model)

    fun editModel(model: Model): ProviderSetting =
        copyProvider(models = models.map { if (it.id == model.id) model.copy() else it })

    fun delModel(model: Model): ProviderSetting = copyProvider(models = models.filter { it.id != model.id })

    fun moveMove(from: Int, to: Int): ProviderSetting =
        copyProvider(models = models.toMutableList().apply { add(to, removeAt(from)) })

    abstract fun copyProvider(
        id: Uuid = this.id,
        enabled: Boolean = this.enabled,
        name: String = this.name,
        models: List<Model> = this.models,
        customHeaders: List<CustomHeader> = this.customHeaders,
        builtIn: Boolean = this.builtIn,
        description: @Composable (() -> Unit) = this.description,
        shortDescription: @Composable (() -> Unit) = this.shortDescription,
    ): ProviderSetting

    @Serializable
    @SerialName("openai")
    data class OpenAI(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "OpenAI",
        override var models: List<Model> = emptyList(),
        override val quotaQuery: QuotaQuery = QuotaQuery(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        @Transient override val description: @Composable (() -> Unit) = {},
        @Transient override val shortDescription: @Composable (() -> Unit) = {},
        override var apiKey: String = "",
        override var baseUrl: String = "https://api.openai.com/v1",
        var chatCompletionsPath: String = "/chat/completions",
        // 旧字段，只用于迁移；解析时以 baseProtocol 为准
        var useResponseApi: Boolean = false,
        var includeHistoryReasoning: Boolean = true,
        var responsesPath: String = "/responses",
        override val credentials: List<ApiCredential> = emptyList(),
        override val baseProtocol: ApiProtocol =
            if (useResponseApi) ApiProtocol.RESPONSES else ApiProtocol.CHAT_COMPLETIONS,
        override val protocolBaseUrls: Map<ApiProtocol, String> = emptyMap(),
        override val protocolPaths: Map<ApiProtocol, String> = emptyMap(),
        override val keyRotation: KeyRotation = KeyRotation.CONVERSATION_FIXED,
    ) : ApiKey() {
        override fun withQuotaQuery(query: QuotaQuery): ApiKey = copy(quotaQuery = query)

        override fun withCredentials(credentials: List<ApiCredential>): ApiKey = copy(credentials = credentials)

        override fun withApiKey(apiKey: String): ApiKey = copy(apiKey = apiKey)

        override fun withBaseProtocol(protocol: ApiProtocol): ApiKey = copy(baseProtocol = protocol)

        override fun withProtocolBaseUrls(urls: Map<ApiProtocol, String>): ApiKey =
            copy(protocolBaseUrls = urls)

        override fun withKeyRotation(rotation: KeyRotation): ApiKey = copy(keyRotation = rotation)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            description: @Composable (() -> Unit),
            shortDescription: @Composable (() -> Unit),
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                description = description,
                shortDescription = shortDescription
            )
        }
    }

    @Serializable
    @SerialName("google")
    data class Google(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "Google",
        override var models: List<Model> = emptyList(),
        override val quotaQuery: QuotaQuery =
            QuotaQuery(headers = listOf(CustomHeader("x-goog-api-key", "{{apiKey}}"))),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        @Transient override val description: @Composable (() -> Unit) = {},
        @Transient override val shortDescription: @Composable (() -> Unit) = {},
        override var apiKey: String = "",
        override var baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
        var vertexAI: Boolean = false,
        var useServiceAccount: Boolean = false,
        var privateKey: String = "", // only for vertex AI service account
        var serviceAccountEmail: String = "", // only for vertex AI service account
        var location: String = "us-central1", // only for vertex AI service account
        var projectId: String = "", // only for vertex AI service account
        var useInteractionsApi: Boolean = false, // vertex AI: service account + global/us/eu location only
        override val credentials: List<ApiCredential> = emptyList(),
        override val baseProtocol: ApiProtocol = ApiProtocol.GEMINI_V1BETA,
        override val protocolBaseUrls: Map<ApiProtocol, String> = emptyMap(),
        override val protocolPaths: Map<ApiProtocol, String> = emptyMap(),
        override val keyRotation: KeyRotation = KeyRotation.CONVERSATION_FIXED,
    ) : ApiKey() {
        override fun withQuotaQuery(query: QuotaQuery): ApiKey = copy(quotaQuery = query)

        override fun withCredentials(credentials: List<ApiCredential>): ApiKey = copy(credentials = credentials)

        override fun withApiKey(apiKey: String): ApiKey = copy(apiKey = apiKey)

        override fun withBaseProtocol(protocol: ApiProtocol): ApiKey = copy(baseProtocol = protocol)

        override fun withProtocolBaseUrls(urls: Map<ApiProtocol, String>): ApiKey =
            copy(protocolBaseUrls = urls)

        override fun withKeyRotation(rotation: KeyRotation): ApiKey = copy(keyRotation = rotation)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            description: @Composable (() -> Unit),
            shortDescription: @Composable (() -> Unit),
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                description = description,
                shortDescription = shortDescription,
            )
        }
    }

    @Serializable
    @SerialName("claude")
    data class Claude(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "Claude",
        override var models: List<Model> = emptyList(),
        override val quotaQuery: QuotaQuery = QuotaQuery(headers = listOf(CustomHeader("x-api-key", "{{apiKey}}"))),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        @Transient override val description: @Composable (() -> Unit) = {},
        @Transient override val shortDescription: @Composable (() -> Unit) = {},
        override var apiKey: String = "",
        override var baseUrl: String = "https://api.anthropic.com/v1",
        var promptCaching: Boolean = false,
        var promptCacheTtl: ClaudePromptCacheTtl = ClaudePromptCacheTtl.FIVE_MINUTES,
        /** Messages 的路径，部分中转站不在 /v1 下 */
        var messagesPath: String = "/messages",
        /** 用 Authorization: Bearer 代替 x-api-key；部分中转站只认其中一种 */
        var useBearerAuth: Boolean = false,
        override val credentials: List<ApiCredential> = emptyList(),
        override val baseProtocol: ApiProtocol = ApiProtocol.ANTHROPIC_MESSAGES,
        override val protocolBaseUrls: Map<ApiProtocol, String> = emptyMap(),
        override val protocolPaths: Map<ApiProtocol, String> = emptyMap(),
        override val keyRotation: KeyRotation = KeyRotation.CONVERSATION_FIXED,
    ) : ApiKey() {
        override fun withQuotaQuery(query: QuotaQuery): ApiKey = copy(quotaQuery = query)

        override fun withCredentials(credentials: List<ApiCredential>): ApiKey = copy(credentials = credentials)

        override fun withApiKey(apiKey: String): ApiKey = copy(apiKey = apiKey)

        override fun withBaseProtocol(protocol: ApiProtocol): ApiKey = copy(baseProtocol = protocol)

        override fun withProtocolBaseUrls(urls: Map<ApiProtocol, String>): ApiKey =
            copy(protocolBaseUrls = urls)

        override fun withKeyRotation(rotation: KeyRotation): ApiKey = copy(keyRotation = rotation)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            description: @Composable (() -> Unit),
            shortDescription: @Composable (() -> Unit),
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                description = description,
                shortDescription = shortDescription,
            )
        }
    }

    /** 用 API Key 鉴权、地址可以自填的提供商 */
    @Serializable
    sealed class ApiKey : ProviderSetting() {
        abstract val apiKey: String
        abstract val baseUrl: String

        /** 用户自定义的额度查询 */
        abstract val quotaQuery: QuotaQuery

        /** 这个提供商下配置的密钥；为空时退回 [apiKey]，与旧版行为一致 */
        abstract val credentials: List<ApiCredential>

        /** 没写协议的密钥用它；也是模型的默认协议 */
        abstract val baseProtocol: ApiProtocol

        /** 协议对应的地址，缺省回落到 [baseUrl]（Gemini 会自动补 /v1beta） */
        abstract val protocolBaseUrls: Map<ApiProtocol, String>

        /** 协议对应的路径，缺省用各协议的标准路径 */
        abstract val protocolPaths: Map<ApiProtocol, String>

        /** 多密钥之间怎么选 */
        abstract val keyRotation: KeyRotation

        abstract fun withQuotaQuery(query: QuotaQuery): ApiKey

        abstract fun withCredentials(credentials: List<ApiCredential>): ApiKey

        /** 旧版单字段密钥；迁移成 [credentials] 后会被清空 */
        abstract fun withApiKey(apiKey: String): ApiKey

        abstract fun withBaseProtocol(protocol: ApiProtocol): ApiKey

        abstract fun withProtocolBaseUrls(urls: Map<ApiProtocol, String>): ApiKey

        abstract fun withKeyRotation(rotation: KeyRotation): ApiKey

        /** 实际可用的密钥：有配好的就用配好的，否则把旧版 apiKey 拆成一条 */
        fun effectiveCredentials(): List<ApiCredential> {
            if (credentials.isNotEmpty()) {
                return credentials.filter { it.apiKey.isNotBlank() }
            }
            return apiKey.split(LEGACY_KEY_SEPARATOR)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .map { ApiCredential(apiKey = it, protocol = null) }
        }
    }

    /**
     * 绑定官方账号的提供商。
     *
     * 没有 baseUrl 和 apiKey：请求地址由具体类型写死，凭据只能通过账号登录获得，保证 token
     * 不会被发到第三方地址。凭据由 app 层的账号管理负责登录、刷新和写回，界面编辑不应改动它。
     */
    @Serializable
    sealed class Account : ProviderSetting() {
        /** 未登录时为 null */
        abstract val credential: OAuthCredential?

        abstract fun withCredential(credential: OAuthCredential?): Account
    }

    @Serializable
    @SerialName("chatgpt")
    data class ChatGPT(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "ChatGPT",
        override val models: List<Model> = emptyList(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        @Transient override val description: @Composable (() -> Unit) = {},
        @Transient override val shortDescription: @Composable (() -> Unit) = {},
        override val credential: OAuthCredential? = null,
    ) : Account() {
        override fun withCredential(credential: OAuthCredential?): Account = copy(credential = credential)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            description: @Composable (() -> Unit),
            shortDescription: @Composable (() -> Unit),
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                description = description,
                shortDescription = shortDescription,
            )
        }
    }

    @Serializable
    @SerialName("grok")
    data class Grok(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "Grok",
        override val models: List<Model> = emptyList(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        @Transient override val description: @Composable (() -> Unit) = {},
        @Transient override val shortDescription: @Composable (() -> Unit) = {},
        override val credential: OAuthCredential? = null,
    ) : Account() {
        override fun withCredential(credential: OAuthCredential?): Account = copy(credential = credential)

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            description: @Composable (() -> Unit),
            shortDescription: @Composable (() -> Unit),
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                description = description,
                shortDescription = shortDescription,
            )
        }
    }

    companion object {
        val Types by lazy {
            listOf(
                OpenAI::class,
                Google::class,
                Claude::class,
            )
        }
    }
}

/** 旧版把多个 key 用空格、换行或逗号写在一个字段里，与 KeyRoulette 的拆分规则一致 */
internal val LEGACY_KEY_SEPARATOR = Regex("[\\s,]+")
