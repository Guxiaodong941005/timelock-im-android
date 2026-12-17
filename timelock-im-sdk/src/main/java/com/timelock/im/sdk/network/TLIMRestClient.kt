package com.timelock.im.sdk.network

import android.util.Log
import com.timelock.im.sdk.TLIMError
import com.timelock.im.sdk.TLIMOptions
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 统一 REST 请求封装，对齐 iOS `TLNetworkHelper` 的请求头与 AES 解密逻辑。
 */
class TLIMRestClient(
    private var options: TLIMOptions
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var currentUserId: String? = null

    @Volatile
    private var currentToken: String? = null

    @Volatile
    internal var localOnly = false

    fun updateOptions(newOptions: TLIMOptions) {
        options = newOptions
    }

    fun updateCredentials(userId: String?, token: String?) {
        currentUserId = userId
        currentToken = token
    }

    fun clearCredentials() {
        currentUserId = null
        currentToken = null
        localOnly = false
    }

    fun baseUrl(): String = options.baseUrl.trimEnd('/')

    fun decrypt(content: String?): String? {
        return TLIMAesCipher.decrypt(content, options.aesKey)
    }

    /**
     * 发送 POST JSON 请求，并自动解密 `data` 字段（与 iOS `TLNetworkHelper POST:` 一致）。
     */
    fun postJson(
        pathOrUrl: String,
        params: Map<String, Any?>? = null,
        callback: (success: Boolean, code: Int, data: Any?, message: String?) -> Unit
    ) {
        if (localOnly) return callback(false, TLIMError.NETWORK_DISCONNECTED, null, "离线演示模式")
        val url = resolveUrl(pathOrUrl)
        val bodyJson = JSONObject()
        params?.forEach { (k, v) ->
            if (v != null) bodyJson.put(k, v)
        }
        val requestBody = bodyJson.toString().toRequestBody(jsonMediaType)
        val request = newRequestBuilder(url).post(requestBody).build()

        okHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(false, TLIMError.NETWORK_DISCONNECTED, null, e.localizedMessage ?: "网络异常")
            }

            override fun onResponse(call: Call, response: Response) {
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    callback(false, response.code, null, "HTTP ${response.code}")
                    return
                }
                handleRestJsonResponse(rawBody, decryptData = true, callback = callback)
            }
        })
    }

    /**
     * 发送 POST 查询串请求（如 `/server/im-manage/pin?peerUserId=...&isPinned=...`）。
     */
    fun postQuery(
        pathOrUrl: String,
        queryParams: Map<String, String>,
        callback: (success: Boolean, code: Int, data: Any?, message: String?) -> Unit
    ) {
        if (localOnly) return callback(false, TLIMError.NETWORK_DISCONNECTED, null, "离线演示模式")
        val base = resolveUrl(pathOrUrl)
        val query = queryParams.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val fullUrl = if (query.isEmpty()) base else "$base?$query"
        val request = newRequestBuilder(fullUrl)
            .post("".toRequestBody(jsonMediaType))
            .build()

        okHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(false, TLIMError.NETWORK_DISCONNECTED, null, e.localizedMessage ?: "网络异常")
            }

            override fun onResponse(call: Call, response: Response) {
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    callback(false, response.code, null, "HTTP ${response.code}")
                    return
                }
                handleRestJsonResponse(rawBody, decryptData = true, callback = callback)
            }
        })
    }

    /**
     * 发送 GET 请求，返回原始响应对象（调用方可按需自行解密 `data`，对齐 iOS `TLNetworkHelper GET:`）。
     */
    fun getRaw(
        pathOrUrl: String,
        callback: (success: Boolean, json: JSONObject?, errorMsg: String?) -> Unit
    ) {
        if (localOnly) return callback(false, null, "离线演示模式")
        val url = resolveUrl(pathOrUrl)
        val request = newRequestBuilder(url).get().build()

        okHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(false, null, e.localizedMessage ?: "网络异常")
            }

            override fun onResponse(call: Call, response: Response) {
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    callback(false, null, "HTTP ${response.code}")
                    return
                }
                try {
                    callback(true, JSONObject(rawBody), null)
                } catch (e: Throwable) {
                    callback(false, null, e.localizedMessage ?: "响应解析失败")
                }
            }
        })
    }

    /**
     * Multipart 文件上传（支持上传进度回调），返回原始 JSONObject 由 MediaUploader 统一解密提取。
     */
    fun uploadMultipartFile(
        pathOrUrl: String,
        fileFieldName: String,
        file: File,
        mimeType: String,
        extraFormFields: Map<String, String> = emptyMap(),
        progress: ((percent: Int) -> Unit)? = null,
        callback: (success: Boolean, json: JSONObject?, errorMsg: String?) -> Unit
    ) {
        if (localOnly) return callback(false, null, "离线演示模式")
        val url = resolveUrl(pathOrUrl)
        val multipartBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
        extraFormFields.forEach { (k, v) ->
            multipartBuilder.addFormDataPart(k, v)
        }
        val fileBody = file.asRequestBody(mimeType.toMediaType())
        multipartBuilder.addFormDataPart(fileFieldName, file.name, fileBody)

        val body: RequestBody = if (progress != null) {
            ProgressRequestBody(multipartBuilder.build(), progress)
        } else {
            multipartBuilder.build()
        }

        val request = newRequestBuilder(url).post(body).build()
        okHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(false, null, e.localizedMessage ?: "网络异常")
            }

            override fun onResponse(call: Call, response: Response) {
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    callback(false, null, "HTTP ${response.code}")
                    return
                }
                try {
                    callback(true, JSONObject(rawBody), null)
                } catch (e: Throwable) {
                    callback(false, null, e.localizedMessage ?: "上传响应解析失败")
                }
            }
        })
    }

    private fun handleRestJsonResponse(
        rawBody: String,
        decryptData: Boolean,
        callback: (success: Boolean, code: Int, data: Any?, message: String?) -> Unit
    ) {
        try {
            val root = JSONObject(rawBody)
            val code = if (root.has("code") && !root.isNull("code")) root.optInt("code", 0) else 0
            val msg = root.optString("msg", "").ifEmpty { null }
            if (!TLIMError.isRestSuccessCode(code)) {
                callback(false, code, null, msg ?: "请求失败($code)")
                return
            }
            if (!root.has("data") || root.isNull("data")) {
                callback(true, code, null, msg)
                return
            }
            val rawData = root.opt("data")
            if (decryptData && rawData is String && rawData.isNotBlank()) {
                val decrypted = decrypt(rawData)
                if (!decrypted.isNullOrBlank()) {
                    val trimmed = decrypted.trim()
                    val parsed: Any = when {
                        trimmed.startsWith("{") -> JSONObject(trimmed)
                        trimmed.startsWith("[") -> JSONArray(trimmed)
                        else -> trimmed
                    }
                    callback(true, code, parsed, msg)
                    return
                }
            }
            callback(true, code, rawData, msg)
        } catch (e: Throwable) {
            if (options.enableDebugLog) {
                Log.w("TLIMRestClient", "解析 REST 响应异常: ${e.localizedMessage}")
            }
            callback(false, TLIMError.GENERAL_ERROR, null, e.localizedMessage ?: "数据解析失败")
        }
    }

    private fun newRequestBuilder(url: String): Request.Builder {
        val builder = Request.Builder().url(url)
        val uid = currentUserId
        val tok = currentToken
        if (!uid.isNullOrEmpty()) {
            builder.header("userId", uid)
        }
        if (!tok.isNullOrEmpty()) {
            builder.header("token", tok)
        }
        builder.header("sysVersion", options.appVersion)
        builder.header("platform", options.platform)
        return builder
    }

    private fun resolveUrl(pathOrUrl: String): String {
        if (pathOrUrl.startsWith("http://", ignoreCase = true) ||
            pathOrUrl.startsWith("https://", ignoreCase = true)
        ) {
            return pathOrUrl
        }
        val cleanPath = if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl"
        return "${baseUrl()}$cleanPath"
    }

    private class ProgressRequestBody(
        private val delegate: RequestBody,
        private val onProgress: (Int) -> Unit
    ) : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: BufferedSink) {
            val total = contentLength().coerceAtLeast(1L)
            var lastPercent = -1
            val countingSink = object : ForwardingSink(sink) {
                var written = 0L
                override fun write(source: Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    written += byteCount
                    val percent = ((written * 100L) / total).toInt().coerceIn(0, 100)
                    if (percent != lastPercent) {
                        lastPercent = percent
                        onProgress(percent)
                    }
                }
            }
            val buffered: BufferedSink = countingSink.buffer()
            delegate.writeTo(buffered)
            buffered.flush()
        }
    }
}
