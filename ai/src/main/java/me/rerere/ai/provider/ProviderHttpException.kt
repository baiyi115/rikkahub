package me.rerere.ai.provider

import okhttp3.Response

/**
 * 提供商返回了非 2xx 响应。
 *
 * 保留状态码是为了让多密钥分发层能区分「密钥失效/限流」和「请求本身有问题」：
 * 前者可以换一条密钥重试，后者换多少次都没用。
 */
class ProviderHttpException(
    val code: Int,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    /** 换一条密钥有意义的失败：鉴权、欠费、限流、服务端临时错误 */
    val isCredentialFailure: Boolean
        get() = code in 400..599 && code !in NON_CREDENTIAL_CODES

    private companion object {
        // 400 参数错误、404 地址错误、422 语义错误：换密钥不会好
        val NON_CREDENTIAL_CODES = setOf(400, 404, 405, 406, 415, 422)
    }
}

/**
 * SSE 的 onFailure 只给到 response，抛出的异常里没有状态码。
 * 补一个带状态码的异常，多密钥分发层才能判断能不能换密钥重试。
 */
internal fun Throwable?.withHttpStatus(response: Response?): Throwable? {
    val failed = response?.takeIf { !it.isSuccessful } ?: return this
    val message = this?.message?.takeIf { it.isNotBlank() } ?: "HTTP ${failed.code}"
    return ProviderHttpException(failed.code, message, this)
}
