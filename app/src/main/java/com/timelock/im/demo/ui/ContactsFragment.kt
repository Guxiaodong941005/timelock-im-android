package com.timelock.im.demo.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.timelock.im.demo.R
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageDirection
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.uikit.TLIMUIKit

/**
 * 通讯录/快捷开聊 Tab：支持直接输入任意 userId 发起单聊，以及一键模拟来信验证实时 UI 刷新。
 */
class ContactsFragment : Fragment() {

    private data class ContactItem(val userId: String, val title: String, val subtitle: String)

    private val quickContacts = listOf(
        ContactItem("20001", "林晓晴（超级 VIP · 星标好友）", "userId: 20001"),
        ContactItem("20002", "陈墨（普通 VIP · 好友）", "userId: 20002"),
        ContactItem("30001", "漂流信陌生人（陌生人分组）", "userId: 30001"),
        ContactItem("SYSTEM", "系统通知（只读系统会话）", "conversationId: SYSTEM")
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_contacts, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val etTargetUid = view.findViewById<EditText>(R.id.et_target_uid)
        val btnStartChat = view.findViewById<Button>(R.id.btn_start_chat)
        val btnSimulate = view.findViewById<View>(R.id.btn_simulate_incoming)
        val recycler = view.findViewById<RecyclerView>(R.id.recycler_contacts)

        btnStartChat.setOnClickListener {
            val targetId = etTargetUid.text.toString().trim()
            if (targetId.isEmpty()) {
                Toast.makeText(requireContext(), "请输入对方 userId", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            TLIMUIKit.startSingleChat(requireContext(), targetId, targetId, null)
        }

        btnSimulate.setOnClickListener {
            simulateIncomingMessage()
        }

        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.adapter = object : RecyclerView.Adapter<ContactVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ContactVH {
                val itemView = LayoutInflater.from(parent.context)
                    .inflate(com.timelock.im.uikit.R.layout.tlim_item_conversation, parent, false)
                return ContactVH(itemView)
            }

            override fun onBindViewHolder(holder: ContactVH, position: Int) {
                val item = quickContacts[position]
                holder.tvName.text = item.title
                holder.tvSummary.text = item.subtitle
                holder.itemView.setOnClickListener {
                    TLIMUIKit.startSingleChat(requireContext(), item.userId, item.title.substringBefore("（"), null)
                }
            }

            override fun getItemCount(): Int = quickContacts.size
        }
    }

    private fun simulateIncomingMessage() {
        val client = TLIMClient.getInstance()
        val myUid = client.currentUser ?: return
        val now = System.currentTimeMillis()
        val msg = TLIMMessage(
            msgId = "sim_$now",
            clientMsgId = "sim_$now",
            conversationId = "20001",
            senderId = "20001",
            senderName = "林晓晴",
            receiverId = myUid,
            msgType = TLIMMessageType.TEXT,
            content = "这是一条模拟推送消息 (${now % 10000}) 😊",
            status = TLIMMessageStatus.SUCCESS,
            direction = TLIMMessageDirection.RECEIVE,
            isRead = false,
            timestamp = now,
            serverSeq = now
        )
        client.chatManager().insertLocalMessage(msg, notify = true)
        Toast.makeText(requireContext(), "已注入模拟来信，可切换至「消息」Tab 查看角标与置顶刷新", Toast.LENGTH_SHORT).show()
    }

    private class ContactVH(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(com.timelock.im.uikit.R.id.tlim_tv_name)
        val tvSummary: TextView = view.findViewById(com.timelock.im.uikit.R.id.tlim_tv_summary)
    }
}
