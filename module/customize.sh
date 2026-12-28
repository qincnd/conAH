#!/system/bin/sh
# ConAH MTA - Magisk / KernelSU 安装脚本（由安装器 source 执行）
# 可用变量：MODPATH (模块暂存目录)、KSU (KernelSU 时为 true)、API (部分安装器提供)

ui_print() { printf '%s\n' "$1"; }
command -v abort >/dev/null 2>&1 || abort() { ui_print "$1"; exit 1; }

MODDIR="$MODPATH"

# ---- 1. Android 版本检查：最低 Android 12 (API 31) ----
sdk="${API:-$(getprop ro.build.version.sdk 2>/dev/null)}"
case "$sdk" in
  ''|*[!0-9]*) ui_print "[-] 无法读取 Android API 级别，跳过版本检查" ;;
  *)
    if [ "$sdk" -lt 31 ]; then
      abort "[-] ConAH MTA 需要 Android 12 (API 31) 及以上，当前 API=$sdk"
    fi
    ui_print "[+] Android API $sdk，满足要求 (>=31)"
    ;;
esac

# ---- 2. 确认内置 APK 与 WebUI 是否存在（按 KernelSU 文档要求，不修改 webroot 权限与 SELinux 上下文）----
APK="$MODPATH/system/priv-app/ConAHMta/ConAHMta.apk"
if [ -f "$APK" ]; then
  ui_print "[+] 已内置伴侣 APK: $(wc -c < "$APK" | tr -d ' ') 字节"
else
  ui_print "[!] 未找到内置 APK，模块脚本仍会安装，但需要自行把 APK 放到:"
  ui_print "    $APK"
fi
# ---- 2.5 预装为普通数据应用（规避部分 ROM 上 system_app 形态启动崩溃）----
# 现象：HyperOS 17 / Android 17 等 ROM 会把本模块挂载的 priv-app 当系统应用启动，进程在
#       ActivityThread.handleBindApplication → ConfigurationController.updateLocaleListFromAppContext
#       处抛 java.lang.NullPointerException: ... Resources.getConfiguration() on null，反复闪退。
# 处理：额外安装一份同签名的数据应用副本；PackageManager 会优先运行数据应用，系统分区里那份
#       降级为「被覆盖的系统应用」不再被执行。安装失败（recovery 内刷入、pm 不可用等）时保持
#       原行为，不影响模块正常使用。
if [ -f "$APK" ] && command -v pm >/dev/null 2>&1; then
  _tmp_apk=/data/local/tmp/conah-mta-preinstall.apk
  if cp -f "$APK" "$_tmp_apk" 2>/dev/null; then
    chmod 644 "$_tmp_apk" 2>/dev/null
    if pm install -r -g --user 0 "$_tmp_apk" >/dev/null 2>&1; then
      ui_print "[+] 伴侣 App 已预装为普通数据应用（可规避 system_app 启动崩溃）"
    else
      ui_print "[!] 数据应用预装失败，开机后由 service.sh 的看门狗重试"
    fi
    rm -f "$_tmp_apk" 2>/dev/null
  fi
fi

if [ -f "$MODPATH/webroot/index.html" ]; then
  ui_print "[+] 已内置 KernelSU WebUI: webroot/index.html（重启激活模块后在管理器点「WebUI」进入）"
fi

# ---- 3. 脚本权限 ----
chmod 755 "$MODPATH/customize.sh" "$MODPATH/service.sh" "$MODPATH/post-fs-data.sh" \
          "$MODPATH/action.sh" "$MODPATH/uninstall.sh" 2>/dev/null
chmod 755 "$MODPATH/scripts" 2>/dev/null
chmod 755 "$MODPATH/scripts/common.sh" 2>/dev/null
chmod 644 "$MODPATH/module.prop" "$MODPATH/conf/conah.conf" 2>/dev/null

# ---- 4. 初始化配置并自动识别 HyperOS / MIUI vs AOSP ----
. "$MODPATH/scripts/common.sh"
conah_ensure_conf
mkdir -p "$CONAH_DIR/appdata" 2>/dev/null
chmod 755 "$CONAH_DIR" 2>/dev/null
chmod 644 "$CONAH_CONF" 2>/dev/null

# 按 conah.conf 中的 OS_MODE 判定模式（auto 时才自动识别）：
# 类原生 ROM 常从 vendor 带出 ro.mi.os.version.* / ro.miui.ui.version.* 等 MIUI 字段，
# 直接探针会被误判成 HyperOS 而进入「精简模式」，导致 BLE 0x3331 不广播、分享面板无入口。
# 尊重用户显式写入的 OS_MODE 可以绕过这类误判（本机就设为 OS_MODE=aosp）。
if conah_is_hyperos_mode; then
  rom_tag=$(conah_rom_label)
  ui_print "[+] 检测到 $rom_tag 系统，自动切换为「HyperOS 精简模式」！"
  ui_print "    · 已关闭本模块 BLE/Wi-Fi Direct 文件互传与 Dual-AP 助手（直接走系统小米互传）"
  ui_print "    · 将隐藏本模块文件互传分享入口与文件互传磁贴"
  ui_print "    · 仅保留：配对设备 (Windows / AOSP)、局域网自动发现、共享剪贴板（文本 + 图片）"
  # 同步更新管理器中的模块描述，方便直观区分当前设备运行模式
  if [ -f "$MODPATH/module.prop" ]; then
    sed -i 's/^name=.*/name=ConAH 共享剪贴板与配对 (HyperOS 精简版)/' "$MODPATH/module.prop" 2>/dev/null || true
    sed -i 's/^description=.*/description=HyperOS\/MIUI 自动精简模式：文件传输继续使用系统「小米互传」，本模块已隐藏文件互传入口，仅保留与 Windows\/AOSP 的设备配对、局域网自动发现与双向共享剪贴板（文本+图片）。/' "$MODPATH/module.prop" 2>/dev/null || true
  fi
  # 删除 HyperOS 下不需要的 privapp 权限配置，仅保留普通伴侣能力（可选）
  ui_print "      配置文件: $CONAH_CONF"
else
  ui_print "[+] 检测到 AOSP 环境，启用「完整互传模式」"
  ui_print "      配置文件: $CONAH_CONF"
  ui_print "      安装完成。重启后模块会自动:"
  ui_print "        1) 把伴侣 App 以 systemless 特权应用方式挂载 (需要 Magisk 或 KernelSU + meta-overlayfs)"
  ui_print "        2) 授予蓝牙/附近设备/定位等运行时权限并加入电池白名单"
  ui_print "        3) 读取 p2p0 MAC 并启动前台服务开始 BLE 广播"
  ui_print "        4) 启动局域网自动发现与共享剪贴板（文本 + 图片）"
  ui_print "      如未挂载为系统应用，脚本会自动通过 pm install 安装为普通应用（功能相同，MAC 由模块注入）。"
fi

if [ "$KSU" = "true" ]; then
  ui_print "[i] 检测到 KernelSU：若未安装 meta-overlayfs 元模块，system/ 下的 priv-app 不会被挂载，"
  ui_print "    此时会自动退回普通应用安装模式（功能不受影响）。"
fi
