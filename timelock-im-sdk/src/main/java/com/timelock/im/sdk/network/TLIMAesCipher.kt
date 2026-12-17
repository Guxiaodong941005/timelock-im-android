package com.timelock.im.sdk.network

import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 与 iOS `AESCipher.m` 完全一致的 AES-128-ECB/PKCS5Padding 加解密工具。
 * 默认密钥: "CHANGE_ME_16BYTE"。
 * 采用纯 JDK 实现（兼容 Android API 26+ 及低版本兜底 Base64 解码），便于 JVM 单元测试直接验证。
 */
object TLIMAesCipher {
    private const val TRANSFORMATION = "AES/ECB/PKCS5Padding"

    @JvmStatic
    @JvmOverloads
    fun encrypt(plainText: String, key: String = "CHANGE_ME_16BYTE"): String? {
        if (plainText.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val keySpec = SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "AES")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec)
            val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            encodeBase64(encrypted)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    @JvmOverloads
    fun decrypt(cipherBase64: String?, key: String = "CHANGE_ME_16BYTE"): String? {
        if (cipherBase64.isNullOrBlank()) return null
        return try {
            val cleaned = cipherBase64.replace("\\s".toRegex(), "")
            val decoded = decodeBase64(cleaned) ?: return null
            if (decoded.isEmpty() || decoded.size % 16 != 0) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val keySpec = SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "AES")
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
            val plainBytes = cipher.doFinal(decoded)
            String(plainBytes, StandardCharsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodeBase64(bytes: ByteArray): String {
        return try {
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } catch (_: Throwable) {
            Base64.getEncoder().encodeToString(bytes)
        }
    }

    private fun decodeBase64(base64: String): ByteArray? {
        return try {
            android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        } catch (_: Throwable) {
            try {
                Base64.getMimeDecoder().decode(base64)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
