package com.timelock.im.demo.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.timelock.im.demo.R
import com.timelock.im.uikit.TLIMUIKit

/**
 * 示例用户主页（演示点击聊天气泡对方头像或「查看主页」后的路由对接）。
 */
class UserProfileActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_user_profile)

        val userId = intent.getStringExtra(EXTRA_USER_ID).orEmpty()
        val info = TLIMUIKit.userProvider.getUserInfo(userId)

        findViewById<ImageButton>(R.id.btn_profile_back).setOnClickListener { finish() }
        val ivAvatar = findViewById<ImageView>(R.id.iv_profile_avatar)
        val tvName = findViewById<TextView>(R.id.tv_profile_name)
        val tvUid = findViewById<TextView>(R.id.tv_profile_uid)

        val name = info?.nickname?.takeIf { it.isNotEmpty() } ?: userId
        tvName.text = name
        tvUid.text = "ID: $userId"

        if (!info?.avatarUrl.isNullOrEmpty()) {
            Glide.with(ivAvatar)
                .load(info?.avatarUrl)
                .placeholder(com.timelock.im.uikit.R.drawable.tlim_ic_avatar_default)
                .transform(CircleCrop())
                .into(ivAvatar)
        }

        findViewById<Button>(R.id.btn_profile_send_msg).setOnClickListener {
            TLIMUIKit.startSingleChat(this, userId, name, info?.avatarUrl)
        }
    }

    companion object {
        private const val EXTRA_USER_ID = "extra_user_id"

        fun actionStart(context: Context, userId: String) {
            val intent = Intent(context, UserProfileActivity::class.java).apply {
                putExtra(EXTRA_USER_ID, userId)
            }
            context.startActivity(intent)
        }
    }
}
