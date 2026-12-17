package com.timelock.im.uikit.chat.adapter

import android.graphics.Color
import android.graphics.drawable.AnimationDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.sdk.network.TLIMMediaUploader
import com.timelock.im.uikit.R
import com.timelock.im.uikit.audio.TLIMAudioManager
import com.timelock.im.uikit.config.TLIMEmojiHelper
import java.io.File
import kotlin.math.roundToInt

/**
 * 单聊消息列表多类型 Adapter（对齐最新 iOS 全部消息 Cell：Text / Image / Voice / Video / PlanCard / Revoked & System）。
 */
class TLIMMessageAdapter(
    private val isSystemConversation: Boolean,
    private val listener: MessageActionListener
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface MessageActionListener {
        fun onAvatarClick(message: TLIMMessage)
        fun onContentClick(message: TLIMMessage)
        fun onContentLongClick(message: TLIMMessage)
        fun onRetryClick(message: TLIMMessage)
    }

    private val messages = ArrayList<TLIMMessage>()
    var peerReadSeq: Long = 0L
    var peerAvatarUrl: String = ""
    var myAvatarUrl: String = ""

    fun getMessages(): List<TLIMMessage> = messages

    fun setMessages(list: List<TLIMMessage>) {
        messages.clear()
        messages.addAll(list)
        messages.sortWith(TLIMMessage.STRICT_ORDER_COMPARATOR)
        notifyDataSetChanged()
    }

    fun findIndex(message: TLIMMessage): Int {
        for (i in messages.indices) {
            val m = messages[i]
            if (message.clientMsgId.isNotEmpty() && m.clientMsgId == message.clientMsgId) return i
            if (message.msgId.isNotEmpty() && m.msgId == message.msgId) return i
        }
        return -1
    }

    fun upsertMessage(message: TLIMMessage): Boolean {
        val idx = findIndex(message)
        if (idx >= 0) {
            val existing = messages[idx]
            existing.status = message.status
            existing.msgType = message.msgType
            existing.content = message.content
            if (message.msgId.isNotEmpty()) existing.msgId = message.msgId
            if (message.serverSeq > 0L) existing.serverSeq = message.serverSeq
            if (!message.mediaUrl.isNullOrEmpty()) existing.mediaUrl = message.mediaUrl
            if (!message.localPath.isNullOrEmpty()) existing.localPath = message.localPath
            if (message.mediaWidth > 0f) existing.mediaWidth = message.mediaWidth
            if (message.mediaHeight > 0f) existing.mediaHeight = message.mediaHeight
            if (message.timestamp > 0L) existing.timestamp = message.timestamp
            if (message.msgType == TLIMMessageType.REVOKED) {
                existing.mediaUrl = null
                existing.localPath = null
            }
            messages.sortWith(TLIMMessage.STRICT_ORDER_COMPARATOR)
            notifyDataSetChanged()
            return false
        }
        messages.add(message)
        messages.sortWith(TLIMMessage.STRICT_ORDER_COMPARATOR)
        notifyDataSetChanged()
        return true
    }

    fun prependMessages(earlier: List<TLIMMessage>): Int {
        val unique = earlier.filter { findIndex(it) < 0 }
        if (unique.isEmpty()) return 0
        messages.addAll(0, unique)
        messages.sortWith(TLIMMessage.STRICT_ORDER_COMPARATOR)
        notifyDataSetChanged()
        return unique.size
    }

    fun removeMessage(message: TLIMMessage) {
        val idx = findIndex(message)
        if (idx >= 0) {
            messages.removeAt(idx)
            notifyDataSetChanged()
        }
    }

    override fun getItemCount(): Int = messages.size

    override fun getItemViewType(position: Int): Int {
        val msg = messages[position]
        if (msg.msgType == TLIMMessageType.REVOKED || msg.msgType == TLIMMessageType.SYSTEM) {
            return TYPE_REVOKED_OR_SYSTEM
        }
        val isSend = msg.isFromCurrentUser(currentUserId())
        return when (msg.msgType) {
            TLIMMessageType.IMAGE -> if (isSend) TYPE_IMAGE_SEND else TYPE_IMAGE_RECV
            TLIMMessageType.VOICE -> if (isSend) TYPE_VOICE_SEND else TYPE_VOICE_RECV
            TLIMMessageType.VIDEO -> if (isSend) TYPE_VIDEO_SEND else TYPE_VIDEO_RECV
            TLIMMessageType.PLAN_CARD -> if (isSend) TYPE_PLAN_SEND else TYPE_PLAN_RECV
            else -> if (isSend) TYPE_TEXT_SEND else TYPE_TEXT_RECV
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        if (viewType == TYPE_REVOKED_OR_SYSTEM) {
            val view = inflater.inflate(R.layout.tlim_item_msg_revoked, parent, false)
            return RevokedViewHolder(view)
        }
        val isSend = viewType % 2 == 0
        val baseLayout = if (isSend) R.layout.tlim_item_msg_send else R.layout.tlim_item_msg_recv
        val root = inflater.inflate(baseLayout, parent, false)
        val bubbleContainer = root.findViewById<FrameLayout>(R.id.tlim_bubble_container)

        return when (viewType) {
            TYPE_IMAGE_SEND, TYPE_IMAGE_RECV -> {
                inflater.inflate(R.layout.tlim_bubble_image, bubbleContainer, true)
                ImageViewHolder(root, isSend)
            }
            TYPE_VOICE_SEND, TYPE_VOICE_RECV -> {
                val voiceLayout = if (isSend) R.layout.tlim_bubble_voice_send else R.layout.tlim_bubble_voice_recv
                inflater.inflate(voiceLayout, bubbleContainer, true)
                VoiceViewHolder(root, isSend)
            }
            TYPE_VIDEO_SEND, TYPE_VIDEO_RECV -> {
                inflater.inflate(R.layout.tlim_bubble_video, bubbleContainer, true)
                VideoViewHolder(root, isSend)
            }
            TYPE_PLAN_SEND, TYPE_PLAN_RECV -> {
                inflater.inflate(R.layout.tlim_bubble_plan_card, bubbleContainer, true)
                PlanCardViewHolder(root, isSend)
            }
            else -> {
                inflater.inflate(R.layout.tlim_bubble_text, bubbleContainer, true)
                TextViewHolder(root, isSend)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = messages[position]
        val showTime = position == 0 || (msg.timestamp - messages[position - 1].timestamp > 60_000L)
        when (holder) {
            is RevokedViewHolder -> holder.bind(msg, showTime)
            is BaseBubbleViewHolder -> holder.bind(msg, showTime)
        }
    }

    private fun currentUserId(): String? {
        return if (TLIMClient.getInstance().isSdkInited) TLIMClient.getInstance().currentUser else null
    }

    private inner class RevokedViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvTime: TextView = itemView.findViewById(R.id.tlim_tv_time)
        private val tvRevoked: TextView = itemView.findViewById(R.id.tlim_tv_revoked)

        fun bind(msg: TLIMMessage, showTime: Boolean) {
            if (showTime) {
                tvTime.visibility = View.VISIBLE
                tvTime.text = msg.formattedTimeString()
            } else {
                tvTime.visibility = View.GONE
            }
            tvRevoked.text = if (msg.msgType == TLIMMessageType.SYSTEM) {
                msg.content.ifEmpty { itemView.context.getString(R.string.tlim_system_notice) }
            } else {
                if (msg.isFromCurrentUser(currentUserId())) "你撤回了一条消息" else "对方撤回了一条消息"
            }
        }
    }

    private abstract inner class BaseBubbleViewHolder(
        itemView: View,
        protected val isSend: Boolean
    ) : RecyclerView.ViewHolder(itemView) {

        private val tvTime: TextView = itemView.findViewById(R.id.tlim_tv_time)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.tlim_iv_avatar)
        protected val bubbleContainer: FrameLayout = itemView.findViewById(R.id.tlim_bubble_container)
        private val pbSending: ProgressBar? = itemView.findViewById(R.id.tlim_pb_sending)
        private val btnRetry: View? = itemView.findViewById(R.id.tlim_btn_retry)
        private val tvReadStatus: TextView? = itemView.findViewById(R.id.tlim_tv_read_status)
        protected val unreadDot: View? = itemView.findViewById(R.id.tlim_view_unread_dot)

        open fun bind(msg: TLIMMessage, showTime: Boolean) {
            if (showTime) {
                tvTime.visibility = View.VISIBLE
                tvTime.text = msg.formattedTimeString()
            } else {
                tvTime.visibility = View.GONE
            }

            val avatarUrl = if (isSend) {
                myAvatarUrl.ifEmpty { msg.senderAvatar }
            } else {
                peerAvatarUrl.ifEmpty { msg.senderAvatar }
            }
            if (isSystemConversation && !isSend) {
                ivAvatar.setImageResource(R.drawable.tlim_ic_system_avatar)
            } else if (avatarUrl.isNotEmpty()) {
                Glide.with(ivAvatar)
                    .load(avatarUrl)
                    .placeholder(R.drawable.tlim_ic_avatar_default)
                    .error(R.drawable.tlim_ic_avatar_default)
                    .transform(CircleCrop())
                    .into(ivAvatar)
            } else {
                ivAvatar.setImageResource(R.drawable.tlim_ic_avatar_default)
            }

            if (isSend) {
                val peerHasRead = !isSystemConversation && msg.serverSeq > 0L && msg.serverSeq <= peerReadSeq
                when (msg.status) {
                    TLIMMessageStatus.SENDING -> {
                        pbSending?.visibility = View.VISIBLE
                        btnRetry?.visibility = View.GONE
                        tvReadStatus?.visibility = View.GONE
                    }
                    TLIMMessageStatus.FAILED -> {
                        pbSending?.visibility = View.GONE
                        btnRetry?.visibility = View.VISIBLE
                        tvReadStatus?.visibility = View.GONE
                    }
                    TLIMMessageStatus.SUCCESS -> {
                        pbSending?.visibility = View.GONE
                        btnRetry?.visibility = View.GONE
                        tvReadStatus?.visibility = if (peerHasRead) View.VISIBLE else View.GONE
                    }
                }
            }
            unreadDot?.visibility = View.GONE

            ivAvatar.setOnClickListener { listener.onAvatarClick(msg) }
            bubbleContainer.setOnClickListener { listener.onContentClick(msg) }
            bubbleContainer.setOnLongClickListener {
                listener.onContentLongClick(msg)
                true
            }
            btnRetry?.setOnClickListener { listener.onRetryClick(msg) }
        }
    }

    private inner class TextViewHolder(itemView: View, isSend: Boolean) : BaseBubbleViewHolder(itemView, isSend) {
        private val tvContent: TextView = itemView.findViewById(R.id.tlim_tv_content)

        override fun bind(msg: TLIMMessage, showTime: Boolean) {
            super.bind(msg, showTime)
            bubbleContainer.setBackgroundResource(
                if (isSend) R.drawable.tlim_bg_bubble_send else R.drawable.tlim_bg_bubble_recv
            )
            tvContent.text = TLIMEmojiHelper.convertLegacyEmoji(msg.content)
            tvContent.setTextColor(
                ContextCompat.getColor(
                    itemView.context,
                    if (isSend) android.R.color.white else R.color.tlim_text_primary
                )
            )
        }
    }

    private inner class ImageViewHolder(itemView: View, isSend: Boolean) : BaseBubbleViewHolder(itemView, isSend) {
        private val ivPicture: ImageView = itemView.findViewById(R.id.tlim_iv_picture)

        override fun bind(msg: TLIMMessage, showTime: Boolean) {
            super.bind(msg, showTime)
            bubbleContainer.setBackgroundColor(Color.TRANSPARENT)

            // 与 iOS TLIMImageMessageCell 等比宽高逻辑完全一致
            var wDp = 140f
            var hDp = 180f
            if (msg.mediaWidth > 0f && msg.mediaHeight > 0f) {
                val ratio = msg.mediaHeight / msg.mediaWidth
                when {
                    ratio > 2.0f -> {
                        hDp = 200f
                        wDp = 100f
                    }
                    ratio < 0.5f -> {
                        wDp = 200f
                        hDp = 100f
                    }
                    else -> {
                        wDp = 150f
                        hDp = 150f * ratio
                    }
                }
            }
            val density = itemView.resources.displayMetrics.density
            val lp = ivPicture.layoutParams
            lp.width = (wDp * density).roundToInt()
            lp.height = (hDp * density).roundToInt()
            ivPicture.layoutParams = lp

            val localFile = msg.localPath?.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }
            val source: Any? = when {
                localFile != null -> localFile
                TLIMMediaUploader.isRemoteHttpUrl(msg.mediaUrl) -> msg.mediaUrl
                else -> null
            }

            if (source != null) {
                Glide.with(ivPicture)
                    .load(source)
                    .placeholder(R.drawable.tlim_bg_image_placeholder)
                    .error(R.drawable.tlim_bg_image_placeholder)
                    .centerCrop()
                    .into(ivPicture)
            } else {
                Glide.with(ivPicture).clear(ivPicture)
                ivPicture.setImageResource(R.drawable.tlim_bg_image_placeholder)
            }
        }
    }

    private inner class VoiceViewHolder(itemView: View, isSend: Boolean) : BaseBubbleViewHolder(itemView, isSend) {
        private val voiceRoot: View = itemView.findViewById(R.id.tlim_voice_root)
        private val tvDuration: TextView = itemView.findViewById(R.id.tlim_tv_duration)
        private val ivWave: ImageView = itemView.findViewById(R.id.tlim_iv_wave)

        override fun bind(msg: TLIMMessage, showTime: Boolean) {
            super.bind(msg, showTime)
            bubbleContainer.setBackgroundResource(
                if (isSend) R.drawable.tlim_bg_bubble_send else R.drawable.tlim_bg_bubble_recv
            )

            val duration = msg.mediaDuration.coerceAtLeast(1)
            tvDuration.text = "$duration\""

            // 与 iOS 一致：最短 60dp，最长 160dp
            val widthDp = (60f + duration * 3.5f).coerceAtMost(160f)
            val density = itemView.resources.displayMetrics.density
            val lp = voiceRoot.layoutParams
            lp.width = (widthDp * density).roundToInt()
            voiceRoot.layoutParams = lp

            val isPlaying = msg.clientMsgId.isNotEmpty() &&
                msg.clientMsgId == TLIMAudioManager.getInstance().currentPlayingClientMsgId
            if (isPlaying) {
                ivWave.setImageResource(if (isSend) R.drawable.tlim_anim_wave_send else R.drawable.tlim_anim_wave_recv)
                (ivWave.drawable as? AnimationDrawable)?.start()
            } else {
                (ivWave.drawable as? AnimationDrawable)?.stop()
                ivWave.setImageResource(if (isSend) R.drawable.tlim_ic_wave_send_3 else R.drawable.tlim_ic_wave_recv_3)
            }

            unreadDot?.visibility = if (!isSend && !msg.isVoiceListened) View.VISIBLE else View.GONE
        }
    }

    private inner class VideoViewHolder(itemView: View, isSend: Boolean) : BaseBubbleViewHolder(itemView, isSend) {
        private val ivPlay: ImageView = itemView.findViewById(R.id.tlim_iv_play)
        private val tvTitle: TextView = itemView.findViewById(R.id.tlim_tv_video_title)

        override fun bind(msg: TLIMMessage, showTime: Boolean) {
            super.bind(msg, showTime)
            bubbleContainer.setBackgroundColor(Color.TRANSPARENT)
            val lp = msg.localPath
            val hasPlayable = (!lp.isNullOrEmpty() && File(lp).exists()) ||
                TLIMMediaUploader.isRemoteHttpUrl(msg.mediaUrl)
            tvTitle.text = when {
                msg.mediaDuration > 0 -> "视频 ${msg.mediaDuration}\""
                hasPlayable -> "点击播放视频"
                else -> "[视频消息]"
            }
            ivPlay.alpha = if (hasPlayable) 1.0f else 0.45f
        }
    }

    private inner class PlanCardViewHolder(itemView: View, isSend: Boolean) : BaseBubbleViewHolder(itemView, isSend) {
        private val tvTag: TextView = itemView.findViewById(R.id.tlim_tv_plan_tag)
        private val tvTitle: TextView = itemView.findViewById(R.id.tlim_tv_plan_title)
        private val tvStatus: TextView = itemView.findViewById(R.id.tlim_tv_plan_status)

        override fun bind(msg: TLIMMessage, showTime: Boolean) {
            super.bind(msg, showTime)
            bubbleContainer.setBackgroundResource(R.drawable.tlim_bg_plan_card)
            tvTag.text = if (!msg.planType.isNullOrEmpty()) "🔒 ${msg.planType}" else "🔒 计划通知"
            tvTitle.text = msg.planTitle?.takeIf { it.isNotEmpty() } ?: "锁定计划任务"
            tvStatus.text = msg.planStatusDesc?.takeIf { it.isNotEmpty() } ?: "状态已变更"
        }
    }

    companion object {
        private const val TYPE_REVOKED_OR_SYSTEM = 1
        private const val TYPE_TEXT_SEND = 2
        private const val TYPE_TEXT_RECV = 3
        private const val TYPE_IMAGE_SEND = 4
        private const val TYPE_IMAGE_RECV = 5
        private const val TYPE_VOICE_SEND = 6
        private const val TYPE_VOICE_RECV = 7
        private const val TYPE_VIDEO_SEND = 8
        private const val TYPE_VIDEO_RECV = 9
        private const val TYPE_PLAN_SEND = 10
        private const val TYPE_PLAN_RECV = 11
    }
}
