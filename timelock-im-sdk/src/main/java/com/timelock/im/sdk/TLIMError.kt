package com.timelock.im.sdk

/**
 * 自研 IM 错误码定义（对标环信 EMError，同时保留服务端协议原码）。
 */
object TLIMError {
    const val SUCCESS = 0
    const val REST_SUCCESS = 10000

    // 协议与鉴权
    const val UNAUTHORIZED = 401
    const val BAD_REQUEST = 400
    const val FORBIDDEN = 403
    const val NOT_FOUND = 404
    const val AUTH_FAIL = 1004
    const val KICKED_BY_OTHER_DEVICE = 1005

    // 本地/网络错误
    const val GENERAL_ERROR = -1
    const val NOT_LOGGED_IN = -1001
    const val NETWORK_DISCONNECTED = -1002
    const val REQUEST_TIMEOUT = -1003
    const val SERIALIZE_ERROR = -1004
    const val MEDIA_UPLOAD_ERROR = -1005
    const val REVOKE_EXPIRED = -1006
    const val MESSAGE_DELETED = -1007
    const val MESSAGE_IN_FLIGHT = -1008
    const val SESSION_CHANGED = -1009
    const val STORAGE_ERROR = -1010

    @JvmStatic
    fun isRestSuccessCode(code: Int?): Boolean {
        return code == null || code == SUCCESS || code == REST_SUCCESS
    }

    @JvmStatic
    fun isPermanentServerReject(code: Int): Boolean {
        return code == BAD_REQUEST || code == FORBIDDEN || code == NOT_FOUND
    }
}
