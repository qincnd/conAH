# ConAH — HyperOS ↔ AOSP ↔ Windows File Share & Shared Clipboard Bridge

[中文](README.md) | **English**

[![Android](https://img.shields.io/badge/Android-12%20~%2017-green)](#)
[![Zero Deps](https://img.shields.io/badge/dependencies-zero%20third--party-orange)](#)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**ConAH** is a zero-third-party-dependency cross-device bridge supporting both **Magisk / KernelSU modules** and a **standalone companion APK**, bringing seamless **MTA (Mi Share) file transfer**, **Bluetooth proximity auto-pairing**, and **bidirectional shared clipboard** across **AOSP**, **HyperOS / MIUI**, and **Windows**.

- **Zero third-party dependencies**: Pure Android SDK + Kotlin stdlib + raw Binder IPC. No CatShare APK, no LSPosed, no external networking or UI libraries.
- **Auto HyperOS / AOSP adaptation**: Automatically detects the ROM at install & runtime — AOSP enables full MTA file sharing + shared clipboard; HyperOS / MIUI automatically enters **Lite Mode**, hiding redundant file-share entries (delegating to system Mi Share) while keeping cross-device pairing & shared clipboard.
- **Material You 3 native UI**: Both the Android App (native Android 12+ Monet wallpaper dynamic color) and KernelSU WebUI adopt Google Material You 3 with automatic system-language detection and EN/ZH switching.

> [!NOTE]
> **Compatibility & Testing Notice**
> - **Author-verified environments**: **AOSP 15**, **HyperOS 4.0**, and **Windows 11**.
> - **Community-verified environments** (PR #1 `@Freak114514`): **PixelOS 17 (Android 17)** and **HyperOS 4.0 (Android 17)** — one-way file transfer verified with `OS_MODE=aosp` on both devices. On HyperOS/MIUI Android 17+, the module automatically overlays a data-app copy over `priv-app` to avoid startup crashes.
> - **HyperOS 4 transfer note**: HyperOS 4 native Mi Share no longer exposes legacy MTA channels (`0x3331` / `0x9955` / `0x9953`). To transfer files directly between AOSP and HyperOS 4 via ConAH, install the module on both devices and set `OS_MODE=aosp` (also recommended on custom AOSP ROMs with leftover MIUI vendor props; see [TECHNICAL_EN.md](TECHNICAL_EN.md)).
> - **Other Android / ROM versions are not guaranteed to work.** Testing and feedback via Issues, PRs, or email are warmly welcome!

---

## Screenshots

| HyperOS 4.0 Home (Shizuku Auth) | HyperOS 4.0 Pairing & Offline BLE | AOSP 15 Settings & About (Monet) | AOSP 15 KernelSU WebUI |
| :---: | :---: | :---: | :---: |
| <img src="assets/en/demo-hyperos-home.png" width="210" /> | <img src="assets/en/demo-hyperos-clip.png" width="210" /> | <img src="assets/en/demo-aosp-settings.png" width="210" /> | <img src="assets/en/demo-aosp-webui.png" width="210" /> |

---

## Key Features

### 1. MTA (Mi Share) Bidirectional File Sharing (AOSP Mode)
- **Receiver**: BLE advertising + GATT server + P-256 ECDH / AES-CTR decryption + Wi-Fi Direct + self-signed WSS + ZIP streaming extraction to `Download/ConAH/`.
- **Sender**: Native Android **System Share Sheet Direct Share** (`NearbyScanner` + `shortcuts.xml`) and a **Quick Settings Tile** with configurable **10-minute auto-off timeout** (default 10 min; 5 / 10 / 30 min / Never).
- **Hotspot-Concurrent Dual-Band Transfer**: Automatically detects active Personal Hotspot band (2.4GHz / 5GHz) and uses opposite-band Dual-AP under Root; if transfer fails, prompts to turn off Personal Hotspot and retry.
- **Silent by Default**: Persistent foreground notification is minimized silently without a status bar icon by default (toggleable in App & WebUI).

### 2. Cross-Device Shared Clipboard & Offline BLE Proximity Auto-Pairing
- **BLE Proximity Auto-Pairing (No LAN Required)**: Independent `0xC0A1` BLE advertising & GATT service. Holding two ConAH devices close (`RSSI ≥ -60 dBm`) automatically triggers a single-tap confirmation notification/card — no PIN entry and no shared Wi-Fi required.
- **Bidirectional Text + Image Sync (LAN + Offline BLE Fallback)**: High-speed HTTP/JSON (`:49315`) + UDP (`:49317`) LAN auto-discovery for text & images; when devices are on different networks or offline, short text (≤ 1500 bytes UTF-8) automatically falls back to **pure BLE GATT**.
- **Zero-Dep Multi-Channel Background Auth**: Native **Shizuku v13** (raw Binder IPC, `UID 2000`), **Root** boot auto-wakeup, or one-line **ADB** command.
- **Module Stealth Mode**: Auto-hide desktop icon (`LauncherAlias`) under Root/Module mode; full configuration in **KernelSU WebUI** (with automatic EN/ZH locale detection & 1-tap toggle).

### 3. Windows Companion (Pure Python Stdlib)
- [`tools/win_clipboard_sync.py`](tools/win_clipboard_sync.py): Bidirectional Windows text + image (`CF_DIB` ↔ PNG) clipboard sync with UDP auto-discovery and 6-digit pairing.
- [`tools/win_mta_sender.py`](tools/win_mta_sender.py): Windows MTA protocol debugging & test sender.

---

## Installation & Usage

Download the latest release packages from [Releases](https://github.com/qincnd/conAH/releases):

### Option 1: Magisk / KernelSU Module (Recommended for AOSP & Rooted Devices)
1. Download `ConAH-MTA-vXXX.zip`, flash it in **Magisk** or **KernelSU Manager**, and reboot.
2. Open **KernelSU Manager → Modules → WebUI** to manage paired devices, clipboard sync, auto-start, notification visibility, auto-off timeout, and launcher icon visibility.

### Option 2: Standalone APK (Recommended for Non-Root HyperOS / MIUI)
1. Download and install `ConAH-vXXX.apk`.
2. ConAH automatically detects HyperOS and enters Lite Mode (file sharing remains handled by System Mi Share).
3. Authorize background clipboard reading (choose one):
   - **Shizuku (Recommended)**: Start Shizuku, tap **Shizuku** on ConAH Home, and approve — `ClipDaemon (UID 2000)` launches automatically.
   - **ADB**: Copy the one-line `adb shell` command in Settings and run it from your PC.
   - **Root**: Tap **Start via Root** in Settings.

### Option 3: Connect a Windows PC
Requires Python 3.9+ (zero `pip` packages needed):

```powershell
python tools/win_clipboard_sync.py
```

Open the **Clipboard** tab on your phone, tap **Scan** (or enter the 6-digit pairing code), and start syncing text & images bidirectionally.

---

## Building Locally

Requirements: JDK 21+, Android SDK (API 36/37), Gradle 9.6+, Python 3.9+.

```bash
# 1. Build companion APK
cd android
gradle :app:assembleDebug --no-daemon

# 2. Pack Magisk / KernelSU module zip
cd ..
python3 tools/pack_module.py \
  --apk android/app/build/outputs/apk/debug/app-debug.apk \
  --out dist/ConAH-MTA-vXXX.zip
```

---

## Module Configuration (`/data/adb/conah/conah.conf`)

Editable directly in **KernelSU WebUI** or the **App Settings** tab:

| Key | Default | Description |
| --- | --- | --- |
| `OS_MODE` | `auto` | `auto` (detect HyperOS/AOSP) / `hyperos` / `aosp` |
| `AUTH_MODE` | `auto` | Background clipboard daemon auth: `auto` / `root` / `shizuku` / `adb` |
| `AUTO_START` | `true` | Auto-wake service & clipboard daemon on boot |
| `HIDE_ICON` | `true` | Hide launcher icon in module mode (still accessible via WebUI / QS Tile) |
| `DEVICE_NAME` | System name | Displayed device name for BLE & LAN discovery |
| `AUTO_ACCEPT` | `true` | Auto-accept incoming MTA file transfers (AOSP mode) |
| `CLIP_SYNC` | `true` | Enable bidirectional shared clipboard |
| `PROXIMITY_PAIR` | `true` | Enable BLE proximity auto-pairing & offline short-text sync |
| `SHARE_TIMEOUT_MIN` | `10` | Auto-off file sharing timeout in minutes (`0` = never) |
| `SHOW_NOTIF` | `false` | Show persistent status bar notification (`false` = silent minimized) |
| `WATCHDOG_INTERVAL` | `30` | Module watchdog interval in seconds |

---

## Technical Docs & License

- Technical architecture & protocol reference: [TECHNICAL_EN.md](TECHNICAL_EN.md) ([中文](TECHNICAL.md))
- Protocol references: CatShare / HandySend / mtapy / RikkaApps Shizuku-API
- Author: `qincnd` (`qincnd@qincnd.eu.org`)
- License: [MIT License](LICENSE)
