# AutoExpenseForwarder（消费自动入账助手）

一款极简、安全优先的原生 Android（Kotlin + Jetpack Compose）消费通知自动捕获与 Webhook 推送工具。本地监听银行动账短信、银行 App 推送、微信支付通知与支付宝消费通知，经过代码级不可关闭的验证码/敏感口令硬拦截后，默认按 **2 分钟窗口自动攒批**，通过加密 HTTPS Webhook 一次性推送给个人记账 Agent / 服务端统一归并入账。

---

## 核心特性

- **4 路消费通知捕获**：
  - 银行动账短信（内置工行 `95588`、招行 `95555`，严格拒绝个人 11 位手机号，支持长短信多 PDU 合并与进阶补充短号）；
  - 银行 App 动账推送（内置工商银行 `com.icbc`、招商银行 `cmb.pb`，支持进阶补充包名）；
  - 微信支付通知（`com.tencent.mm` 四重结构门禁：严格校验官方标题、官方支付凭证前缀、金额形态与非群聊元数据，隔离普通好友私聊与群聊）；
  - 支付宝消费通知（`com.eg.android.AlipayGphone`，精准匹配真实付款/消费/退款，过滤营销通知）。
- **2 分钟全量延时攒批（Batching）**：
  - 取消发送端跨渠道同金额去重（仅保留 **20 秒** 单渠道一字不差系统回调防抖），保留同一笔消费来自不同渠道的互补信息（商户、卡尾号、余额、金额），默认攒满 **2 分钟** 一次性封批为 1 条 `expense.batch` 发出，减少服务端/大模型唤醒次数；
  - 同步支持 **长攒 5 分钟（90 秒静默 / 5 分钟封顶）** 与 **立即直推（单条 `expense.detected`）** 两种备选档位；
  - 单批硬上限 **20 笔** 且 **UTF-8 ≤ 44,000 字节**，单条原文按 UTF-8 字符边界安全截断至 ≤ 4,000 字节；
  - 持久化存储于本地 Room 数据库，在进程重启或恢复网络后继续处理本地队列，接收端可使用幂等标识避免重复入账。
- **双协议 HTTPS Webhook 支持**：
  - **OpenBot 模式（默认）**：精确字节 `HMAC-SHA256` 签名（`x-openbot-timestamp`、`x-openbot-delivery-id`、`x-openbot-signature`），请求体严格遵守 `{ "type", "occurredAt", "data" }` 三字段顶层信封；
  - **OpenMausBot 模式**：`Authorization: Bearer <secret>` + `Idempotency-Key` + `X-Event-Type`，支持粘贴完整能力地址（`https://<host>/hooks/wh_xxx/<secret>`）时自动剥离纯净 URL 与密钥，密钥绝不落盘到 URL 偏好项；
  - 智能分级重试：`200`/`202` 出队，`429`（遵循 `Retry-After` 并夹紧退避）与 `5xx`/网络异常支持最长 24 小时 / 15 次指数退避自动补发，`409` 暂停保护留队，`401`/`404`/`410` 明确告警。
- **现代极简双主题 UI & 后台隐身**：
  - Material 3 + Jetpack Compose 自动适配浅色 / 深色双主题，配备动态攒批倒计时条、权限体检与自适应桌面图标；
  - 支持动态切换「从最近任务隐藏」开关（运行时 `setExcludeFromRecents`，无需隐藏桌面图标、零新增权限）。

---

## 安全与隐私设计

1. **不可关闭的代码级 12 词硬拦截**：在入暂存仓前（SafetyGate #1）、封批后（SafetyGate #2A）及 HTTPS 发包前（SafetyGate #2B）三道拦截，对原文及去空白/零宽字符规范化文本扫描 `验证码`、`校验码`、`动态密码`、`动态码`、`确认码`、`授权码`、`安全码`、`登录`、`口令`、`密码`、`OTP`、`verification`。命中即丢弃，**绝不写入数据库、队列、历史记录或 Logcat**，且界面不提供关闭入口。
2. **密钥加密存储**：Webhook 密钥经 `AndroidKeyStore`（`AES-256-GCM`，12B IV + 密文 + 16B Tag）加密后存入私有 DataStore，保存后绝不回显明文；禁用云备份（`allowBackup="false"`），SQLite 启用 `PRAGMA secure_delete=ON`，Release 启用 `FLAG_SECURE`、强制 HTTPS 并关闭 HTTP 重定向与调试注入入口。
3. **最小权限原则**：仅声明 `INTERNET`、`ACCESS_NETWORK_STATE`、`RECEIVE_SMS`、`READ_SMS`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED` 与 `BIND_NOTIFICATION_LISTENER_SERVICE`；显式移除 `FOREGROUND_SERVICE` 与 `WAKE_LOCK`，不使用无障碍服务，无任何第三方广告/统计 SDK。

---

## 项目结构

```text
android/
├── app/
│   ├── schemas/        # Room 数据库迁移 Schema（v1 -> v2 -> v3）
│   └── src/
│       ├── main/       # Kotlin 核心引擎、Room 队列、Webhook 协议与 Compose UI
│       ├── debug/      # 仅 Debug 构建可见的本地测试注入入口
│       ├── test/       # JVM 单元测试（55+ 用例）
│       └── androidTest/# UI 与数据库迁移端到端插桩测试
└── acceptance/         # 本地环回假 Webhook 端到端与静态安全审计脚本
```

---

## 本地构建与测试

### 环境要求
- JDK 17
- Android SDK（`compileSdk = 35`，`minSdk = 26`，`targetSdk = 35`）

### 构建与单元测试
```bash
cd android
./gradlew --no-daemon clean testDebugUnitTest assembleDebug assembleRelease
```

Windows PowerShell：
```powershell
cd android
.\gradlew.bat --no-daemon clean testDebugUnitTest assembleDebug assembleRelease
```

---

## Webhook 数据格式示例（`expense.batch`）

```json
{
  "type": "expense.batch",
  "occurredAt": "2026-11-27T02:20:00Z",
  "data": {
    "schemaVersion": "2.1",
    "batchId": "batch_1764210000123_9f4c2a1e8b7d4012",
    "sentAt": "2026-11-27 10:20:00",
    "itemCount": 1,
    "windowStartAt": "2026-11-27 10:18:10",
    "windowEndAt": "2026-11-27 10:18:10",
    "items": [
      {
        "itemId": "exp_1764209890100_a1b2c3d4e5f60789",
        "occurredAt": "2026-11-27T02:18:10Z",
        "receivedAt": "2026-11-27 10:18:10",
        "sourceType": "wechat_pay",
        "sourceLabel": "微信支付通知",
        "sender": "微信支付",
        "title": "微信支付",
        "direction": "OUTFLOW",
        "amountCents": 1850,
        "amountYuan": "18.50",
        "merchant": "便利蜂",
        "paymentMethod": "微信支付",
        "cardLast4": null,
        "rawText": "微信支付凭证：已支付¥18.50，收款方：便利蜂"
      }
    ]
  }
}
```

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
