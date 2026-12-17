package com.timelock.im.uikit.chat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.uikit.R

/**
 * 开箱即用的单聊 Activity（对标环信 `EaseChatActivity`）。
 */
open class TLIMChatActivity : AppCompatActivity(), TLIMChatFragment.TitleCallback {

    private lateinit var tvTitle: TextView
    private lateinit var btnMore: ImageButton
    private var chatFragment: TLIMChatFragment? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.tlim_activity_container)

        val peerId = intent.getStringExtra(EXTRA_PEER_USER_ID).orEmpty()
        val peerName = intent.getStringExtra(EXTRA_PEER_USER_NAME).orEmpty()
        val peerAvatar = intent.getStringExtra(EXTRA_PEER_USER_AVATAR).orEmpty()

        tvTitle = findViewById(R.id.tlim_tv_title)
        btnMore = findViewById(R.id.tlim_btn_more)

        val isSystem = TLIMConversation.isSystemConversationId(peerId)
        tvTitle.text = when {
            peerName.isNotEmpty() -> peerName
            isSystem -> getString(R.string.tlim_system_notice)
            else -> peerId.ifEmpty { getString(R.string.tlim_chat_default_title) }
        }

        findViewById<ImageButton>(R.id.tlim_btn_back).setOnClickListener { finish() }

        btnMore.visibility = if (isSystem) View.GONE else View.VISIBLE
        btnMore.setOnClickListener { chatFragment?.showChatMoreMenu() }

        val existing = supportFragmentManager.findFragmentById(R.id.tlim_fragment_container) as? TLIMChatFragment
        if (existing != null) {
            chatFragment = existing
            existing.titleCallback = this
        } else {
            val fragment = createChatFragment(peerId, peerName, peerAvatar).also {
                it.titleCallback = this
            }
            chatFragment = fragment
            supportFragmentManager.beginTransaction()
                .replace(R.id.tlim_fragment_container, fragment)
                .commit()
        }
    }

    protected open fun createChatFragment(
        peerUserId: String,
        peerUserName: String,
        peerUserAvatar: String
    ): TLIMChatFragment {
        return TLIMChatFragment.newInstance(peerUserId, peerUserName, peerUserAvatar)
    }

    override fun onTitleChanged(title: String) {
        tvTitle.text = title
    }

    companion object {
        const val EXTRA_PEER_USER_ID = "extra_peer_user_id"
        const val EXTRA_PEER_USER_NAME = "extra_peer_user_name"
        const val EXTRA_PEER_USER_AVATAR = "extra_peer_user_avatar"

        @JvmStatic
        @JvmOverloads
        fun actionStart(
            context: Context,
            peerUserId: String,
            peerUserName: String? = null,
            peerUserAvatar: String? = null
        ) {
            val intent = Intent(context, TLIMChatActivity::class.java).apply {
                putExtra(EXTRA_PEER_USER_ID, peerUserId)
                putExtra(EXTRA_PEER_USER_NAME, peerUserName.orEmpty())
                putExtra(EXTRA_PEER_USER_AVATAR, peerUserAvatar.orEmpty())
            }
            context.startActivity(intent)
        }
    }
}
