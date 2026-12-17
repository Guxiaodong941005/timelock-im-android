package com.timelock.im.sdk.manager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.timelock.im.sdk.storage.TLIMDatabaseHelper
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.floor
import kotlin.math.max

/**
 * 媒体本地缓存与图片压缩预处理工具（对齐 iOS `TLIMMediaUploader` 等比 <= 1600px 白底 JPEG 规则）。
 */
object TLIMMediaHelper {
    const val MAX_UPLOAD_IMAGE_DIMENSION = 1600
    const val JPEG_QUALITY = 78

    data class PreparedImage(
        val localPath: String,
        val width: Int,
        val height: Int
    )

    fun mediaCacheDirForUser(context: Context, userId: String?): File {
        val safeUid = TLIMDatabaseHelper.sanitizeUserId(userId ?: "anonymous")
        val dir = File(File(context.cacheDir, "IMMedia"), safeUid)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun voiceCacheDirForUser(context: Context, userId: String?): File {
        val safeUid = TLIMDatabaseHelper.sanitizeUserId(userId ?: "anonymous")
        val dir = File(File(context.cacheDir, "IMVoice"), safeUid)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun clearUserCacheDirs(context: Context, userId: String) {
        val keys = setOf(userId, TLIMDatabaseHelper.sanitizeUserId(userId))
        for (key in keys) {
            if (key.isEmpty()) continue
            File(File(context.cacheDir, "IMMedia"), key).deleteRecursively()
            File(File(context.cacheDir, "IMVoice"), key).deleteRecursively()
            File(File(context.cacheDir, "SelfIMUserInfo"), key).deleteRecursively()
        }
    }

    /**
     * 将本地图片 Uri / 文件路径等比压缩至 <= 1600px、修正 EXIF 方向、透明通道铺白底并写入用户隔离缓存目录。
     */
    fun prepareImageForUpload(
        context: Context,
        userId: String?,
        sourceUri: Uri? = null,
        sourcePath: String? = null
    ): PreparedImage? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (sourceUri != null) {
                context.contentResolver.openInputStream(sourceUri)?.use {
                    BitmapFactory.decodeStream(it, null, boundsOpts)
                }
            } else if (!sourcePath.isNullOrEmpty()) {
                BitmapFactory.decodeFile(sourcePath, boundsOpts)
            } else {
                return null
            }

            val rawW = boundsOpts.outWidth
            val rawH = boundsOpts.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            var sampleSize = 1
            while (max(rawW / sampleSize, rawH / sampleSize) > MAX_UPLOAD_IMAGE_DIMENSION * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var bitmap = if (sourceUri != null) {
                context.contentResolver.openInputStream(sourceUri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                }
            } else {
                BitmapFactory.decodeFile(sourcePath, decodeOpts)
            } ?: return null

            val rotation = readExifRotation(context, sourceUri, sourcePath)
            if (rotation != 0) {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (rotated !== bitmap) bitmap.recycle()
                bitmap = rotated
            }

            val maxSide = max(bitmap.width, bitmap.height)
            val ratio = if (maxSide > MAX_UPLOAD_IMAGE_DIMENSION) {
                MAX_UPLOAD_IMAGE_DIMENSION.toFloat() / maxSide.toFloat()
            } else {
                1f
            }
            val targetW = max(1, floor(bitmap.width * ratio).toInt())
            val targetH = max(1, floor(bitmap.height * ratio).toInt())

            // 先铺白底再绘制，防止透明 PNG 转 JPEG 变黑
            val output = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            canvas.drawColor(Color.WHITE)
            val scaled = if (targetW != bitmap.width || targetH != bitmap.height) {
                Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            } else {
                bitmap
            }
            canvas.drawBitmap(scaled, 0f, 0f, null)
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()

            val dir = mediaCacheDirForUser(context, userId)
            val fileName = "im_img_${System.currentTimeMillis()}_${ThreadLocalRandom.current().nextInt(10000)}.jpg"
            val outFile = File(dir, fileName)
            FileOutputStream(outFile).use { fos ->
                output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
            }
            output.recycle()

            PreparedImage(outFile.absolutePath, targetW, targetH)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readExifRotation(context: Context, uri: Uri?, path: String?): Int {
        return try {
            val exif = if (uri != null) {
                context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
            } else if (!path.isNullOrEmpty()) {
                ExifInterface(path)
            } else {
                null
            }
            when (exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Throwable) {
            0
        }
    }
}
