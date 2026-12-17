package com.timelock.im.sdk.network

import com.timelock.im.sdk.TLIMError
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.URI

/**
 * 媒体资源上传与响应解析器（严格对齐 iOS `TLIMMediaUploader.m`）。
 *
 * - 图片上传接口: `POST /server/file-manage/upload-img` (form field `imgFile`)，允许返回七牛相对 key
 * - 语音上传接口: `POST /server/common/upload-audio` (form field `file` + `duration`)，要求完整 HTTP(S) URL
 */
class TLIMMediaUploader(
    private val restClient: TLIMRestClient
) {
    fun uploadImageFile(
        imagePath: String?,
        progress: ((percent: Int) -> Unit)? = null,
        completion: (success: Boolean, remoteUrl: String?, errorMsg: String?) -> Unit
    ) {
        if (imagePath.isNullOrEmpty()) {
            completion(false, null, "图片文件不存在")
            return
        }
        val file = File(imagePath)
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            completion(false, null, "图片文件不存在")
            return
        }

        restClient.uploadMultipartFile(
            pathOrUrl = PATH_UPLOAD_IMAGE,
            fileFieldName = "imgFile",
            file = file,
            mimeType = "image/jpeg",
            progress = progress
        ) { success, json, errorMsg ->
            if (!success || json == null) {
                completion(false, null, errorMsg ?: "网络异常")
                return@uploadMultipartFile
            }
            val ref = parseMediaReferenceFromResponse(
                response = json,
                allowRelativeKey = true,
                decryptor = { restClient.decrypt(it) }
            )
            if (!ref.isNullOrEmpty()) {
                completion(true, ref, null)
            } else {
                completion(false, null, json.optString("msg").ifEmpty { "上传图片失败" })
            }
        }
    }

    fun uploadAudioFile(
        audioPath: String?,
        duration: Int,
        completion: (success: Boolean, remoteUrl: String?, errorMsg: String?) -> Unit
    ) {
        if (audioPath.isNullOrEmpty()) {
            completion(false, null, "音频文件不存在")
            return
        }
        val file = File(audioPath)
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            completion(false, null, "音频文件不存在")
            return
        }

        val mimeType = when (file.extension.lowercase()) {
            "amr" -> "audio/amr"
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            else -> "audio/mp4"
        }

        restClient.uploadMultipartFile(
            pathOrUrl = PATH_UPLOAD_AUDIO,
            fileFieldName = "file",
            file = file,
            mimeType = mimeType,
            extraFormFields = mapOf("duration" to duration.coerceAtLeast(1).toString())
        ) { success, json, errorMsg ->
            if (!success || json == null) {
                completion(false, null, errorMsg ?: "网络异常")
                return@uploadMultipartFile
            }
            val url = parseMediaReferenceFromResponse(
                response = json,
                allowRelativeKey = false,
                decryptor = { restClient.decrypt(it) }
            )
            if (!url.isNullOrEmpty()) {
                completion(true, url, null)
            } else {
                completion(false, null, json.optString("msg").ifEmpty { "上传音频失败" })
            }
        }
    }

    companion object {
        const val PATH_UPLOAD_IMAGE = "/server/file-manage/upload-img"
        const val PATH_UPLOAD_AUDIO = "/server/common/upload-audio"

        @JvmStatic
        fun isRemoteHttpUrl(value: String?): Boolean {
            if (value.isNullOrBlank()) return false
            return try {
                val uri = URI(value.trim())
                val scheme = uri.scheme?.lowercase()
                (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * 递归提取媒体 URL 或相对 key（对齐 iOS `extractMediaCandidateFromObject:depth:`）。
         */
        @JvmStatic
        fun extractMediaCandidate(obj: Any?, depth: Int = 0): String? {
            if (obj == null || obj === JSONObject.NULL || depth > 4) return null
            if (obj is JSONObject) {
                val keys = listOf("url", "fileUrl", "data", "key", "path")
                for (k in keys) {
                    if (!obj.has(k) || obj.isNull(k)) continue
                    val extracted = extractMediaCandidate(obj.opt(k), depth + 1)
                    if (!extracted.isNullOrEmpty()) return extracted
                }
                return null
            }
            if (obj is String) {
                val trimmed = obj.trim()
                if (trimmed.isEmpty()) return null
                val looksLikeJson = (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
                    (trimmed.startsWith("\"") && trimmed.endsWith("\""))
                if (looksLikeJson) {
                    return try {
                        val parsed = JSONTokener(trimmed).nextValue()
                        if (parsed != null && parsed !== trimmed) {
                            extractMediaCandidate(parsed, depth + 1)
                        } else {
                            null
                        }
                    } catch (_: Throwable) {
                        null
                    }
                }
                return trimmed
            }
            return null
        }

        @JvmStatic
        fun validatedMediaReference(raw: String?, allowRelativeKey: Boolean): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (isRemoteHttpUrl(trimmed)) return trimmed
            if (!allowRelativeKey) return null

            val hasWhitespaceOrControl = trimmed.any { it.isWhitespace() || Character.isISOControl(it) }
            val invalid = trimmed.length > 256 ||
                trimmed.contains("://") ||
                trimmed.contains("{") ||
                trimmed.contains("}") ||
                trimmed.contains("\"") ||
                hasWhitespaceOrControl
            return if (invalid) null else trimmed
        }

        /**
         * 从上传响应提取媒体地址：优先尝试 AES 解密，一旦解密成功绝不回落原始密文。
         */
        @JvmStatic
        fun parseMediaReferenceFromResponse(
            response: JSONObject?,
            allowRelativeKey: Boolean,
            decryptor: (String) -> String?
        ): String? {
            if (response == null) return null
            val code = if (response.has("code") && !response.isNull("code")) response.optInt("code", 0) else null
            if (!TLIMError.isRestSuccessCode(code)) return null

            val dataObj = if (response.has("data") && !response.isNull("data")) response.opt("data") else null
            var value: String? = when (dataObj) {
                is String -> dataObj
                is JSONObject -> extractMediaCandidate(dataObj, 0)
                else -> null
            }
            if (value.isNullOrEmpty() && response.has("url") && !response.isNull("url")) {
                value = extractMediaCandidate(response.opt("url"), 0)
            }
            if (value.isNullOrBlank()) return null

            val trimmedValue = value.trim()
            if (isRemoteHttpUrl(trimmedValue)) return trimmedValue

            val decrypted = decryptor(trimmedValue)
            if (!decrypted.isNullOrEmpty()) {
                val decryptedCandidate = extractMediaCandidate(decrypted, 0)
                return validatedMediaReference(decryptedCandidate, allowRelativeKey)
            }

            val plainCandidate = extractMediaCandidate(trimmedValue, 0)
            return validatedMediaReference(plainCandidate, allowRelativeKey)
        }
    }
}
