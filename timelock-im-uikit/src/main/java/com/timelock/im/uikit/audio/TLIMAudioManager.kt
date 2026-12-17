package com.timelock.im.uikit.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.manager.TLIMMediaHelper
import com.timelock.im.sdk.model.TLIMMessage
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.log10

/**
 * 音频录制与播放管理器（对齐 iOS `TLIMAudioRecorder.m`：M4A/AAC 16kHz 单声道，最长 60s，远端 MD5 缓存下载）。
 */
class TLIMAudioManager private constructor() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadClient = OkHttpClient()

    private var mediaRecorder: MediaRecorder? = null
    private var mediaPlayer: MediaPlayer? = null
    private var currentRecordPath: String? = null
    private var recordStartTimeMs: Long = 0L

    @Volatile
    var currentPlayingClientMsgId: String? = null
        private set

    private var playbackRequestId: String? = null
    private var activeDownloadCall: Call? = null
    private var playCompletion: ((Boolean) -> Unit)? = null

    val isRecording: Boolean
        get() = mediaRecorder != null && recordStartTimeMs > 0L

    val isPlaying: Boolean
        get() = try {
            mediaPlayer?.isPlaying == true
        } catch (_: Throwable) {
            false
        }

    val currentRecordDurationSeconds: Double
        get() {
            if (!isRecording) return 0.0
            return ((System.currentTimeMillis() - recordStartTimeMs) / 1000.0).coerceAtLeast(0.0)
        }

    fun startRecording(context: Context, userId: String?): Result<String> {
        cancelRecording()
        stopPlaying()

        return try {
            val dir = TLIMMediaHelper.voiceCacheDirForUser(context, userId)
            val file = File(dir, "voice_${System.currentTimeMillis()}.m4a")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context.applicationContext)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16000)
                setAudioChannels(1)
                setAudioEncodingBitRate(24000)
                setMaxDuration((MAX_RECORD_DURATION_SECONDS * 1000).toInt())
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            currentRecordPath = file.absolutePath
            recordStartTimeMs = System.currentTimeMillis()
            Result.success(file.absolutePath)
        } catch (e: Throwable) {
            releaseRecorder()
            Result.failure(e)
        }
    }

    data class RecordResult(
        val success: Boolean,
        val filePath: String? = null,
        val durationSeconds: Int = 0,
        val errorMsg: String? = null
    )

    fun stopRecording(): RecordResult {
        val recorder = mediaRecorder ?: return RecordResult(false, errorMsg = "未在录音中")
        val durationSec = ((System.currentTimeMillis() - recordStartTimeMs) / 1000.0)
            .coerceIn(0.0, MAX_RECORD_DURATION_SECONDS)
        val path = currentRecordPath

        try {
            recorder.stop()
        } catch (_: Throwable) {
            cancelRecording()
            return RecordResult(false, errorMsg = "说话时间太短")
        } finally {
            releaseRecorder()
        }

        if (durationSec < 1.0 || path.isNullOrEmpty() || !File(path).exists()) {
            if (!path.isNullOrEmpty()) File(path).delete()
            return RecordResult(false, errorMsg = "说话时间太短")
        }

        val durInt = ceil(durationSec).toInt().coerceIn(1, MAX_RECORD_DURATION_SECONDS.toInt())
        return RecordResult(success = true, filePath = path, durationSeconds = durInt)
    }

    fun cancelRecording() {
        val path = currentRecordPath
        releaseRecorder()
        if (!path.isNullOrEmpty()) {
            try {
                File(path).delete()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 获取归一化录音音量峰值 (0.0 ~ 1.0)，用于驱动 RecordHUD 动态声浪条。
     */
    fun currentNormalizedPower(): Float {
        val recorder = mediaRecorder ?: return 0f
        return try {
            val amp = recorder.maxAmplitude
            if (amp <= 0) return 0f
            val db = 20.0 * log10(amp.toDouble() / 32767.0)
            ((db + 60.0) / 60.0).toFloat().coerceIn(0f, 1f)
        } catch (_: Throwable) {
            0f
        }
    }

    fun playVoiceMessage(context: Context, message: TLIMMessage, onFinished: (Boolean) -> Unit) {
        stopPlaying()

        val reqId = UUID.randomUUID().toString()
        val clientMsgId = message.clientMsgId
        val ownerUid = TLIMClient.getInstance().currentUser.orEmpty()
        playbackRequestId = reqId
        currentPlayingClientMsgId = clientMsgId

        val wrappedFinish: (Boolean) -> Unit = { ok ->
            mainHandler.post {
                if (playbackRequestId != reqId) return@post
                playbackRequestId = null
                currentPlayingClientMsgId = null
                activeDownloadCall = null
                playCompletion = null
                onFinished(ok)
            }
        }
        playCompletion = wrappedFinish

        val local = message.localPath
        if (!local.isNullOrEmpty() && File(local).exists()) {
            startPlayer(local, wrappedFinish)
            return
        }

        val remoteUrl = message.mediaUrl
        if (remoteUrl.isNullOrEmpty()) {
            wrappedFinish(false)
            return
        }

        val voiceDir = TLIMMediaHelper.voiceCacheDirForUser(context, ownerUid)
        val ext = safeAudioExtensionFromUrl(remoteUrl)
        val cachedFile = File(voiceDir, "cached_${md5Hex(remoteUrl)}.$ext")
        if (cachedFile.exists() && cachedFile.length() > 0L) {
            message.localPath = cachedFile.absolutePath
            if (clientMsgId.isNotEmpty() && TLIMClient.getInstance().isSdkInited) {
                TLIMClient.getInstance().chatManager().updateLocalPath(clientMsgId, cachedFile.absolutePath)
            }
            startPlayer(cachedFile.absolutePath, wrappedFinish)
            return
        }

        val request = try {
            Request.Builder().url(remoteUrl).get().build()
        } catch (_: Throwable) {
            wrappedFinish(false)
            return
        }

        val call = downloadClient.newCall(request)
        activeDownloadCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                wrappedFinish(false)
            }

            override fun onResponse(call: Call, response: Response) {
                val bytes = response.body?.bytes()
                if (!response.isSuccessful || bytes == null || bytes.isEmpty()) {
                    wrappedFinish(false)
                    return
                }
                val wrote = try {
                    cachedFile.writeBytes(bytes)
                    true
                } catch (_: Throwable) {
                    false
                }
                mainHandler.post {
                    if (playbackRequestId != reqId) return@post
                    val curUid = TLIMClient.getInstance().currentUser.orEmpty()
                    if (!wrote || (ownerUid.isNotEmpty() && ownerUid != curUid)) {
                        wrappedFinish(false)
                        return@post
                    }
                    message.localPath = cachedFile.absolutePath
                    if (clientMsgId.isNotEmpty() && TLIMClient.getInstance().isSdkInited) {
                        TLIMClient.getInstance().chatManager().updateLocalPath(clientMsgId, cachedFile.absolutePath)
                    }
                    startPlayer(cachedFile.absolutePath, wrappedFinish)
                }
            }
        })
    }

    private fun startPlayer(filePath: String, finish: (Boolean) -> Unit) {
        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(filePath)
                setOnCompletionListener {
                    releasePlayerOnly()
                    finish(true)
                }
                setOnErrorListener { _, _, _ ->
                    releasePlayerOnly()
                    finish(false)
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = player
        } catch (_: Throwable) {
            releasePlayerOnly()
            finish(false)
        }
    }

    fun stopPlaying() {
        activeDownloadCall?.cancel()
        activeDownloadCall = null
        playbackRequestId = null
        currentPlayingClientMsgId = null
        playCompletion = null
        releasePlayerOnly()
    }

    private fun releasePlayerOnly() {
        mediaPlayer?.let { p ->
            try {
                if (p.isPlaying) p.stop()
            } catch (_: Throwable) {
            }
            try {
                p.release()
            } catch (_: Throwable) {
            }
        }
        mediaPlayer = null
    }

    private fun releaseRecorder() {
        mediaRecorder?.let { r ->
            try {
                r.reset()
            } catch (_: Throwable) {
            }
            try {
                r.release()
            } catch (_: Throwable) {
            }
        }
        mediaRecorder = null
        currentRecordPath = null
        recordStartTimeMs = 0L
    }

    companion object {
        const val MAX_RECORD_DURATION_SECONDS = 60.0
        private val ALLOWED_EXTS = setOf("m4a", "aac", "mp3", "wav", "amr", "caf", "mp4", "ogg", "flac")

        @Volatile
        private var instance: TLIMAudioManager? = null

        @JvmStatic
        fun getInstance(): TLIMAudioManager {
            return instance ?: synchronized(this) {
                instance ?: TLIMAudioManager().also { instance = it }
            }
        }

        @JvmStatic
        fun safeAudioExtensionFromUrl(urlString: String?): String {
            if (urlString.isNullOrBlank()) return "m4a"
            val path = try {
                URI(urlString).path.orEmpty()
            } catch (_: Throwable) {
                urlString.substringBefore('?').substringBefore('#')
            }
            val ext = path.substringAfterLast('.', "").lowercase()
            return if (ext in ALLOWED_EXTS) ext else "m4a"
        }

        private fun md5Hex(input: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
