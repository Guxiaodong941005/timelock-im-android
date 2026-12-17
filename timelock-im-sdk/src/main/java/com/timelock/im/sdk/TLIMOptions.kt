package com.timelock.im.sdk

/**
 * 自研 IM SDK 初始化配置（对标环信 EMOptions）。
 * 默认环境与 iOS `TLAccessConfig` / `URLMacros.h` 保持一致。
 */
data class TLIMOptions @JvmOverloads constructor(
    /** REST 服务根地址，如 http://127.0.0.1:8091 或 https://im.example.com */
    val baseUrl: String = DEFAULT_DEV_BASE_URL,
    /** 自定义 WebSocket 地址；留空时自动由 baseUrl 推导为 ws(s)://<host>/server/im-ws */
    val customWsUrl: String? = null,
    /** REST 响应 AES-128-ECB 解密密钥（与服务端/iOS 一致） */
    val aesKey: String = DEFAULT_AES_KEY,
    /** 是否启用自研 IM（灰度开关，对应 iOS kEnableSelfIM） */
    val enableSelfIM: Boolean = true,
    /** 是否在进后台 3 秒宽限期后主动断开长连接，以便服务端转走离线推送 */
    val disconnectInBackground: Boolean = true,
    /** 是否输出协议元信息调试日志（不打印 token 或聊天明文） */
    val enableDebugLog: Boolean = false,
    /** App 版本号，透传至 HTTP sysVersion Header 与 WS AUTH 载荷 */
    val appVersion: String = "6.2.0",
    /** 平台标识，默认 Android */
    val platform: String = "Android",
    /** 业务侧自定义 Token 刷新器，当 WS 收到 1004/401 时触发 */
    val tokenRefreshHandler: TLIMTokenRefreshHandler? = null
) {
    fun resolveWebSocketUrl(): String {
        val manual = customWsUrl?.trim().orEmpty()
        if (manual.isNotEmpty()) return manual
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return ""
        val scheme = if (base.startsWith("https://", ignoreCase = true)) "wss" else "ws"
        val hostPart = base
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("HTTPS://")
            .removePrefix("HTTP://")
            .trimEnd('/')
        return "$scheme://$hostPart/server/im-ws"
    }

    companion object {
        const val DEFAULT_DEV_BASE_URL = "http://127.0.0.1:8091"
        const val DEFAULT_PROD_BASE_URL = "https://im.example.com"
        const val DEFAULT_AES_KEY = "CHANGE_ME_16BYTE"
    }
}

/**
 * 鉴权 1004/401 时的外部 Token 刷新回调接口。
 */
fun interface TLIMTokenRefreshHandler {
    fun refreshToken(callback: (success: Boolean, newToken: String?) -> Unit)
}
