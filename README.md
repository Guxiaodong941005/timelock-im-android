# TimeLock (凌笼) Android IM SDK、UIKit 与 Demo

基于当前仓库最新 iOS 自研 IM 代码（`TimePlan/TimeLock/Modules/IM/`）完整移植封装，采用**环信官方 Android SDK + EaseChatUIKit + EaseIM Demo** 经典三层架构与调用风格，UI 视觉与交互 1:1 对齐最新 iOS IM 设计。

> **公开仓库安全说明**：仓库中的 `127.0.0.1`、`im.example.com`、`cdn.example.com` 和 `CHANGE_ME_16BYTE` 都是占位值，不是可用环境。生产接入时必须在宿主 App 中显式传入自己的 `baseUrl/customWsUrl/aesKey`；不要把真实后端密钥、推送证书或用户 Token 提交到本仓库。

---

## 一、模块架构

```text
AndroidIM/
├── timelock-im-sdk/      # 核心 IM SDK（对标环信 hyphenate-chat）
├── timelock-im-uikit/    # 带 UI 的 IM 组件库（对标环信 EaseChatUIKit，复刻最新 iOS UI）
└── app/                  # 完整可运行的 IM Demo App（对标环信 EaseIM Android Demo）
```

### 与环信官方 Android 体系对照表

| 环信官方 Android 组件 | TimeLock Android IM 对应类 | 说明 |
| --- | --- | --- |
| `EMOptions` | `TLIMOptions` | 服务地址、自定义 WS、AES 密钥、日志与后台策略 |
| `EMClient` | `TLIMClient` | 全局入口单例：`init` / `login` / `logout` / `chatManager()` / `userInfoManager()` |
| `EMChatManager` | `TLIMChatManager` | 消息收发、离线同步、Outbox、撤回、已读回执、远端历史、置顶/删除 |
| `EMUserInfoManager` | `TLIMUserInfoManager` | 内存 + 本地用户资料缓存、600s TTL 刷新、300s 失败冷却 |
| `EMConnectionListener` | `TLIMConnectionListener` | 连接状态、Token 过期、单点登录踢线 (`cmd=1005`) |
| `EMMessageListener` | `TLIMMessageListener` | 新消息、发送状态更新、撤回通知、对端已读通知 (`cmd=2009`) |
| `EMConversationListener` | `TLIMConversationListener` | 会话列表更新、总未读数变更 |
| `EaseIM` / `ChatUIKitClient` | `TLIMUIKit` | UIKit 初始化、可插拔 `User/Friend/PlanCard` Provider、快捷路由 |
| `EaseConversationListFragment` | `TLIMConversationListFragment` | 会话列表（含顶部陌生人消息聚合入口、系统通知置顶、好友会话） |
| `EaseChatFragment` / `EaseChatActivity` | `TLIMChatFragment` / `TLIMChatActivity` | 单聊主界面（加好友横幅、全消息类型气泡、底部输入栏/表情/插件/录音 HUD） |

---

## 二、协议与 iOS 1:1 对齐清单

### 1. 通信协议与状态机（`timelock-im-sdk`）
- **WebSocket 协议命令字**：`1001/1002` AUTH、`1003/1004` HEARTBEAT、`1005` AUTH_KICK、`2001/2002` MSG_SEND、`2003/2004` MSG_PUSH、`2005/2006` MSG_READ、`2007/2008` MSG_REVOKE、`2009` MSG_READ_NOTIFY、`3001/3002` SYNC_PULL。
- **连接可靠性**：20s 心跳 + 8s 半开探测；8s ACK 超时与 `seq` + `cmd+1` 精确匹配；鉴权前排队队列；401/1004 触发一次 Token 刷新保护；指数退避重连（1s~30s + 抖动）；`ConnectivityManager` 网络切换感知；SDK 的 `disconnectInBackground` 默认开启，超出 3 秒宽限期后断连。Demo 未内置厂商推送 SDK (接入为宿主工作，见接入文档第 9 章)，已显式关闭此选项。
- **离线增量同步**：近期 7 天会话 4 路有界并发按 `lastSeq` 逐页补齐 + 收件箱按 `beforeTime` 回扫（水位回退 5 分钟覆盖离线撤回，`earliest + 1` 处理同毫秒边界）+ FastJSON `{"$ref": ...}` 占位数组过滤 + `GET /server/im-manage/conversations` 已读与置顶对齐。
- **本地 SQLite（按 `userId` 隔离）**：`t_im_message`、`t_im_conversation`、`t_im_sync_cursor`、`t_im_deleted_message` 四张表，复合游标 `(timestamp, effectiveSeq, client_msg_id)` 分页、本地删除墓碑防复活、单向撤回状态保护。
- **REST & 媒体上传**：内置 `TLIMAesCipher`（AES-128-ECB/PKCS5Padding，默认密钥 `CHANGE_ME_16BYTE`），支持图片 <= 1600px 白底 JPEG 压缩上传 (`/server/file-manage/upload-img`) 与语音上传 (`/server/common/upload-audio`)，以及相对 key 解密校验。

### 2. 最新 iOS 风格 UI（`timelock-im-uikit`）
- **色板与气泡**：页面背景 `#F8FAFC`，发送气泡天蓝 `#38BDF8`（16dp 圆角、白字），接收气泡纯白 `#FFFFFF`（16dp 圆角、`#111111` 文本），头像 40dp/48dp 圆形，失败红感叹号 `#EF4444`，气泡左下角 `#94A3B8`「已读」标签。
- **完整消息类型**：文本（兼容环信 `[):]` 历史表情符转换 + URL 链接点击）、图片（等比动态尺寸 + 全屏 `ViewPager2` 大图浏览）、语音（60~160dp 动态宽度 + 3 帧声波播放动画 + `#EF4444` 未听红点 + M4A/AAC 录制与 MD5 缓存）、视频兜底卡片（`#1E293B` + 播放页）、锁计划任务卡片（`#E2E8F0` 描边、`#0284C7` 标签、`#38BDF8` 详情提示）、撤回/系统灰色胶囊（`#EBEBEB`）。
- **会话与聊天交互**：顶部「陌生人消息」聚合入口与独立「陌生人聊天」页（昵称默认 `#5FD8FF`）、系统通知紫 `#7700FF` / VIP 红 `#FF0000` / 超级 VIP 铜 `#CD7F32`、星标好友图标、置顶灰底 `#F4F6F9`、草稿自动保存恢复、非好友顶部加好友横幅、2 分钟内长按撤回、35 项 Emoji 面板、照片/拍摄/锁计划扩展面板、上滑取消与最后 10 秒倒计时录音 HUD。

---

## 三、宿主 App 快速接入示例

### 1. 在 `Application.onCreate()` 初始化

```kotlin
val options = TLIMOptions(
    baseUrl = TLIMOptions.DEFAULT_DEV_BASE_URL, // 测试服 http://127.0.0.1:8091
    enableSelfIM = true,
    disconnectInBackground = false, // 未接厂商推送前保持连接；接入推送并验证后再改为 true
    enableDebugLog = BuildConfig.DEBUG,
    tokenRefreshHandler = TLIMTokenRefreshHandler { callback ->
        // 鉴权 1004/401 时刷新业务 Token 后回调
        myAuthService.refreshToken { ok, newToken -> callback(ok, newToken) }
    }
)
TLIMUIKit.init(this, options)
```

### 2. 登录与登出

宿主已验证当前账号时，`login` 会立即打开本地数据库。手动输入或从 Demo 缓存恢复的凭据请使用 `loginAndWaitForAuth(userId, token, nickname, callback)`。收到服务端鉴权成功回执后才会打开用户库，此时可在 `onSuccess` 中保存登录态并展示历史记录。鉴权失败或 20 秒超时会调用 `onError`。

`connectSocket = false` 仅用于离线演示。该模式禁用 SDK 的 REST 请求和 WebSocket，消息发送和撤回只更新本地数据。Demo 使用独立账号 `TimeLockOfflineDemo`，旧版演示会话重新生成示例数据，不读取或清理原账号的聊天记录。

```kotlin
TLIMClient.getInstance().login(
    userId = currentUserId,
    token = currentToken,
    nickname = currentNickname,
    avatarUrl = currentAvatar
)

// 退出登录
TLIMClient.getInstance().logout()
```

### 3. 嵌入会话列表与打开单聊页

```kotlin
// 方式 1：直接在主 Tab 嵌入会话列表 Fragment
supportFragmentManager.beginTransaction()
    .replace(R.id.container, TLIMConversationListFragment())
    .commit()

// 方式 2：一行代码跳转单聊页面
TLIMUIKit.startSingleChat(context, peerUserId = "20001", peerUserName = "林晓晴")
```

### 4. 后台通知与补收

Demo 在真实账号登录后申请 Android 13 及以上系统的通知权限。在「我的」中可查看通知状态并跳转到系统设置。小米手机请允许「聊天消息」通知，需要横幅时打开悬浮通知。若锁屏后连接中断，可将应用的后台省电策略设为「无限制」。

- `MessageNotifications` 通过 `chatManager().incomingMessageHandler` 获取每批每个会话最新的首次入库未读消息。前台、离线演示、免打扰、撤回、重复消息和退后台之前的历史补拉保持静默。
- 按 Home 退到后台，等待至少 5 秒再从对端发送。连接正常时应出现系统通知，点击后应打开对应聊天。关闭通知权限重测，消息仍应入库。
- 回到前台且连接仍可用时会强制增量同步。进程回收后重新打开，客户端先鉴权再恢复历史和补拉。无需 Google Play 服务。进程冻结、回收或被强行停止后无法靠 WebSocket 实时提醒，服务端已支持国内厂商通道离线推送 (华为/荣耀/小米/OPPO/vivo/魅族)，宿主集成厂商推送 SDK 并调用 `setDeviceToken(token, TLIMPushChannel.X)` 即可覆盖进程已回收的情况，详见接入文档第 9 章。

---

## 四、运行 Demo 与单元测试

1. 使用 **Android Studio**（JDK 17，Android SDK 34）打开 `AndroidIM/` 目录。
2. 运行 `:app` 模块：
   - **真实联调**：选择测试服 `http://127.0.0.1:8091`（或自定义 WS 地址），通过 `userId + token` 或手机号密码登录，即可与 iOS 真机双向互通。
   - **零后端体验**：点击登录页底部「离线 UI 体验模式」，立即预览包含好友/陌生人/系统通知与全类型消息气泡的完整 UI。
3. 运行 SDK 和 Demo 的本地测试。首次执行时 Robolectric 需要下载 Android 测试运行环境。
   ```bash
   ./gradlew :timelock-im-sdk:testDebugUnitTest :app:testDebugUnitTest
   ```
