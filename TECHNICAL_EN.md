# ConAH Technical Architecture & Protocol Reference

[中文](TECHNICAL.md) | **English**

This document summarizes the core technical design of **ConAH**: the **MTA (Mi Share)** file transfer protocol, **hotspot-concurrent dual-band AP**, **LAN & offline BLE shared clipboard**, and **zero-dependency Shizuku v13 raw Binder IPC**.

---

## 1. MTA (Mi Share) File Transfer Protocol

### 1.1 BLE Discovery & GATT Handshake
- **BLE Advertising Service UUID**: `00003331-0000-1000-8000-008123456789` (Connectable; device name placed in Scan Response ≤ 15 bytes due to the 31-byte Legacy ADV limit; deduplicated by device name across BLE RPA rotation).
- **GATT Service UUID**: `00009955-0000-1000-8000-00805f9b34fb`
  - **STATUS Characteristic** (`00009954-...`, Read): returns UTF-8 JSON `DeviceInfo`:
    ```json
    {"state":0,"key":"<Base64 SPKI P-256 PubKey>","mac":"aa:bb:cc:dd:ee:ff","catShare":0,"5g":1,"frequency":5180}
    ```
  - **P2P Characteristic** (`00009953-...`, Write / WriteNoResponse): sender writes encrypted `P2pInfo`:
    ```json
    {"id":"...","ssid":"<b64>","psk":"<b64>","mac":"<b64>","port":12345,"key":"<b64>","catShare":0}
    ```
- **Encryption (`BleSecurity.kt`)**: Both sides exchange EC P-256 (`secp256r1`) X.509 SPKI public keys for ECDH and encrypt/decrypt `ssid` / `psk` / `mac` using AES-CTR (fixed IV `0102030405060708`), with multi-KDF fallback on receive.

### 1.2 Wi-Fi Direct & Hotspot-Concurrent Dual-Band AP
- **Standard path**: Sender starts a Wi-Fi Direct GO (`DIRECT-` SSID + random PSK) and a self-signed TLS WSS/HTTPS server; receiver joins via `WifiP2pManager.connect()`.
- **Hotspot-concurrent Dual-Band (`RootWifiHelper.kt` + `module/scripts/common.sh`)**:
  - Detects the active Personal Hotspot band (2.4GHz / 5GHz).
  - Receiver advertises dynamic band guidance (`"5g"` / `"frequency"`) in `DeviceInfo`.
  - Sender (with Root) starts an opposite-band Local-Only Hotspot (`START_DUAL_AP` / `STOP_DUAL_AP`, e.g. 2.4GHz `wlan2` + 5GHz `wlan3`) without tearing down the Personal Hotspot. If transfer fails, UI prompts the user to turn off Personal Hotspot and retry.

### 1.3 WebSocket Signaling & ZIP Streaming Download
- **Endpoint**: `wss://<groupOwnerIp>:<port>/websocket` (self-signed TLS, trust-all client).
- **Frame format**: `type:seq:name[:payloadJSON]` (`type ∈ {action, ack}`).
  ```text
  << action:0:versionNegotiation
  >> ack:0:versionNegotiation
  << action:1:sendRequest:{"taskId":"...","fileNames":[...],...}
  >> ack:1:sendRequest
  (HTTPS) GET /download?taskId=<taskId>  -->  ZIP stream extracted to Download/ConAH/
  >> action:99:status:{"type":1,"status":"ok",...}
  ```

---

## 2. Shared Clipboard & Offline BLE Proximity Bridge

### 2.1 LAN Auto-Discovery (`LanDiscovery.kt`)
- **UDP port**: `49317` (works on Wi-Fi LAN and `10.x / 172.x / 192.168.x` hotspots, excluding cellular/VPN interfaces `rmnet* / ccmni* / dummy* / tun*`).
- Automatically updates paired devices' latest IP/port by `deviceId` whenever networks change.

### 2.2 Pairing & Sync HTTP/JSON API (`ClipSyncServer.kt`, default `:49315`)
- **Pair**: `POST /api/pair/request` (validates 5-min 6-digit pairing code, issues per-peer `token`).
- **Push**: `POST /api/clip/push` (`X-ConAH-Token` header):
  - Text (`kind: "text"`, up to 256 KiB)
  - Image (`kind: "image"`, PNG/JPEG Base64 up to 8 MiB / 2560px; Android uses `ClipImageProvider`, Windows `tools/win_clipboard_sync.py` converts PNG ↔ Win32 `CF_DIB` using pure stdlib)
- **Loop prevention**: SHA-256 content hash deduplication on both ends.
- **Local control API (`127.0.0.1` only)**: `/internal/status`, `/internal/clip/heartbeat`, etc., with `toybox nc -w 3` + `HTTP/1.0` fallback on ROMs without `curl` (such as HyperOS 4).

### 2.3 BLE Proximity Auto-Pairing & Offline Short-Text Sync (`BleProximityBridge.kt`)
- **Dedicated GATT Service**: `0000C0A1-0000-1000-8000-00805F9B34FB` (16-bit `0xC0A1` ADV + 6-byte `deviceId` ServiceData), isolated from MTA `0x3331/0x9955` and active on both AOSP and HyperOS Lite Mode.
- **Characteristics**: `0xC0A2` (`pair_req` / `pair_ack`), `0xC0A3` (offline short-text clipboard up to 1500 bytes UTF-8 with 4-byte chunk framing).
- **Anti-race & security**: Auto-triggers only when `RSSI ≥ -60 dBm`, uses lexicographical `deviceId` tie-breaker so only one device initiates, and requires single-tap confirmation on the receiver (`PairActionReceiver`).
- **Seamless offline fallback**: When `peer.host` is empty or HTTP LAN push fails, `ClipSyncServer.broadcastText()` automatically falls back to `BleProximityBridge.sendClipTextSync()`.

---

## 3. Zero-Dependency Shizuku v13 & `ClipDaemon` (UID 2000)

Android 10+ restricts background clipboard reads. ConAH runs a lightweight `ClipDaemon` process under `UID 2000 (com.android.shell)` (which holds `READ_CLIPBOARD_IN_BACKGROUND`) and reports changes/heartbeats to `127.0.0.1:49315`.

- **Zero-dep Shizuku v13 client**: Hand-written `moe.shizuku.api.BinderContainer`, `ShizukuBridgeProvider` (`io.conah.mta.shizuku`, `INTERACT_ACROSS_USERS_FULL`), manifest permission `moe.shizuku.manager.permission.API_V23`, and `<queries>` for `moe.shizuku.privileged.api`.
- **Exact AIDL transaction codes (`FIRST_CALL_TRANSACTION + N`)**: `IShizukuService` (`getVersion=2`, `getUid=3`, `newProcess=7`, `requestPermission=14`, `checkSelfPermission=15`, `attachApplication=17`); `IShizukuApplication` (`bindApplication=1`, `dispatchRequestPermissionResult=2`).
- **Multi-channel launch**: Supports Shizuku (`newProcess`), Root/Module boot auto-start (`service.sh`, MIUI autostart appop `10008`), and one-line `adb shell setsid ...` without Root.

---

## 4. HyperOS Lite Mode & Compatibility Notes

- **Auto detection (`SystemEnv.kt` + `common.sh`)**: Inspects `ro.mi.os.version.name` / `ro.miui.ui.version.name` to automatically disable `ShareActivity` / `ConahTileService` / MTA BLE on HyperOS while enabling `TextShareActivity` and `ClipTileService`.
- **SELinux Enforcing note**: On HyperOS 4 (Android 17), `pm install` cannot read `/sdcard/` (`fuse` context); stage APKs in `/data/local/tmp/` before installing via shell.
- **HyperOS 4 (Android 17) & custom AOSP compatibility notes** (via PR #1 `@Freak114514`):
  - **HyperOS 4 native Mi Share no longer exposes legacy MTA**: On HyperOS 4, `0x3331` is absent and `0x9955 / 0x9953` GATT services are missing (advertising uses `0xFDAA` / newer channels). To transfer files between AOSP and HyperOS 4 via ConAH, install the module on HyperOS 4 and set `OS_MODE=aosp` in `/data/adb/conah/conah.conf` (optionally `CLIP_SYNC=false` to avoid duplicating system clipboard sync).
  - **Vendor prop false positives on custom ROMs**: Some custom AOSP ROMs retain vendor properties such as `ro.mi.os.version.name=MIUI V816`. Setting `OS_MODE=aosp` overrides auto-detection in both `customize.sh` (`conah_is_hyperos_mode`) and runtime without rewriting `module.prop`.
  - **HyperOS 17 priv-app crash workaround**: Mounting the app under `system/priv-app` on HyperOS 17 / Android 17 may crash in `ConfigurationController.updateLocaleListFromAppContext` (`Resources.getConfiguration()` NPE). When **HyperOS/MIUI + API ≥ 37** is detected, the module automatically overlays a same-signature data-app copy (in module mode `p2p0` MAC is injected by root scripts, so `LOCAL_MAC_ADDRESS` is not required). If `pm` is unavailable during install (e.g. recovery flash), `service.sh` and its watchdog retry automatically and track APK fingerprints to sync updates and avoid repeated failed retries.
  - **10-minute share timeout**: `SHARE_TIMEOUT_MIN` defaults to `10` minutes (`0` = always on); once expired, cached peers report missing MTA GATT service until sharing is re-enabled.
- **Verified environments**: Tested on **AOSP 15** and **HyperOS 4.0** (plus Windows 11), with community verification on PixelOS 17 + HyperOS 4 (Android 17). Other versions are not guaranteed; community testing & PRs are welcome!
