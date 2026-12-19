# MTA（互传联盟 / 小米互传）协议笔记

> 用途：`android/` 里自研伴侣 App 的协议依据与"待核对清单"。
> 来源为公开逆向文章、CatShare 的项目说明/数据模型摘要与搜索摘要（未直接抓取到 GitHub 原文，见调查报告第 8、9 节）。
> 标注 ✅ = 多来源一致；⚠️ = 单一来源或推断；❓ = 未知 / 需对照 CatShare 源码。

>qincnd:qincnd@qincnd.eu.org
## 1. 角色

MTA 的"发送端"（例如 HyperOS 的小米互传）主动发现并投送；"接收端"（如 CatShare、本 App）负责广播可被发现。
本模块 v0.1.0 只实现**接收端**。

## 2. 发现：BLE 广播

| 项 | 值 | 置信 |
| --- | --- | --- |
| 广播服务 UUID | `00003331-0000-1000-8000-008123456789` | ✅ |
| 广播方式 | connectable，service UUID 放 ADV，设备名放 SCAN RESPONSE（≤15 字节，建议 ASCII） | ✅/⚠️ |
| 广播设置 | LOW_LATENCY + 高发射功率、无限时（CatShare 做法） | ⚠️ |

代码：`MtaGattServer.start()`。

## 3. GATT 交换

| 项 | 值 | 置信 |
| --- | --- | --- |
| GATT 服务 UUID | `00009955-0000-1000-8000-00805f9b34fb` | ✅ |
| STATUS 特征 | `00009954-…`，**read** → UTF-8 JSON `DeviceInfo` | ✅ |
| P2P 特征 | `00009953-…`，**write**（write / write-no-response）← 发送端写入 `P2pInfo` JSON | ✅ |

### DeviceInfo（本机读取时返回）

```json
{"state":0,"key":"<Base64 X.509 SPKI EC P-256 公钥>","mac":"aa:bb:cc:dd:ee:ff","catShare":0}
```

| 字段 | 含义 | 置信 |
| --- | --- | --- |
| `state` | 0 = 就绪/空闲 | ✅ |
| `key` | 本机 ECDH 公钥（`PublicKey.encoded` 的 Base64，X.509 SPKI DER） | ✅ |
| `mac` | 本机 Wi-Fi Direct `p2p0` MAC（MTA 设备身份） | ✅ |
| `catShare` | CatShare 的扩展/版本标志；本 App 填 0（不声明 CatShare 专有能力） | ⚠️ |

### P2pInfo（发送端写入）

```json
{"id":"…","ssid":"<b64>","psk":"<b64>","mac":"<b64>","port":12345,"key":"<b64>","catShare":0}
```

| 字段 | 说明 | 置信 |
| --- | --- | --- |
| `ssid` / `psk` / `mac` | **加密**后 Base64：AES-CTR(sessionKey, IV=0102030405060708, UTF-8 明文) | ✅ 算法 / ⚠️ 密钥派生 |
| `key` | 发送端 ECDH 公钥（Base64 SPKI） | ✅ |
| `port` | 发送端 HTTPS/WSS 监听端口 | ✅ |
| `id` | 会话/设备标识（本 App 只作为 taskId 兜底） | ⚠️ |
| `catShare` | 同上 | ⚠️ |

### 密钥协商（待核对 #1）

- 双方各自 P-256 (`secp256r1`) 密钥对，公钥 X.509 DER Base64 互传（✅）
- ECDH 得到 32 字节共享秘密（✅）
- **共享秘密 → AES 密钥的 KDF 未确认**：可能是 `共享秘密原样(32B, AES-256)`，也可能 `SHA-256(secret)` 等。
- 本 App 的接收端 `BleSecurity.decryptField()` 依次尝试：`raw32`、`sha256_32`、`raw16`、`sha256_16`，取解出来是可见 ASCII 的那个。
- 若全失败：对照 CatShare `BleSecurity.kt`（包 `moe.reimu.catshare.utils` 或 `…/BleSecurity.kt`），看 `deriveSessionKey()` 的具体 KDF，然后改 `BleSecurity.keyCandidates()` 第一项（`encryptField` 使用的是 raw32，届时一并改）。

## 4. 传输：Wi-Fi Direct + HTTPS/WSS

| 项 | 值 | 置信 |
| --- | --- | --- |
| 群组名 | `DIRECT-` + 8 位随机字符（随机 PSK） | ✅ |
| 群组创建方 | 发送端（GO） | ✅ |
| 接收端加入 | `WifiP2pManager.connect()`，`WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(psk)`（API 29+） | ⚠️ 具体 Builder 用法 |
| 服务地址 | `wss://<groupOwnerAddress>:<port>/websocket` | ✅ 路径 / ⚠️ 端口来源 |
| 证书 | 发送端随机自签，接收端 trust-all | ✅ |
| 下载 | 同一 TLS 端口 `GET /download?taskId=<taskId>` → ZIP 流（Content-Length 或 chunked） | ✅ |
| 保存 | 解压到 `Download/CatShare/`（本 App 用 `Download/ConAH/`，MediaStore） | ✅ 思路 |

实现：`P2pConnector.kt`、`TlsSupport.kt`、`MiniWebSocket.kt`、`HttpDownloader.kt`。

## 5. WebSocket 应用层

文本帧载荷（UTF-8）信封：

```
type:seq:name[:payloadJSON]
```

- `type` ∈ `action` | `ack`；`ack` 的 `seq` 回显对应 `action` 的 `seq`（✅）
- `name` ∈ `versionNegotiation` | `sendRequest` | `status`（✅）

时序（接收端视角）：

```
<< action:0:versionNegotiation
>> ack:0:versionNegotiation

<< action:1:sendRequest:{...}
>> ack:1:sendRequest

（另起 TLS 连接）GET /download?taskId=<taskId> → ZIP

>> action:99:status:{"type":1,"status":"ok",...}
```

### 待核对 #2：`sendRequest` payload 的键名

公开资料只描述了"包含：任务 ID、发送方名称、文件名列表、MIME 类型、文件数量、总大小、可选缩略图，以及 CatShare 扩展的 `catShareText`"（❓ 准确键名）。
当前 `MtaProtocol` 的候选：

```kotlin
TASK_ID_KEYS     = ["taskId", "task_id", "taskID", "id"]
TASK_ID_NESTED   = ["taskInfo", "task", "info"]
FILE_NAME_KEYS   = ["fileNames", "filenames", "names", "fileNameList"]
TEXT_KEYS        = ["catShareText", "text", "textContent"]
```

`pickTaskId` 还会遍历所有含 `task`+`id` 的键兜底；日志会原样打印 `WS << action:1:sendRequest:...`。
真机联调时把日志里的真实 JSON 粘贴进对应候选列表即可。对照 CatShare：`models/WebSocketMessage.kt`、`services/P2pSenderService.kt`、`services/P2pReceiverService.kt`。

### 待核对 #3：ack / versionNegotiation / status 的 payload

- `ack:<seq>:versionNegotiation`：本 App 不带 payload。若发送端要求带 `{"version":1}` 之类，日志会显示对端不继续 → 按 CatShare 实现补。
- `ack:<seq>:sendRequest`：本 App 不带 payload（表示接受）。是否存在"拒绝"帧语义（如 `ack` 空 / 特殊 payload）❓。
- `status`：本 App 发 `{"type":1,"status":"ok","result":"ok","ok":"ok","files":N}`（多写几个兼容键，对端一般只读需要的键）。公开资料只说 `type=1` 且值为 "ok" ❓。
- `catShareText`：CatShare 之间会把文本直接写入剪贴板；本 App `CAT_SHARE_FLAG=0` 故不处理（文本类内容按 `.txt` 文件随 ZIP 到来，落盘即可）。

## 6. 对端参考（如果以后要做发送方向）

本机作为发送端时需要：

1. BLE 扫描 `00003331`（`BluetoothLeScanner` + `ScanFilter` service UUID）→ 看到对端 → `connectGatt`
2. 读对端 STATUS（`00009954`）→ 得对端公钥、p2p0 MAC
3. 生成自己密钥对，ECDH + 加密 ssid/psk/mac → 写对端 P2P 特征（`00009953`）
4. 用 `WifiP2pManager.createGroup()` 或 `WifiP2pConfig.Builder().setNetworkName().setPassphrase()` 起群组并设置 SSID/PSK（系统默认群组名是 `DIRECT-xx`，但随机 PSK 不一定能自定义 → 需验证；CatShare 如何生成 `DIRECT-` 名与随机 PSK 待看 `P2pSenderService.kt`）
5. 起自签 TLS + `/websocket` + `/download`，发 `versionNegotiation` → 收到 ack → 发 `sendRequest` → 收 ack → 等待接收端 GET → 发 `status`

协议常量、加密、WS 封包都已在本仓库中（`BleSecurity.encryptField`、`WsMessage`、`MiniWebSocket`、`TlsSupport`）。

## 7. 已知坑

- Android 10+ 普通应用读不到真实 MAC：需 `LOCAL_MAC_ADDRESS`（priv-app 白名单）或 root；本模块两条路都做了。
- p2p0 MAC 可能在 Wi-Fi 关闭→开启后变化（随机化）；模块看门狗会检测变化并重新传给 App；发送端若仍拿旧 MAC 需重试。
- 部分三星机型会轮换 Wi-Fi Direct MAC（搜索摘要提到），属设备特性。
- BLE 旧广播包 31 字节：service UUID(16B) 与设备名不能同时放 ADV，需把名字放 scan response。
- `WifiP2pManager.connect` 在部分 ROM 上对 `setNetworkName/setPassphrase` 支持不完整 → 日志会显示 `reason=ERROR`；可尝试先 `removeGroup` 再连，或改用 `createGroup` 流程（需额外研究）。
- 前台服务：Android 14+ 必须声明 `foregroundServiceType`（本 App 用 `connectedDevice`）；Android 15+ 对 `dataSync` 有时长限制，`connectedDevice` 不受影响。
- 通知权限在 Android 13+ 需运行时授予（模块已 `pm grant`）；即使未授予，前台服务本身仍会运行。