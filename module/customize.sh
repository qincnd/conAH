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
if [ -f "$MODPATH/webroot/index.html" ]; then
  ui_print "[+] 已内置 KernelSU WebUI: webroot/index.html（重启激活模块后在管理器点「WebUI」进入）"
fi

# ---- 3. 脚本权限 ----
chmod 755 "$MODPATH/customize.sh" "$MODPATH/service.sh" "$MODPATH/post-fs-data.sh" \
          "$MODPATH/action.sh" "$MODPATH/uninstall.sh" 2>/dev/null
chmod 755 "$MODPATH/scripts" 2>/dev/null
chmod 755 "$MODPATH/scripts/common.sh" 2>/dev/null
chmod 644 "$MODPATH/module.prop" "$MODPATH/conf/conah.conf" 2>/dev/null

# ---- 4. 初始化配置并加载公共函数 ----
. "$MODPATH/scripts/common.sh"
conah_ensure_conf
mkdir -p "$CONAH_DIR/appdata" 2>/dev/null
chmod 755 "$CONAH_DIR" 2>/dev/null
chmod 644 "$CONAH_CONF" 2>/dev/null
# 重新安装/升级模块时清除旧的失败缓存，确保新 APK 会重新尝试安装
rm -f "$CONAH_DIR/data_app_failed_hash" 2>/dev/null

# ---- 4.5 HyperOS 17+（API >= 37）预装普通数据应用覆盖 priv-app ----
# 避免部分 HyperOS 17 ROM 以系统应用启动时在 ConfigurationController 抛 Resources NPE 崩溃。
# 仅在 HyperOS/MIUI 且 API >= 37 时执行，避免其他 ROM 产生双份 APK 副作用；
# 若安装阶段 pm 不可用（如 recovery 刷入）或失败，开机后由 service.sh / 看门狗兜底重试。
if [ -f "$APK" ] && conah_needs_data_app; then
  if command -v pm >/dev/null 2>&1; then
    if conah_install_apk_if_needed "$MODPATH" force; then
      ui_print "[+] 检测到 HyperOS/MIUI Android 17+，已预装为普通数据应用（规避 priv-app 启动崩溃）"
    else
      ui_print "[!] 数据应用预装失败（详见 $CONAH_LOG），开机后由 service.sh 看门狗兜底重试"
    fi
  else
    ui_print "[i] 当前环境 pm 不可用（如 recovery 内刷入），开机后由 service.sh 自动补装数据应用"
  fi
fi

# ---- 5. 按 conah.conf 中的 OS_MODE 判定运行模式（auto 时才自动识别）----
# 类原生 ROM 常从 vendor 带出 ro.mi.os.version.* / ro.miui.ui.version.* 等 MIUI 字段，
# 尊重用户显式写入的 OS_MODE 可以避免误判（不再改写 module.prop 名称/描述）。
conah_load_conf
if conah_is_hyperos_mode; then
  rom_tag=$(conah_rom_label)
  if [ "$OS_MODE" = "hyperos" ]; then
    ui_print "[+] 已按配置 OS_MODE=hyperos 启用「HyperOS 精简模式」（当前系统: $rom_tag）"
  else
    ui_print "[+] 检测到 $rom_tag 系统，自动切换为「HyperOS 精简模式」！"
  fi
  ui_print "    · 已关闭本模块 BLE/Wi-Fi Direct 文件互传与 Dual-AP 助手（直接走系统小米互传）"
  ui_print "    · 将隐藏本模块文件互传分享入口与文件互传磁贴"
  ui_print "    · 仅保留：配对设备 (Windows / AOSP)、局域网自动发现、共享剪贴板（文本 + 图片）"
  ui_print "      配置文件: $CONAH_CONF"
else
  if [ "$OS_MODE" = "aosp" ]; then
    ui_print "[+] 已按配置 OS_MODE=aosp 启用「完整互传模式」（当前系统: $(conah_rom_label)）"
  else
    ui_print "[+] 检测到 AOSP 环境，启用「完整互传模式」"
  fi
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
