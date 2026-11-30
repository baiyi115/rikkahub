package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ApiProtocol
import me.rerere.ai.provider.ProviderSetting

/**
 * 把旧版「一个字段里用空格/逗号塞多个 key」的写法，落成结构化的凭据列表。
 *
 * 只在还没有凭据时派生，派生后清空旧字段：用户把密钥全删掉以后不会又冒出来。
 * 派生结果随下一次保存写回设置，不需要单独的数据迁移；备份里带过来的旧格式也走这里。
 */
internal fun Settings.withMaterializedCredentials(): Settings = copy(
    providers = providers.map { provider ->
        (provider as? ProviderSetting.ApiKey)?.materialized() ?: provider
    },
)

private fun ProviderSetting.ApiKey.materialized(): ProviderSetting.ApiKey {
    val synced = syncLegacyProtocol()
    val current = if (synced.credentials.isNotEmpty()) {
        synced.credentials
    } else {
        synced.effectiveCredentials()
    }
    if (current.isEmpty()) return synced
    // 协议固定写在每条密钥上：界面上不再有「跟随提供商」这一层，旧数据也在这里补齐
    val filled = current.map { credential ->
        if (credential.protocol == null) credential.copy(protocol = synced.baseProtocol) else credential
    }
    return synced.withCredentials(filled).withApiKey("")
}

/**
 * 旧版 OpenAI 的 useResponseApi 是协议的唯一来源。
 *
 * 构造时默认值已经按它算过 baseProtocol，这里只兜住 copy(useResponseApi = ...) 这类没重新计算的路径。
 */
private fun ProviderSetting.ApiKey.syncLegacyProtocol(): ProviderSetting.ApiKey {
    val openAI = this as? ProviderSetting.OpenAI ?: return this
    if (openAI.credentials.isNotEmpty() || !openAI.useResponseApi) return openAI
    if (openAI.baseProtocol == ApiProtocol.RESPONSES) return openAI
    return openAI.copy(baseProtocol = ApiProtocol.RESPONSES)
}
