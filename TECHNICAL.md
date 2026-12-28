# ConAH 技术架构与协议说明

**中文** | [English](TECHNICAL_EN.md)

本文档汇总 ConAH 的核心技术实现，包括 **MTA（互传联盟 / 小米互传）协议**、**热点并发双频传输**、**局域网共享剪贴板协议** 以及 **零依赖 Shizuku v13 Binder 通信**。

---

## 1. MTA（互传联盟 / 小米互传）文件传输协议

### 1.1 BLE 发现与 GATT 握手
- **BLE 广播服务 UUID**：`00003331-0000-1000-8000-008123456789`（Connectable；由于 Legacy ADV 31 字节限制，设备名放在 Scan Response，长度 ≤ 15 字节；对端 BLE RPA 轮换时按设备名去重）。
- **GATT 服务 UUID**：`00009955-0000-1000-8000-00805f9b34fb`
  - **STATUS 特征**（`00009954-...`，Read）：返回 UTF-8 JSON `DeviceInfo`：
    ```json
    {"state":0,"key":"<Base64 SPKI P-256 PubKey>","mac":"aa:bb:cc:dd:ee:ff","catShare":0,"5g":1,"frequency":5180}
    ```
  - **P2P 特征**（`00009953-...`，Write / WriteNoResponse）：发送端写入加密后的 `P2pInfo`：
    ```json
    {"id":"...","ssid":"<b64>","psk":"<b64>","mac":"<b64>","port":12345,"key":"<b64>","catShare":0}
    ```
- **加解密（`BleSecurity.kt`）**：双方交换 EC P-256 (`secp256r1`) X.509 SPKI 公钥执行 ECDH，使用 AES-CTR（固定 IV `0102030405060708`）加解密 `ssid` / `psk` / `mac`；接收端自动兼容多种 KDF 候选。

### 1.2 Wi-Fi Direct / 热点并发双频传输
- **标准路径**：发送端创建 Wi-Fi Direct GO（`DIRECT-` 前缀 + 随机 PSK）并起自签 TLS + WSS/HTTPS 服务；接收端通过 `WifiP2pManager.connect()` 加入群组。
- **热点并发双频（`RootWifiHelper.kt` + `module/scripts/common.sh`）**：
  - 当设备已开启个人热点时，自动探测当前热点频段（2.4GHz / 5GHz）。
  - 接收侧在 `DeviceInfo` 中动态上报频段引导字段（`"5g"` / `"frequency"`）。
  - 发送侧在 Root 环境下通过 `START_DUAL_AP` / `STOP_DUAL_AP` 在**反向频段**创建辅助 AP 接口（如 2.4GHz `wlan2` + 5GHz `wlan3`），不断开个人热点即可完成高速传输。

### 1.3 WebSocket 信令与 ZIP 流式下载
- **连接地址**：`wss://<groupOwnerIp>:<port>/websocket`（自签证书，接收端 Trust-All）。
- **文本帧格式**：`type:seq:name[:payloadJSON]`（`type ∈ {action, ack}`）。
  ```text
  << action:0:versionNegotiation
  >> ack:0:versionNegotiation
  << action:1:sendRequest:{"taskId":"...","fileNames":[...],...}
  >> ack:1:sendRequest
  (HTTPS) GET /download?taskId=<taskId>  -->  ZIP 流解压写入 Download/ConAH/
  >> action:99:status:{"type":1,"status":"ok",...}
  ```

---

## 2. 跨端共享剪贴板协议（AOSP ↔ HyperOS ↔ Windows）

### 2.1 局域网自动发现（`LanDiscovery.kt`）
- **UDP 广播端口**：`49317`（同时支持 Wi-Fi LAN 与手机个人热点 `10.x / 172.x / 192.168.x`，按网卡名过滤排除 `rmnet* / ccmni* / dummy* / tun*`）。
- 切网或切换热点后，已配对设备自动根据 `deviceId` 刷新最新 IP 与端口，无需重新配对。

### 2.2 配对与同步 HTTP/JSON API（`ClipSyncServer.kt`，默认 `:49315`）
- **配对**：`POST /api/pair/request`（校验 5 分钟有效期的 6 位配对码，签发独立 `token`）。
- **推送剪贴板**：`POST /api/clip/push`（请求头携带 `X-ConAH-Token`）：
  - 文本：`{"kind":"text","text":"...","sourceName":"...","sourceId":"..."}`（上限 256 KiB）
  - 图片：`{"kind":"image","mime":"image/png","dataBase64":"...","sourceName":"...","sourceId":"..."}`（上限 8 MiB，最大边 2560px；Android 侧由 `ClipImageProvider` 提供 URI，Windows 侧 `tools/win_clipboard_sync.py` 纯标准库完成 PNG ↔ Win32 `CF_DIB` 互转）。
- **防回环**：双端均基于内容 SHA-256 哈希去重，避免 A → B → A 乒乓循环。
- **本机控制接口（仅限 `127.0.0.1`）**：`/internal/status`、`/internal/clip/heartbeat` 等，供 KernelSU WebUI 与 `ClipDaemon` 使用（在无 `curl` 的 HyperOS 4 上自动回退 `toybox nc -w 3` + `HTTP/1.0`）。

### 2.3 蓝牙 BLE 靠近自动配对与纯蓝牙离线短文本同步（`BleProximityBridge.kt`）
- **独立 GATT 服务**：`0000C0A1-0000-1000-8000-00805F9B34FB`（16-bit `0xC0A1` 广播 + 6 字节 `deviceId` ServiceData），与 MTA `0x3331/0x9955` 完全隔离，AOSP 与 HyperOS 精简模式均默认运行。
- **特征值**：`0xC0A2`（配对请求/确认 `pair_req` / `pair_ack`）、`0xC0A3`（纯蓝牙短文本剪贴板投递，支持 4 字节魔数分片重组，上限 1500 字节 UTF-8）。
- **近距离防误连与防竞态**：仅在 `RSSI ≥ -60 dBm` 时自动触发，按 `deviceId` 字典序决定唯一发起方，接收方弹出高优先级通知及应用内卡片确认（`PairActionReceiver`），单点同意后回传 `pair_ack` 完成双向配对。
- **无局域网自动降级**：`ClipSyncServer.broadcastText()` 在目标 `host` 为空或 HTTP 推送失败时，自动降级通过 `BleProximityBridge.sendClipTextSync()` 走纯蓝牙 GATT 投递。

---

## 3. 零依赖 Shizuku v13 与后台剪贴板守护（`ClipDaemon`）

Android 10+ 限制非前台应用直接读取系统剪贴板。ConAH 通过独立的 `ClipDaemon` 进程以 `UID 2000 (com.android.shell)`（拥有系统级 `READ_CLIPBOARD_IN_BACKGROUND` 权限）常驻监听剪贴板并通过 `127.0.0.1:49315` 上报心跳与剪贴板变化。

### 3.1 零依赖 Shizuku v13 Binder 握手
不引入任何三方依赖，仅通过手写 `moe.shizuku.api.BinderContainer`、`ShizukuBridgeProvider` 与 `ShizukuHelper` 直接与 `shizuku_server` 进行原始 Binder 事务：
- 清单声明 `<uses-permission android:name="moe.shizuku.manager.permission.API_V23" />` 及 `<queries>`（`moe.shizuku.privileged.api`）。
- 暴露 `ContentProvider`（authority `io.conah.mta.shizuku`，`permission="android.permission.INTERACT_ACROSS_USERS_FULL"`）接收 `sendBinder` 投递的 `IBinder`。
- 严格对齐 `IShizukuService`（`FIRST_CALL_TRANSACTION + N`）：`getVersion=2`、`getUid=3`、`newProcess=7`、`requestPermission=14`、`checkSelfPermission=15`、`attachApplication=17`；`IShizukuApplication`：`bindApplication=1`、`dispatchRequestPermissionResult=2`。
- 授权通过后通过 `newProcess` 脱离父进程启动 `app_process / io.conah.mta.ClipDaemon <port> --source=shizuku`。

### 3.2 多通道授权与保活
- **Root / 模块模式**：`service.sh` 开机自动拉起，配合 `HIDE_ICON=true` 动态禁用 `LauncherAlias` 隐藏桌面图标，并在 MIUI/HyperOS 上自动授予自启 appop `10008`。
- **ADB 模式**：提供一键 `adb shell setsid ... app_process / io.conah.mta.ClipDaemon` 命令，无需 Root 亦无需 Shizuku。

---

## 4. HyperOS / MIUI 精简模式与系统兼容性

- **自动识别（`SystemEnv.kt` + `customize.sh` / `service.sh`）**：通过 `ro.mi.os.version.name` / `ro.miui.ui.version.name` 及 `com.miui.mishare.connectivity` 自动区分 HyperOS/MIUI 与 AOSP。
- **HyperOS 精简行为**：自动禁用 `ShareActivity`、`ConahTileService` 与 BLE/GATT 广播，启用 `TextShareActivity`（仅 `text/plain`）与 `ClipTileService`，文件互传交由系统原生「小米互传」。
- **SELinux Enforcing 注意事项**：在 HyperOS 4（Android 17）等严格策略下，`pm install` 无法直接读取 `/sdcard/`（`fuse` 上下文），手动或脚本安装需先暂存到 `/data/local/tmp/`。
- **HyperOS 4（Android 17）与类原生 ROM 兼容性实测要点**（感谢 PR #1 `@Freak114514`）：
  - **HyperOS 4 原生小米互传已切至新通道**：实测 `dumpsys bluetooth_manager` 中旧版 MTA `0x3331` 出现 0 次、`0xFDAA`（Lyra 等新通道）出现 11 次，GATT 无 `0x9955 / 0x9953`，AOSP 端发起旧版 MTA 握手会报 `对端缺少 MTA GATT 服务或特征`。若需在 AOSP 与 HyperOS 4 之间用 ConAH 互传文件，需在 HyperOS 4 一侧也安装模块并将 `/data/adb/conah/conah.conf` 设为 `OS_MODE=aosp`（同时建议 `CLIP_SYNC=false` 以避免与系统级剪贴板同步重复接管）。
  - **类原生 ROM vendor 残留属性误判**：部分类原生 ROM（如小米平板 5 Pro 刷 PixelOS 17）仍会从 vendor 分区带出 `ro.mi.os.version.name=MIUI V816` 等属性，导致自动探针误判为 HyperOS 精简模式。将 `OS_MODE=aosp` 写入 `conah.conf` 后，`customize.sh` 与运行时均按 `conah_is_hyperos_mode`（配置驱动）判定，不会覆盖用户配置或改写 `module.prop`。
  - **HyperOS 17 priv-app 启动崩溃规避**：部分 HyperOS 17 / Android 17 ROM 以 `system/priv-app` 挂载启动 `io.conah.mta` 时，会在 `ActivityThread.handleBindApplication` → `ConfigurationController.updateLocaleListFromAppContext` 处抛 `NullPointerException: Resources.getConfiguration() on null`。模块在检测到 **HyperOS/MIUI 且 API ≥ 37** 时会自动以同签名普通数据应用覆盖安装（PackageManager 优先运行数据应用；模块模式下 `p2p0` MAC 已由脚本注入，无需依赖 `LOCAL_MAC_ADDRESS` 特权权限），且开机后 `service.sh` 看门狗会对仍为系统应用形态的情况真正兜底重试（并按 APK 指纹同步更新及抑制同哈希失败重试风暴）。
  - **10 分钟互传窗口**：`SHARE_TIMEOUT_MIN` 默认 `10` 分钟，到期后自动停止 GATT 与广播（`0` 表示常驻）；若发送端使用缓存条目继续连接，会提示 `对端缺少 MTA GATT 服务` / `无法传输文件`，属预期行为。
- **已验证环境**：目前仅在 **AOSP 15** 与 **HyperOS 4.0**（及 Windows 11）上完成完整真机测试（另有社区在 PixelOS 17 + HyperOS 4 / Android 17 上验证 `OS_MODE=aosp` 单向文件互传通过），其他 Android / ROM 版本不保证完全兼容，欢迎测试反馈。
