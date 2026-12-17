package com.timelock.im.sdk.listener

import com.timelock.im.sdk.network.TLIMSocketState

/**
 * 长连接状态监听（对标环信 EMConnectionListener）。
 */
interface TLIMConnectionListener {
    /** 连接并鉴权成功 */
    fun onConnected() {}

    /** 连接断开 */
    fun onDisconnected(errorCode: Int, reason: String?) {}

    /** 连接底层细粒度状态变更 */
    fun onSocketStateChanged(state: TLIMSocketState) {}

    /** Token 过期或刷新失败，需要宿主重新登录 */
    fun onTokenExpired(code: Int, message: String?) {}

    /** 账号在其他设备登录被踢下线 (cmd=1005) */
    fun onKickedByOtherDevice(message: String?) {}
}
