package com.timelock.im.uikit.preview

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ImageButton
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import com.timelock.im.uikit.R
import java.io.File

/**
 * 聊天视频消息全屏播放页（对齐 iOS `TLIMVideoPlayerViewController`）。
 */
class TLIMVideoPlayerActivity : AppCompatActivity() {

    private lateinit var videoView: VideoView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.tlim_activity_video_player)

        val source = intent.getStringExtra(EXTRA_SOURCE).orEmpty()
        if (source.isEmpty()) {
            finish()
            return
        }

        findViewById<ImageButton>(R.id.tlim_btn_close).setOnClickListener { finish() }
        videoView = findViewById(R.id.tlim_video_view)

        val mediaController = MediaController(this)
        mediaController.setAnchorView(videoView)
        videoView.setMediaController(mediaController)

        val uri = if (source.startsWith("http://", ignoreCase = true) || source.startsWith("https://", ignoreCase = true)) {
            Uri.parse(source)
        } else {
            Uri.fromFile(File(source))
        }
        videoView.setVideoURI(uri)
        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "视频播放失败", Toast.LENGTH_SHORT).show()
            true
        }
        videoView.setOnPreparedListener { videoView.start() }
    }

    override fun onPause() {
        super.onPause()
        if (::videoView.isInitialized && videoView.isPlaying) {
            videoView.pause()
        }
    }

    override fun onDestroy() {
        if (::videoView.isInitialized) {
            videoView.stopPlayback()
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_SOURCE = "extra_source"

        @JvmStatic
        fun actionStart(context: Context, source: String) {
            val intent = Intent(context, TLIMVideoPlayerActivity::class.java).apply {
                putExtra(EXTRA_SOURCE, source)
            }
            context.startActivity(intent)
        }
    }
}
