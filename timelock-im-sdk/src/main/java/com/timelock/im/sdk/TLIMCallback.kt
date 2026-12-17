package com.timelock.im.sdk

/**
 * 通用异步回调（对标环信 EMCallBack）。
 */
interface TLIMCallback {
    fun onSuccess()
    fun onError(code: Int, error: String)
    fun onProgress(progress: Int, status: String? = null) {}
}

/**
 * 带结果值的异步回调（对标环信 EMValueCallBack<T>）。
 */
interface TLIMValueCallback<T> {
    fun onSuccess(value: T)
    fun onError(code: Int, error: String)
}
