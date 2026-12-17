# TimeLock Android IM SDK / UIKit 接入文档

> 适用版本：`AndroidIM` 当前工作区版本（Demo `versionName=6.2.0`）。本文按实际代码审查结果编写，目标是让原来熟悉环信 Android SDK / EaseIM Demo 的开发者可以按相同分层和调用习惯接入自研 IM。

---

## 1. 接入结论与边界

### 1.1 已经可以无感迁移的能力

当前 Android 工程采用与环信官方 Android 体系一致的三层结构：

```text
timelock-im-sdk     核心 IM SDK      对标 hyphenate-chat
timelock-im-uikit   聊天 UI 组件     对标 EaseChatUIKit
app                 完整 Demo        对标 EaseIM Demo
```

核心单聊能力已经按环信风格封装：`init`、`login`、`logout`、`chatManager()`、`userInfoManager()`、Listener/Callback、消息对象、会话对象、离线同步、撤回、已读回执、草稿、置顶、本地 SQLite 隔离。

### 1.2 不应按环信能力默认假设的功能

以下能力当前没有实现或没有完整产品入口，接入时不要按环信 SDK 直接迁移：

- 群聊、聊天室、多端同时在线、消息漫游多年存储。
- FCM 及任何第三方聚合推送。离线推送仅支持国内厂商通道（华为/荣耀/小米/OPPO/vivo/魅族），由自研后台直连各厂商推送服务；推送通道集成是宿主 App 的工作，SDK 只负责 token 上报。
- 视频消息拍摄的完整业务入口；协议和 UI 有兜底展示，但 SDK 没有 `sendVideoMessage` 便捷工厂。
- 引用回复 UI；服务端已规范 `ext.reply_*`，Android UIKit 当前未提供完整引用气泡。
- SDK 发布制品。当前没有配置 `maven-publish` 或版本化 AAR 发布，宿主需要源码依赖或自行发布私有 Maven。

### 1.3 本次审查发现的兼容性注意点

1. 服务端会话列表目前不会返回稳定 `peerReadSeq`，因此对端已读水位主要依赖实时 `2009`；App 重装或跨设备恢复时不保证完整还原。
2. `TLIMUserInfoManager` 只能根据 `vipDays/vipFlag` 推断普通 VIP，不能完整还原服务端 `_vipType=102` 的超级 VIP 精确类型；需要后端在用户资料接口补充明确 `vipType`。
3. 本地消息保留策略按 7 天设计，不适合当长期消息漫游方案。
4. `im-ws` 默认走业务端口 Spring WebSocket；Netty 8092 是服务端可选实现，不是 Android 默认地址。

---

## 2. 环境要求

- JDK 17
- Android SDK 34
- `minSdkVersion 23`
- Kotlin 2.0.21 / AGP 8.7.2（源码直接引入时建议保持一致）
- 后端需要已启用 `im.provider=self`，并暴露 `/server/im-ws` 与 `/server/im-manage/**`

SDK manifest 已合并权限：

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
```

UIKit 额外合并：

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.CAMERA" />
```

如果使用 HTTP 测试服，宿主需要允许 cleartext；生产建议改为 HTTPS/WSS。

---

## 3. 模块引入方式

### 3.1 源码依赖（当前推荐）

把 `timelock-im-sdk` 和 `timelock-im-uikit` 拷贝或放入宿主工程，然后在宿主 `settings.gradle(.kts)`：

```kotlin
include(":timelock-im-sdk")
include(":timelock-im-uikit")
```

App 模块依赖：

```kotlin
dependencies {
    implementation(project(":timelock-im-uikit")) // 会 api 透出 timelock-im-sdk
}
```

只需要核心 SDK、不用 UIKit 时：

```kotlin
dependencies {
    implementation(project(":timelock-im-sdk"))
}
```

### 3.2 私有 Maven / AAR

当前工程尚未提供发布配置。若团队需要真正“一条依赖无感接入”，建议后续为两个 library 增加 `maven-publish` 并发布版本化 AAR；不要直接拷贝 `app` Demo 代码到生产宿主。

---

## 4. 初始化（对标 EMClient + EaseIM）

在宿主 `Application.onCreate()` 初始化一次：

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        val options = TLIMOptions(
            baseUrl = "https://your-api.example.com",
            enableSelfIM = true,
            disconnectInBackground = false, // 未接厂商推送前建议 false
            enableDebugLog = BuildConfig.DEBUG,
            tokenRefreshHandler = TLIMTokenRefreshHandler { callback ->
                AuthCenter.refreshToken { ok, newToken ->
                    callback(ok && !newToken.isNullOrEmpty(), newToken)
                }
            }
        )

        TLIMUIKit.init(this, options)
    }
}
```

配置项含义：

| TLIMOptions | 说明 |
| --- | --- |
| `baseUrl` | REST 根地址；不要带 `/server/im-ws` |
| `customWsUrl` | 可选自定义 WS 地址；为空自动推导为 `ws(s)://host/server/im-ws` |
| `aesKey` | REST `data` 解密 key，必须与后端配置一致 |
| `enableSelfIM` | 自研 IM 灰度开关 |
| `disconnectInBackground` | 后台 3 秒宽限期后是否断开 WS；没有厂商推送时应设 `false` |
| `appVersion` | 会放入 HTTP `sysVersion` 和 WS AUTH |
| `tokenRefreshHandler` | WS 返回鉴权失败时刷新业务 JWT |

---

## 5. 登录、登出与连接状态

### 5.1 宿主已经完成业务登录（推荐）

业务登录成功并拿到 `userId + JWT token` 后：

```kotlin
TLIMClient.getInstance().login(
    userId = userId,
    token = token,
    nickname = nickname,
    avatarUrl = avatarUrl,
    callback = object : TLIMCallback {
        override fun onSuccess() {
            // 本地库已打开；连接在后台建立
        }

        override fun onError(code: Int, error: String) {
            // 参数或本地状态错误
        }
    }
)
```

### 5.2 需要验证凭据后再进入应用

Demo 手工输入凭据时使用：

```kotlin
TLIMClient.getInstance().loginAndWaitForAuth(
    userId = userId,
    token = token,
    nickname = nickname,
    callback = object : TLIMCallback {
        override fun onSuccess() {
            // 已收到 1002 AUTH_ACK，本地库已打开
        }

        override fun onError(code: Int, error: String) {
            // 鉴权失败或 20 秒超时
        }
    }
)
```

### 5.3 监听连接、踢线与 Token 失效

```kotlin
val listener = object : TLIMConnectionListener {
    override fun onConnected() {}
    override fun onDisconnected(errorCode: Int, reason: String?) {}
    override fun onTokenExpired(code: Int, message: String?) {
        // 通知宿主重新登录或刷新业务 Token
    }
    override fun onKickedByOtherDevice(message: String?) {
        // 单点登录被踢，跳回登录页
    }
}
TLIMClient.getInstance().addConnectionListener(listener)
```

退出登录：

```kotlin
TLIMClient.getInstance().logout()
```

销号或需要彻底清除本地数据：

```kotlin
TLIMClient.getInstance().clearLocalDataAndLogout(userId = currentUserId, shouldLogout = true)
```

---

## 6. UIKit 快速接入

### 6.1 嵌入会话列表

```kotlin
supportFragmentManager.beginTransaction()
    .replace(R.id.container, TLIMConversationListFragment())
    .commit()
```

### 6.2 打开单聊页

```kotlin
TLIMUIKit.startSingleChat(
    context = context,
    peerUserId = "20001",
    peerUserName = "对方昵称",
    peerUserAvatar = "对方头像 URL"
)
```

### 6.3 业务 Provider 注入

UIKit 默认 Provider 已按 TimeLock 现有业务接口实现。若宿主已有统一网络层/好友体系，应替换而不是重写聊天 UI：

```kotlin
TLIMUIKit.userProvider = myUserProvider
TLIMUIKit.friendProvider = myFriendProvider
TLIMUIKit.planCardProvider = myPlanCardProvider
TLIMUIKit.chatEventListener = object : TLIMChatEventListener {
    override fun onAvatarClick(context: Context, userId: String) {
        // 打开宿主用户主页
    }
}
```

---

## 7. 核心消息 API

### 7.1 注册消息监听

```kotlin
val messageListener = object : TLIMMessageListener {
    override fun onMessageReceived(messages: List<TLIMMessage>) {}
    override fun onMessageStatusChanged(message: TLIMMessage, status: TLIMMessageStatus) {}
    override fun onMessageRecalled(messages: List<TLIMMessage>) {}
    override fun onConversationRead(conversationId: String, readSeq: Long) {}
}
TLIMClient.getInstance().chatManager().addMessageListener(messageListener)
```

### 7.2 发送消息

```kotlin
val chatManager = TLIMClient.getInstance().chatManager()

chatManager.sendTextMessage("你好", toUserId = peerId)

chatManager.sendImageMessage(
    imageUri = uri,
    toUserId = peerId,
    progress = { percent -> },
    callback = object : TLIMValueCallback<TLIMMessage> {
        override fun onSuccess(value: TLIMMessage) {}
        override fun onError(code: Int, error: String) {}
    }
)

chatManager.sendVoiceMessage(audioFilePath, durationSeconds, peerId)

chatManager.sendPlanCardMessage(
    planId = planId,
    title = title,
    planType = planType,
    statusDesc = statusDesc,
    toUserId = peerId,
    shareCode = shareCode
)
```

### 7.3 媒体上传契约

SDK 内部会自动处理媒体上传，宿主通常不需要直接调用：

| 消息 | SDK 使用接口 | multipart 字段 | 返回约定 |
| --- | --- | --- | --- |
| 图片 | `POST /server/file-manage/upload-img` | `imgFile` | 允许返回完整 URL 或七牛相对 key；服务端发送前可补全域名 |
| 语音 | `POST /server/common/upload-audio` | `file` + 可选 `duration` | 当前 Android 要求最终可解析为完整 HTTP(S) URL |

注意：后台还存在 `/server/file-manage/upload-audio` 与两个 `upload-video` 等价入口，但 Android 当前固定使用 `/server/common/upload-audio` 上传语音。若宿主自定义上传链路，应保持返回结构仍是 `ResultVO.data` 字符串，并兼容全局 AES 加密。

### 7.4 会话、历史、已读、撤回

```kotlin
val conversations = chatManager.getAllConversations()
val messages = chatManager.getMessagesBefore(peerId, anchorMessage, limit = 20)

chatManager.markConversationAsRead(peerId)
chatManager.pinConversation(peerId, true)
chatManager.saveDraft(peerId, draftText)
chatManager.deleteConversation(peerId)

chatManager.recallMessage(message, object : TLIMCallback {
    override fun onSuccess() {}
    override fun onError(code: Int, error: String) {}
})
```

远端历史兜底：

```kotlin
chatManager.fetchRemoteHistory(
    conversationId = peerId,
    beforeSeq = oldestServerSeq,
    limit = 20,
    callback = object : TLIMValueCallback<List<TLIMMessage>> {
        override fun onSuccess(value: List<TLIMMessage>) {}
        override fun onError(code: Int, error: String) {}
    }
)
```

---

## 8. 离线同步与本地存储

SDK 登录后会：

1. 建立 WebSocket 并完成 `1001/1002` 鉴权。
2. 触发 `3001/3002` 增量同步。
3. 先按近期会话 `lastSeq` 逐会话补拉，再按 inbox `beforeTime` 回扫新会话和撤回。
4. 处理发送失败/发送中的 Outbox。
5. 拉取 `/server/im-manage/conversations` 对齐已读与置顶状态。

本地 SQLite 按 `userId` 分库，包含：

- `t_im_message`
- `t_im_conversation`
- `t_im_sync_cursor`
- `t_im_deleted_message`

切号不会互相污染；销号应调用 `clearLocalDataAndLogout`。

---

## 9. 通知、后台策略与国内厂商离线推送

### 9.1 离线推送架构

服务端已内置自研国内厂商推送路由（**不接 FCM、不用第三方聚合推送**），支持华为/荣耀/小米/OPPO/vivo/魅族六家通道。分工与当年接环信时一致：

```text
宿主 App:  集成厂商推送 SDK -> onNewToken 回调拿到 token
IM SDK:    setDeviceToken(token, channel) -> AUTH 上报 devicePlatform=android + pushChannel
服务端:    按 pushChannel 路由到对应厂商推送服务 -> 通知栏展示
用户点击:  拉起 App -> IM SDK 重连 + 离线同步 (链路现成)
```

### 9.2 宿主接入步骤

1. 在厂商开放平台为应用开通推送服务，拿到凭证（appId/appKey/appSecret 等）交给后台配置。
2. 按厂商文档集成对应推送 SDK（华为 HMS Push Kit / 小米 MiPush / OPPO PUSH / vivo PUSH / 荣耀推送 / 魅族推送）。
3. 在 token 回调中上报给 IM SDK：

```kotlin
// 华为示例 (HmsMessageService.onNewToken 内)
TLIMClient.getInstance().setDeviceToken(token, TLIMPushChannel.HUAWEI)

// 通用写法：按设备厂商自动推断通道 (仅代表性默认，集成哪家通道由宿主决定)
val channel = TLIMPushChannel.fromManufacturer()
TLIMClient.getInstance().setDeviceToken(token, channel)
```

4. token 刷新时厂商 SDK 会再次回调，重复调用即可；SDK 持久化缓存并在已鉴权连接上自动补绑。
5. 通道与 token 对应关系：

| 通道 | token 名称 | 厂商 SDK 回调 |
| --- | --- | --- |
| huawei | pushToken | `HmsMessageService.onNewToken` |
| honor | pushToken | `HonorMessageService.onNewToken` |
| xiaomi | regId | `MiPushClient` 注册回调 / `onReceiveRegisterResult` |
| oppo | registrationId | `PushCallback` onRegister |
| vivo | regId | `PushClient` turnOnPush 回调 |
| meizu | pushId | `MzPushMessageReceiver` onRegisterStatus |

6. 进程杀死后能否收到推送取决于厂商通道，与 IM SDK 进程状态无关——这正是该方案的价值。

### 9.3 注意事项

- **不要在未接推送前把 `disconnectInBackground` 设为 `true`**；接入推送并通过真机验证后再打开。
- 一台设备通常只需集成与本机厂商一致的一家通道；`TLIMPushChannel.fromManufacturer()` 只是便利推断，不能替代宿主对 HMS Core 缺失等场景的判断。
- 同一设备换厂商 ROM/刷机后 token 与通道可能失配，以厂商 SDK 实际回调为准。
- 服务端凭证未配置的通道，离线推送跳过（不影响在线消息）。联调时先看服务端启动日志确认通道已启用。
- 各家对通知栏消息有类目/配额限制（IM 类消息需在厂商平台申请"服务与通讯/系统消息"类别），详见后台接入文档 4.4 节。

### 9.4 进程存活时的行为（不变）

- `DemoSessionStore.buildOptions()` 中 `disconnectInBackground=false`。
- 进程存活且网络可用时，退后台仍可通过 WebSocket 收消息并弹出本地通知。

---

## 10. Demo 运行与验证

```bash
cd AndroidIM
./gradlew :app:assembleDebug
./gradlew :timelock-im-sdk:testDebugUnitTest :app:testDebugUnitTest
```

Demo 支持三种方式：

1. `userId + token` 直连真实服务。
2. 手机号密码通过 `/server/user-manage/login` 获取凭据。
3. 离线 UI 体验模式，不产生真实网络请求。

本机审查时测试命令因缺少 `ANDROID_HOME` 或 `local.properties` 未能执行；这不代表测试失败。接入前应在 Android Studio/SDK 环境完整跑通。

---

## 11. 迁移自环信时的调用替换表

| 原环信调用 | 自研 IM 替换 |
| --- | --- |
| `EMClient.getInstance().init(context, options)` | `TLIMClient.getInstance().init(context, options)` 或 `TLIMUIKit.init(...)` |
| `EMClient.getInstance().login(...)` | `TLIMClient.getInstance().login(...)` / `loginAndWaitForAuth(...)` |
| `EMClient.getInstance().logout(...)` | `TLIMClient.getInstance().logout()` |
| `EMClient.getInstance().chatManager()` | `TLIMClient.getInstance().chatManager()` |
| `EMClient.getInstance().userInfoManager()` | `TLIMClient.getInstance().userInfoManager()` |
| `EMConnectionListener` | `TLIMConnectionListener` |
| `EMMessageListener` | `TLIMMessageListener` |
| `EMConversationListener` | `TLIMConversationListener` |
| `EMMessage.createTxtSendMessage(...)` | `TLIMMessage.createTextSendMessage(...)` 或 `sendTextMessage(...)` |
| `EaseConversationListFragment` | `TLIMConversationListFragment` |
| `EaseChatActivity` | `TLIMChatActivity` / `TLIMUIKit.startSingleChat(...)` |

不要只做类名替换后默认所有环信 API 都存在；涉及群组、聊天室、多端、漫游、联系人事件和推送的高级能力需要另行设计。
