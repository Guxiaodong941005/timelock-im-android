package com.timelock.im.uikit.conversation.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.uikit.R
import com.timelock.im.uikit.TLIMUIKit

/**
 * 会话列表多类型 Adapter（对齐最新 iOS `TLIMConversationListViewController` 与 `TLIMTempConversationListViewController`）。
 */
class TLIMConversationAdapter(
    private val isStrangerListMode: Boolean = false,
    private val onStrangerEntryClick: (() -> Unit)? = null,
    private val onConversationClick: (TLIMConversation) -> Unit,
    private val onConversationLongClick: (TLIMConversation) -> Unit
) : RecyclerView.Adapter<TLIMConversationAdapter.ViewHolder>() {

    sealed class ListItem {
        data class StrangerHeader(
            val strangerCount: Int,
            val unreadConvCount: Int,
            val latestTimeText: String
        ) : ListItem()

        data class ConversationRow(val conversation: TLIMConversation) : ListItem()
    }

    private val items = ArrayList<ListItem>()

    fun submitList(newItems: List<ListItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.tlim_item_conversation, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        when (val item = items[position]) {
            is ListItem.StrangerHeader -> holder.bindStrangerHeader(item)
            is ListItem.ConversationRow -> holder.bindConversation(item.conversation)
        }
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val root: View = itemView.findViewById(R.id.tlim_conv_root)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.tlim_iv_avatar)
        private val tvBadge: TextView = itemView.findViewById(R.id.tlim_tv_badge)
        private val tvName: TextView = itemView.findViewById(R.id.tlim_tv_name)
        private val ivStar: ImageView = itemView.findViewById(R.id.tlim_iv_star)
        private val tvTime: TextView = itemView.findViewById(R.id.tlim_tv_time)
        private val tvSummary: TextView = itemView.findViewById(R.id.tlim_tv_summary)

        fun bindStrangerHeader(header: ListItem.StrangerHeader) {
            val ctx = itemView.context
            root.setBackgroundColor(ContextCompat.getColor(ctx, R.color.tlim_surface_white))
            ivAvatar.setImageResource(R.drawable.tlim_ic_stranger_avatar)
            tvName.text = ctx.getString(R.string.tlim_stranger_entry_name)
            tvName.setTextColor(ContextCompat.getColor(ctx, R.color.tlim_text_primary))
            ivStar.visibility = View.GONE
            tvTime.text = header.latestTimeText
            tvSummary.text = if (header.strangerCount > 0) {
                "有${header.strangerCount}个陌生人给您发消息"
            } else {
                ctx.getString(R.string.tlim_stranger_entry_default)
            }
            tvSummary.setTextColor(ContextCompat.getColor(ctx, R.color.tlim_text_hint))
            bindBadge(header.unreadConvCount)

            itemView.setOnClickListener { onStrangerEntryClick?.invoke() }
            itemView.setOnLongClickListener(null)
        }

        fun bindConversation(conv: TLIMConversation) {
            val ctx = itemView.context
            val isSystem = conv.isSystemConversation()
            var avatarUrl = conv.peerUserAvatar
            var name = conv.peerUserName
            val userInfo = if (!isSystem && conv.peerUserId.isNotEmpty()) {
                TLIMUIKit.userProvider.getUserInfo(conv.peerUserId)?.also { info ->
                    if (info.nickname.isNotEmpty()) name = info.nickname
                    if (info.avatarUrl.isNotEmpty()) avatarUrl = info.avatarUrl
                }.also {
                    TLIMUIKit.userProvider.fetchUserInfos(listOf(conv.peerUserId))
                }
            } else {
                null
            }

            if (isSystem) {
                if (name.isEmpty()) name = ctx.getString(R.string.tlim_system_notice)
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

            tvName.text = name.ifEmpty {
                conv.peerUserId.ifEmpty {
                    ctx.getString(if (isStrangerListMode) R.string.tlim_stranger_title else R.string.tlim_chat_default_title)
                }
            }

            // 昵称颜色完全对齐 iOS: 系统紫 #7700FF / VIP 红 #FF0000 / 超级 VIP 铜 #CD7F32 / 陌生人青 #5FD8FF / 好友黑 #111111
            val nameColorRes = when {
                isSystem -> R.color.tlim_name_system
                userInfo?.isNormalVip == true -> R.color.tlim_name_vip_normal
                userInfo?.isSuperVip == true -> R.color.tlim_name_vip_super
                isStrangerListMode -> R.color.tlim_name_stranger
                else -> R.color.tlim_text_primary
            }
            tvName.setTextColor(ContextCompat.getColor(ctx, nameColorRes))

            ivStar.visibility = if (!isSystem && userInfo?.isStarFriend == true) View.VISIBLE else View.GONE
            tvSummary.text = conv.displaySummaryString()
            tvSummary.setTextColor(ContextCompat.getColor(ctx, R.color.tlim_text_secondary))
            tvTime.text = conv.formattedTimeString()
            bindBadge(conv.unreadCount)

            val bgRes = if (conv.isPinned) R.color.tlim_pinned_bg else R.color.tlim_surface_white
            root.setBackgroundColor(ContextCompat.getColor(ctx, bgRes))

            itemView.setOnClickListener { onConversationClick(conv) }
            itemView.setOnLongClickListener {
                if (!isSystem) {
                    onConversationLongClick(conv)
                    true
                } else {
                    false
                }
            }
        }

        private fun bindBadge(count: Int) {
            if (count > 0) {
                tvBadge.visibility = View.VISIBLE
                tvBadge.text = if (count > 99) "99+" else count.toString()
            } else {
                tvBadge.visibility = View.GONE
            }
        }
    }
}
