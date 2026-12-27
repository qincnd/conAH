# HyperOS 4（Android 17）与类原生 ROM 上的 MTA 兼容性实测记录

本文记录在实际设备上验证 ConAH 时遇到的三类问题、判断依据与规避方式，供后续排查参考。

测试设备：

- 平板：小米平板 5 Pro（`elish`），PixelOS 17 / Android 17 / API 37，Magisk。
- 手机：REDMI K90 至尊（`warsaw`），HyperOS OS4.0 / Android 17，KernelSU。

---

## 1. HyperOS 4 的原生「小米互传」已不再暴露旧版 MTA 通道

旧版 MTA 的发现与握手依赖：

- BLE 广播/扫描的 128 位 UUID `00003331-0000-1000-8000-008123456789`；
- GATT 服务 `0x9955`（DeviceInfo）、`0x9953`（P2pInfo）。

在 HyperOS 4 手机上实测不到这两项：

- `dumpsys bluetooth_manager` 中 `0x3331` 出现 0 次，`0xFDAA` 出现 11 次，服务数据里直接是设备名；
- 从 PC 用 bleak 连上手机枚举 GATT，只有 `0000fdaa` 等标准服务，**完全没有 `0x9955 / 0x9953`**；
- AOSP 端（ConAH）发起 MTA 握手时日志为 `[SEND] 对端缺少 MTA GATT 服务或特征` → `蓝牙握手失败`。

结论：HyperOS 4 的原生互传已转向 Lyra / FDAA 等新通道，与旧 MTA 实现属于**协议代差**，不是权限或配置问题，无法靠改客户端参数打通。

### 规避方式

在 HyperOS 4 设备上装本模块，并把运行模式设为 `aosp`（`/data/adb/conah/conah.conf` 中 `OS_MODE=aosp`），
由 ConAH 自己承担 MTA 收发端；原生「小米互传」保持原样，继续服务澎湃 OS 同账号设备即可。

建议同时设置 `CLIP_SYNC=false`，避免与本机系统级剪贴板同步重复接管。

---

## 2. 类原生 ROM 被误判成 HyperOS，进入「精简模式」

`conah_detect_hyperos` 的依据是 `ro.mi.os.version.name`、`ro.mi.os.version.code`、`ro.miui.ui.version.name`、
`ro.miui.ui.version.code` 任一非空。小米平板 5 Pro 刷 PixelOS 17 后，这些字段仍会由 vendor 分区带出
（本机 `ro.mi.os.version.name=MIUI V816`），于是安装时被判定为 HyperOS：

- `ShareActivity` / `ConahTileService` 被 `pm disable`，系统分享面板里看不到「互传」入口；
- 不读取 `p2p0` MAC，BLE `0x3331` 完全不广播，对端永远零设备。

### 规避方式

`/data/adb/conah/conah.conf` 中显式写 `OS_MODE=aosp`，即可跳过自动探针。

本 PR 同时让 `customize.sh` 改为按 `conah_is_hyperos_mode`（配置驱动）判定，安装时不会再把用户已经
写好的 `OS_MODE=aosp` 覆盖成「HyperOS 精简模式」，也不会改写 `module.prop` 里的模块名与描述。

---

## 3. 系统应用（priv-app）形态在 HyperOS 17 上启动即崩

模块默认把伴侣 App 挂载到 `system/priv-app/ConAHMta/`。在 HyperOS 17 / Android 17 上以系统应用身份启动会崩溃：

```
java.lang.NullPointerException: Attempt to invoke virtual method
  'android.content.res.Configuration android.content.res.Resources.getConfiguration()'
  on a null object reference
  at android.app.ConfigurationController.updateLocaleListFromAppContext(...)
  at android.app.ActivityThread.handleBindApplication(...)
```

`dumpsys activity exit-info io.conah.mta` 对应 `reason=4 (APP CRASH)`，`pm uninstall --user 0` 后
`pm install-existing` 重新注册系统应用同样复现；SELinux 上下文（`u:object_r:system_file:s0`）正常，
排除权限因素。

### 规避方式

把同一个 APK 再以**普通数据应用**身份安装一份（签名相同、版本相同）。PackageManager 会优先运行数据应用，
系统分区里那份降级为「被覆盖的系统应用」不再被执行，崩溃消失；`LOCAL_MAC_ADDRESS` 等特权权限本就不需要
（`p2p0` MAC 由模块脚本注入）。

本 PR 在 `customize.sh` 中增加了这一步预装；若安装环境拿不到 `pm`（例如在 recovery 内刷入），会跳过并
由开机后 `service.sh` 的看门狗兜底重试。

---

## 4. 互传窗口只有 10 分钟

`SHARE_TIMEOUT_MIN` 默认 10 分钟，到点后自动关闭文件互传通道（`[BLE] GATT / 广播已停止`）。
此时发送端若还拿着缓存中的设备条目去连，会得到 `对端缺少 MTA GATT 服务` / `无法传输文件` 之类的失败提示。

规避：接收方在 10 分钟窗口内保持「互传」打开；需要常驻可被发现时把 `SHARE_TIMEOUT_MIN` 设为 `0`。

---

## 5. 验证结果

按上述配置（两端 `OS_MODE=aosp`，App 均为数据应用形态），平板 → 手机 单向传输实测通过：

```
[SEND] 读取对端 DeviceInfo → 写入 00009953 (244B, encrypted=true)
[SEND] WSS 握手成功 → versionNegotiation → sendRequest → 对方已接受
[SEND] GET /download → ZIP 下载完毕 → status ok → 发送完成（1 个文件）→ P2P 群组已清理
```

手机侧落盘 `Download/ConAH/`，内容与源文件逐字节一致；两端重启后模块自动生效（无需手工执行任何 adb 命令）。
