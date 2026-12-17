# 环信到 TimeLock 自研 IM 迁移矩阵与差距清单

> 本文是 Android 与 Java 后台共用的迁移验收口径。详细接入步骤见：
> - `AndroidIM/docs/ANDROID_IM_INTEGRATION.md`
> - `linglong-1.0/docs/IM_BACKEND_INTEGRATION.md`

## 1. 总体判断

当前实现适合替换原环信体系中的**单聊消息、系统通知、好友/黑名单约束、离线补拉、已读、撤回、本地会话管理**。

当前实现不适合直接替换环信的**群聊、聊天室、多端在线、长期漫游、完整离线厂商推送、第三方后台 SDK 化接入**。

## 2. Android API 映射

| 环信概念 | TimeLock Android | 无感程度 | 说明 |
| --- | --- | --- | --- |
| `EMOptions` | `TLIMOptions` | 高 | 配置项不同，但初始化职责一致 |
| `EMClient` | `TLIMClient` | 高 | 单例、init/login/logout/manager 入口一致 |
| `EMChatManager` | `TLIMChatManager` | 高 | 单聊、会话、已读、撤回、同步核心能力一致 |
| `EMUserInfoManager` | `TLIMUserInfoManager` | 中高 | 本地资料和批量拉取一致；字段模型不同 |
| `EMConnectionListener` | `TLIMConnectionListener` | 高 | 增加踢线和 Token 失效细分回调 |
| `EMMessageListener` | `TLIMMessageListener` | 高 | 收消息、状态变化、撤回、已读回调 |
| `EMConversationListener` | `TLIMConversationListener` | 高 | 会话刷新和总未读变化 |
| `EMMessage` | `TLIMMessage` | 中高 | 字段更贴近 TimeLock 业务，不是环信字段镜像 |
| `EMConversation` | `TLIMConversation` | 中高 | 本地以 peerUserId 为会话 key |
| `EaseIM/ChatUIKitClient` | `TLIMUIKit` | 高 | 初始化、Provider、打开聊天页模式一致 |
| `EaseConversationListFragment` | `TLIMConversationListFragment` | 高 | 可直接嵌入 |
| `EaseChatActivity/EaseChatFragment` | `TLIMChatActivity/TLIMChatFragment` | 高 | UI 结构类似，业务事件由 Provider 接管 |

结论：熟悉环信的 Android 开发者可以按相同分层迁移，但不是包名级兼容；不能只做 import 替换。

## 3. Android 不支持或需重新设计的能力

| 能力 | 当前状态 | 接入建议 |
| --- | --- | --- |
| 群聊/聊天室 | 未实现 | 不要迁移；需要单独协议和表设计 |
| 多端同时在线 | 未实现，单点登录 | 若需要多端，服务端 SessionManager 必须重构 |
| 长期消息漫游 | 7 天保留 | 需要调整保留期、存储和分页策略 |
| Android 厂商推送 | 已实现 (国内厂商通道) | 华为/荣耀/小米/OPPO/vivo/魅族已接入自研后台路由；不接 FCM/第三方聚合。宿主需集成厂商 SDK 并上报 token+通道，服务端配置凭证后启用 |
| 视频拍摄发送 | 协议/UI 部分具备，SDK 便捷发送入口不足 | 补 `sendVideoMessage` 及录制流程 |
| 引用消息 UI | 服务端 ext 已支持，Android UI 不完整 | 需要补引用气泡和点击跳转 |
| 对端已读离线恢复 | 不完整 | 服务端会话列表需补 `peerReadSeq` |
| 超级 VIP 精确类型 | 不完整 | 用户资料接口需显式返回 `vipType` |

## 4. Java 后台迁移矩阵

| 环环信调用 | 自研后台行为 | 无感程度 |
| --- | --- | --- |
| `HXService.userRegister` | 更新本地 `TbHxUser` 兼容记录 | 高 |
| `HXService.sendMsg` | `IMService.sendPeerMessage` 发送文本 | 高 |
| `HXService.sendSysMsg` | `IMService.sendSysMsg` 发送系统消息 | 高 |
| `HXService.addFriend/moveFriend` | 本地好友关系表 | 中高 |
| `HXService.doBlack/removeBlockUser` | 本地黑名单表 | 中高 |
| `HXService.changeUserPassword` | 仅维护兼容密码，不参与真实鉴权 | 中 |
| `HXService.changeUserNickName` | 更新兼容昵称 | 中 |
| 环信 REST Token/好友/群管理 | 无完整等价物 | 低 |

后台切换方式：

```properties
im.provider=self
```

原业务仍注入 `HXService` 即可，但必须检查返回值 `false` 和异常处理。

## 5. 后台部署必须明确的决策

1. **WebSocket 主入口**：Spring WS `/server/im-ws` 与 Netty `im.ws.port` 二选一作为长期主入口。
2. **独立后台 SDK**：当前不存在 Maven artifact；外部服务接入前要先定义 facade/SPI。
3. **推送体系**：APNs 已具备；Android 国内厂商推送已具备 (设备平台/通道路由已实现)，宿主仍需完成厂商 SDK 集成与凭证配置。
4. **消息保留期**：默认 7 天，是否满足产品合规和用户体验要求。
5. **密钥治理**：历史配置中的密钥不应继续硬编码在仓库，应迁移并轮换。

## 6. 联调验收最小集合

Android 与后台至少共同验证：

- AUTH 成功、失败、过期、踢线。
- 文本/图片/语音/计划卡片发送与 ACK。
- 相同 `clientMsgId` 重试不产生重复消息。
- 接收方 `MSG_PUSH_ACK` 能取消补推。
- `2009` 后才展示对端已读。
- 2 分钟内撤回成功，超时失败。
- 断网、杀进程、重登后的补拉。
- 清空历史后不再恢复墓碑前消息。
- 单点登录时旧设备收到 `1005`。
- REST `code=10000` 且 AES data 能解密。

## 7. 建议实施顺序

1. 先按现有文档完成 Android 单聊和后台 `im.provider=self` 灰度。
2. 补服务端 `peerReadSeq` 和用户资料 `vipType`。
3. 明确 WS 单入口，保留协议一致性自动化测试。
4. 宿主完成厂商推送 SDK 集成与联调后，再调整 `disconnectInBackground=true`。
5. 若需要外部 Java 服务接入，再抽独立后台 IM facade/Maven module。
