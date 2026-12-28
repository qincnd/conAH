# ConAH — HyperOS ↔ AOSP ↔ Windows 互传与共享剪贴板桥

**中文** | [English](README_EN.md)

[![Android](https://img.shields.io/badge/Android-12%20~%2017-green)](#)
[![Zero Deps](https://img.shields.io/badge/dependencies-zero%20third--party-orange)](#)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**ConAH** 是一套零第三方依赖的跨设备互联方案，支持 **Magisk / KernelSU 模块** 与 **独立伴侣 App** 两种部署形态，让 **AOSP**、**HyperOS / MIUI** 与 **Windows** 之间实现系统级无感文件互传与双向共享剪贴板。

- **零第三方依赖**：Android 端纯原生 Android SDK + Kotlin 标准库 + 手写原始 Binder IPC，无需 CatShare APK、无需 LSPosed、无需任何三方网络或 UI 库。
- **HyperOS / AOSP 自动适配**：安装与运行时自动识别系统环境——AOSP 启用完整 MTA 文件互传 + 共享剪贴板；HyperOS / MIUI 自动进入**精简模式**，隐藏冗余文件互传入口并交由系统「小米互传」接管，专注跨端配对与共享剪贴板。
- **Material You 3 原生视觉**：App 与 KernelSU WebUI 均采用 Google Material You 3 设计语言（App 支持 Android 12+ 原生壁纸 Monet 动态取色、深浅色自适应与中英双语自动跟随系统）。

> [!NOTE]
> **兼容性与测试说明**
> - **作者实测环境**：**AOSP 15**、**HyperOS 4.0**、**Windows 11**。
> - **社区实测环境**（PR #1 `@Freak114514`）：**PixelOS 17（Android 17）** 与 **HyperOS 4.0（Android 17）**，在两端安装模块并设置 `OS_MODE=aosp` 后已验证单向文件互传通过；模块在 HyperOS/MIUI Android 17+ 上会自动以数据应用形态覆盖 `priv-app` 以规避启动崩溃。
> - **HyperOS 4 互传说明**：HyperOS 4 原生「小米互传」已不再暴露旧版 MTA 通道（`0x3331` / `0x9955` / `0x9953`）。若需在 AOSP 与 HyperOS 4 之间直接通过 ConAH 互传文件，请在两端均安装模块并设置 `OS_MODE=aosp`（类原生 ROM 如因 vendor 残留 MIUI 属性被误判也可同样指定；详见 [TECHNICAL.md](TECHNICAL.md)）。
> - **其他 Android / ROM 版本不保证一定能够正常使用**，非常欢迎大家在不同机型与系统版本上测试并提交 Issue / PR / email 反馈！

---

## 界面预览

| HyperOS 4.0 首页（Shizuku 授权） | HyperOS 4.0 配对与蓝牙离线同步 | AOSP 15 设置与关于（Monet 取色） | AOSP 15 KernelSU WebUI |
| :---: | :---: | :---: | :---: |
| <img src="assets/zh/demo-hyperos-home.png" width="210" /> | <img src="assets/zh/demo-hyperos-clip.png" width="210" /> | <img src="assets/zh/demo-aosp-settings.png" width="210" /> | <img src="assets/zh/demo-aosp-webui.png" width="210" /> |

---

## 核心特性

### 1. 互传联盟（MTA / 小米互传）双向文件共享（AOSP 模式）
- **接收端**：BLE 广播 + GATT 服务端 + P-256 ECDH / AES-CTR 解密 + Wi-Fi Direct 连接 + 自签名 WSS + ZIP 流式下载解压至 `Download/ConAH/`。
- **发送端**：原生接入 Android **系统分享面板 Direct Share**（`NearbyScanner` + `shortcuts.xml`），长按/分享文件即可直接扫描并发送到附近小米/MTA 设备；提供控制中心 **快捷设置磁贴（Quick Settings Tile）** 一键开关。
- **热点并发双频互传**：开启个人热点时自动探测当前热点频段（2.4GHz / 5GHz），接收侧动态引导对端频段，发送侧支持 Root 双频 AP 反向通道并发传输，不断热点即可互传。

### 2. 跨端共享剪贴板与蓝牙靠近自动配对（AOSP ↔ HyperOS ↔ Windows）
- **蓝牙 BLE 靠近自动配对（无需同一局域网）**：独立 `0xC0A1` BLE 广播与 GATT 服务，物理靠近（`RSSI ≥ -60 dBm`）时自动识别附近 ConAH 设备并弹出高优先级确认通知（单点「同意」即完成双端配对，无需手动输入配对码，也不依赖同一局域网）。
- **文本 + 图片双向同步（局域网 + 纯蓝牙离线降级）**：同局域网下走 HTTP/JSON（`:49315`）+ UDP（`:49317`）自动发现，支持文本与图片高速同步；**无局域网或处于不同网段时，短文本（≤ 1500 字节）自动降级通过纯蓝牙 BLE GATT 同步**。
- **零依赖多通道后台授权（Shizuku / Root / ADB）**：
  - 原生直连 **Shizuku v13**（手写 `BinderContainer` + 原始 AIDL 事务，零三方 SDK），以 `UID 2000 (shell)` 拉起 `ClipDaemon` 后台监听剪贴板变化；
  - 支持 **Root / 模块开机自启**、**ADB 一键命令**、**HyperOS 精简纯文本分享入口** 与独立 **共享剪贴板快捷磁贴**。
- **模块无感隐藏**：Root/模块模式下支持自动隐藏桌面图标（`LauncherAlias`），全部配置可在 **KernelSU WebUI** 中可视化管理（同时保留磁贴长按进入设置页）。

### 3. Windows 伴侣工具（纯 Python 标准库）
- [`tools/win_clipboard_sync.py`](tools/win_clipboard_sync.py)：Windows 端双向文本 + 图片（Win32 `CF_DIB` ↔ PNG）共享剪贴板守护进程，支持 UDP 自动发现与 6 位配对码一键配对。
- [`tools/win_mta_sender.py`](tools/win_mta_sender.py)：Windows 端 MTA 协议调试与测试发送脚本。

---

## 目录结构

```text
ConAH/
├── android/                         Kotlin 伴侣 App（minSdk 31, targetSdk 36，零第三方依赖）
│   └── app/src/main/java/io/conah/mta/
│       ├── MainActivity.kt          Material You 3 四标签页主界面（首页/剪贴板/日志/设置）
│       ├── M3Theme.kt               Android 12+ 原生 Monet 动态取色与组件构建器
│       ├── SystemEnv.kt             HyperOS/MIUI vs AOSP 自动探测与组件动态显隐
│       ├── ShizukuHelper.kt         零依赖 Shizuku v13 Binder 客户端
│       ├── ShizukuBridgeProvider.kt Shizuku Binder ContentProvider 接收端
│       ├── ClipDaemon.kt            UID 2000 后台剪贴板监听守护进程（文本 + 图片）
│       ├── ClipDaemonLauncher.kt    Root / Shizuku / ADB 多通道拉起与保活
│       ├── ClipSyncServer.kt        局域网配对 + 文本/图片共享剪贴板 HTTP/JSON 服务 (:49315)
│       ├── LanDiscovery.kt          UDP :49317 局域网自动发现与 IP 自动刷新
│       ├── ClipImageProvider.kt     图片剪贴板 FileProvider 替代实现
│       ├── MtaForegroundService.kt  核心前台服务（协调 MTA 与剪贴板模块）
│       ├── MtaGattServer.kt         MTA BLE 广播 + GATT 服务端
│       ├── MtaSender.kt             MTA 主动发送客户端（GATT + Dual-AP/P2P + WSS + HTTP）
│       ├── NearbyScanner.kt         附近 MTA 设备扫描与系统 Direct Share 快捷方式推送
│       ├── RootWifiHelper.kt        热点并发双频探测与 Root Dual-AP 控制
│       ├── ShareActivity.kt         AOSP 全类型文件分享 BottomSheet
│       ├── TextShareActivity.kt     HyperOS 精简模式纯文本分享入口
│       ├── ConahTileService.kt      互传快捷设置磁贴（AOSP）
│       └── ClipTileService.kt       共享剪贴板快捷设置磁贴（全平台）
├── module/                          Magisk / KernelSU 模块源码
│   ├── module.prop                  模块元数据
│   ├── customize.sh                 安装脚本（自动探测 HyperOS/AOSP 并初始化配置）
│   ├── service.sh                   开机自启、APK 兜底安装、MIUI 自启权限与看门狗保活
│   ├── action.sh                    模块「操作」按钮（状态展示与配置热重载）
│   ├── uninstall.sh                 卸载清理
│   ├── conf/conah.conf              默认配置文件
│   ├── scripts/common.sh            公共 Shell 工具函数（含 Dual-AP 与无 curl 兼容）
│   └── webroot/                     KernelSU WebUI（Material You 3 风格管理面板）
├── tools/
│   ├── pack_module.py               模块打包脚本（内置 APK + 自动校验 LF/权限）
│   ├── win_clipboard_sync.py        Windows 双向文本/图片共享剪贴板客户端
│   └── win_mta_sender.py            Windows MTA 协议发送测试工具
├── TECHNICAL.md                     核心技术架构与协议说明
├── LICENSE                          MIT 开源协议
└── .github/workflows/build.yml      GitHub Actions 自动构建与 Release 发布
```

---

## 安装与使用

前往 [Releases](https://github.com/qincnd/conAH/releases) 下载最新构建包：

### 方式一：Magisk / KernelSU 模块（推荐，AOSP & 已 Root 设备）
1. 下载 `ConAH-MTA-vXXX.zip`，在 **Magisk** 或 **KernelSU** 管理器中刷入并重启。
2. 开机后模块会自动安装/挂载伴侣 App、授予权限、拉起后台剪贴板守护进程，并在 Root 模式下按配置隐藏桌面图标。
3. 在 **KernelSU Manager → 模块 → WebUI** 打开管理面板，可一键管理配对设备、剪贴板开关、授权方式、桌面图标显隐、自动关闭时长与开机自启。

### 方式二：独立 APK（推荐，未 Root 的 HyperOS / MIUI 设备）
1. 下载并安装 `ConAH-vXXX.apk`。
2. 应用会自动识别 HyperOS 并进入精简模式（仅保留配对与共享剪贴板，文件分享继续使用系统小米互传）。
3. 后台剪贴板读取授权（三选一）：
   - **Shizuku（推荐）**：启动 Shizuku 后，在 ConAH 首页点击 **Shizuku** 并允许授权，即自动拉起 `ClipDaemon (UID 2000)`；
   - **ADB**：在「设置」页复制一键 `adb shell` 命令在电脑执行；
   - **Root**：在「设置」页点击 **通过 Root 启动**。

### 方式三：连接 Windows 电脑
在 Windows 上直接运行（仅需 Python 3.9+，无需 `pip install` 任何依赖）：

```powershell
python tools/win_clipboard_sync.py
```

随后在手机端 **剪贴板（Clipboard）** 标签页点击 **扫描（Scan）** 自动发现电脑，或输入 6 位配对码完成配对，即可实时双向同步文本与图片。

---

## 本地构建

环境要求：JDK 21+、Android SDK（API 36/37）、Gradle 9.6+、Python 3.9+。

```bash
# 1. 编译伴侣 APK
cd android
gradle :app:assembleDebug --no-daemon

# 2. 打包 Magisk / KernelSU 模块（自动内置刚编译的 APK）
cd ..
python3 tools/pack_module.py \
  --apk android/app/build/outputs/apk/debug/app-debug.apk \
  --out dist/ConAH-MTA-vXXX.zip
```

---

## 配置文件说明（模块模式）

配置文件路径：`/data/adb/conah/conah.conf`（推荐直接在 KernelSU WebUI 中修改并热重载）：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `OS_MODE` | `auto` | `auto`（自动识别 HyperOS/AOSP）/ `hyperos` / `aosp` |
| `AUTH_MODE` | `auto` | 后台剪贴板守护拉起方式：`auto` / `root` / `shizuku` / `adb` |
| `AUTO_START` | `true` | 开机自动唤醒前台服务与后台剪贴板守护 |
| `HIDE_ICON` | `true` | Root/模块模式下自动隐藏桌面图标（仍可通过 WebUI / 磁贴打开） |
| `DEVICE_NAME` | 自动读取系统设备名 | BLE 广播与局域网发现显示的设备名称 |
| `AUTO_ACCEPT` | `true` | AOSP 模式下收到文件传输请求时是否自动接收 |
| `CLIP_SYNC` | `true` | 是否开启双向共享剪贴板 |
| `PROXIMITY_PAIR` | `true` | 是否开启蓝牙靠近自动配对与离线短文本同步 |
| `SHARE_TIMEOUT_MIN` | `10` | 互传开启后自动关闭时长（分钟，默认 10；`0` 表示永不关闭） |
| `SHOW_NOTIF` | `false` | 是否显示通知栏常驻图标（默认 `false` 静默隐藏） |
| `WATCHDOG_INTERVAL` | `30` | 守护看门狗检查间隔（秒） |

---

## 技术文档与开源协议

- 核心技术架构与协议说明：[TECHNICAL.md](TECHNICAL.md)（[English](TECHNICAL_EN.md)）
- 协议参考：CatShare / HandySend / mtapy / RikkaApps Shizuku-API
- 作者：`qincnd`（`qincnd@qincnd.eu.org`）
- 开源协议：本项目采用 [MIT License](LICENSE) 开源。


## 作者
qincnd 邮箱地址 qincnd@qincnd.eu.org