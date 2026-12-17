package com.timelock.im.sdk

import com.timelock.im.sdk.manager.TLIMChatManager
import com.timelock.im.sdk.model.TLIMCmd
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageDirection
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.sdk.model.TLIMPacket
import com.timelock.im.sdk.network.TLIMAesCipher
import com.timelock.im.sdk.network.TLIMMediaUploader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自研 IM Android SDK 核心协议与算法单元测试（覆盖 iOS 回归测试中的核心契约）。
 */
class TLIMCoreProtocolTest {

    @Test
    fun testPacketSerializeAndNestedErrorCodeParsing() {
        val req = TLIMPacket.create(TLIMCmd.MSG_SEND, "seq-abc-123", JSONObject().put("content", "hi"))
        val json = req.toJsonString()
        assertNotNull(json)

        val parsed = TLIMPacket.fromJsonString(json)
        assertNotNull(parsed)
        assertEquals(TLIMCmd.MSG_SEND, parsed!!.cmd)
        assertEquals("seq-abc-123", parsed.seq)
        assertEquals(0, parsed.code)

        // 嵌套 data.code 兼容（外层 code=0，内层 data.code=1004）
        val nestedAck = """{"cmd":1002,"seq":"seq-1","code":0,"data":{"code":1004,"msg":"Token过期"}}"""
        val ackPacket = TLIMPacket.fromJsonString(nestedAck)
        assertNotNull(ackPacket)
        assertEquals(TLIMCmd.AUTH_ACK, ackPacket!!.cmd)
        assertEquals(1004, ackPacket.code)
        assertEquals("Token过期", ackPacket.msg)
    }

    @Test
    fun testFastJsonRefPlaceholderSkippedInSyncPullAck() {
        val realMsg = JSONObject()
            .put("msgId", "srv_1")
            .put("clientMsgId", "cli_1")
            .put("senderId", "20001")
            .put("receiverId", "10086")
            .put("msgType", 1)
            .put("content", "离线消息")
            .put("serverSeq", 88L)
            .put("timestamp", 1730000000000L)

        val refList = JSONArray().put(JSONObject().put("\$ref", "$.data.list[0]"))
        val data = JSONObject()
            .put("messages", refList)
            .put("list", JSONArray().put(realMsg))

        val extracted = TLIMPacket.extractMessageList(data)
        assertEquals(1, extracted.size)
        val parsed = TLIMMessage.parseFromJson(extracted[0], "10086")
        assertNotNull(parsed)
        assertEquals("20001", parsed!!.conversationId)
        assertEquals(TLIMMessageDirection.RECEIVE, parsed.direction)
        assertEquals("离线消息", parsed.content)
        assertEquals(88L, parsed.serverSeq)
    }

    @Test
    fun testMessageStrictOrderingSameMillisecond() {
        val m1 = TLIMMessage(clientMsgId = "c_b", timestamp = 1000L, serverSeq = 5L)
        val m2 = TLIMMessage(clientMsgId = "c_a", timestamp = 1000L, serverSeq = 4L)
        val m3 = TLIMMessage(clientMsgId = "c_c", timestamp = 1000L, serverSeq = 0L) // 待发无 seq 排最后
        val sorted = listOf(m3, m1, m2).sortedWith(TLIMMessage.STRICT_ORDER_COMPARATOR)
        assertEquals(listOf("c_a", "c_b", "c_c"), sorted.map { it.clientMsgId })
    }

    @Test
    fun testInboxBeforeTimeBoundaryAlgorithm() {
        // 首次翻页：earliest + 1 防止遗漏边界毫秒内未装入本页的消息
        assertEquals(5001L, TLIMChatManager.nextInboxBeforeTime(earliest = 5000L, currentBeforeTime = 0L))
        // 若 +1 等于或超过当前 beforeTime，回退为 earliest
        assertEquals(5000L, TLIMChatManager.nextInboxBeforeTime(earliest = 5000L, currentBeforeTime = 5001L))
        // 若整页落在同一毫秒无法继续推进，返回 0 终止防死循环
        assertEquals(0L, TLIMChatManager.nextInboxBeforeTime(earliest = 5000L, currentBeforeTime = 5000L))
    }

    @Test
    fun testAesCipherRoundTripAndMediaUploadResponseParsing() {
        val rawUrl = "https://cdn.example.com/audio/test.m4a"
        val encrypted = TLIMAesCipher.encrypt(rawUrl, TLIMOptions.DEFAULT_AES_KEY)
        assertNotNull(encrypted)
        assertEquals(rawUrl, TLIMAesCipher.decrypt(encrypted, TLIMOptions.DEFAULT_AES_KEY))

        // 加密音频响应解析
        val audioResp = JSONObject().put("code", 10000).put("data", encrypted)
        val parsedAudio = TLIMMediaUploader.parseMediaReferenceFromResponse(audioResp, allowRelativeKey = false) {
            TLIMAesCipher.decrypt(it, TLIMOptions.DEFAULT_AES_KEY)
        }
        assertEquals(rawUrl, parsedAudio)

        // 图片接口返回加密相对七牛 key，允许相对 key 且必须走解密结果
        val encryptedKey = TLIMAesCipher.encrypt("uploads/2026/img_01.jpg", TLIMOptions.DEFAULT_AES_KEY)
        val imgResp = JSONObject().put("code", 10000).put("data", encryptedKey)
        val parsedKey = TLIMMediaUploader.parseMediaReferenceFromResponse(imgResp, allowRelativeKey = true) {
            TLIMAesCipher.decrypt(it, TLIMOptions.DEFAULT_AES_KEY)
        }
        assertEquals("uploads/2026/img_01.jpg", parsedKey)

        // 音频接口禁止相对 key
        val rejectedAudioKey = TLIMMediaUploader.parseMediaReferenceFromResponse(imgResp, allowRelativeKey = false) {
            TLIMAesCipher.decrypt(it, TLIMOptions.DEFAULT_AES_KEY)
        }
        assertNull(rejectedAudioKey)
    }

    @Test
    fun testPeerReadNotifyIdResolution() {
        val data1 = JSONObject().put("convId", "10086_20001").put("readSeq", 99)
        assertEquals("20001", TLIMChatManager.resolvePeerIdFromReadNotify(data1, "10086"))

        val data2 = JSONObject().put("readerId", "30009").put("readSeq", 12)
        assertEquals("30009", TLIMChatManager.resolvePeerIdFromReadNotify(data2, "10086"))
    }

    @Test
    fun testSystemConversationAndOptionsWsResolution() {
        assertTrue(TLIMConversation.isSystemConversationId("SYSTEM"))
        assertTrue(TLIMConversation.isSystemConversationId("pbcustomer"))
        assertTrue(TLIMConversation.isSystemConversationId("pbCustomerTest"))
        assertFalse(TLIMConversation.isSystemConversationId("20001"))

        val devOpts = TLIMOptions(baseUrl = "http://127.0.0.1:8091")
        assertEquals("ws://127.0.0.1:8091/server/im-ws", devOpts.resolveWebSocketUrl())

        val httpsOpts = TLIMOptions(baseUrl = "https://im.example.com/")
        assertEquals("wss://im.example.com/server/im-ws", httpsOpts.resolveWebSocketUrl())

        val customOpts = TLIMOptions(
            baseUrl = "http://127.0.0.1:8091",
            customWsUrl = "ws://127.0.0.1:8092/im"
        )
        assertEquals("ws://127.0.0.1:8092/im", customOpts.resolveWebSocketUrl())
    }

    @Test
    fun testConversationSummaryAndDraftPriority() {
        val conv = TLIMConversation(
            conversationId = "20001",
            lastMsgContent = "[图片]",
            lastMsgTime = 1730000000000L,
            draftText = "未发出的草稿"
        )
        assertEquals("[草稿] 未发出的草稿", conv.displaySummaryString())

        conv.draftText = null
        assertEquals("[图片]", conv.displaySummaryString())
        assertEquals("[锁计划]", TLIMMessage.summaryForMessageType(TLIMMessageType.PLAN_CARD, "任意标题"))
        assertEquals("[消息已撤回]", TLIMMessage.summaryForMessageType(TLIMMessageType.REVOKED, "原内容"))
    }
}
