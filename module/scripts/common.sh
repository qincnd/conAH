#!/system/bin/sh
# ConAH MTA - 公共函数（被 service.sh / action.sh / post-fs-data.sh source）
# 兼容 Magisk (busybox ash) 与 KernelSU 的 /system/bin/sh (mksh)。

CONAH_DIR=/data/adb/conah
CONAH_CONF=$CONAH_DIR/conah.conf
CONAH_LOG=$CONAH_DIR/conah.log
CONAH_STATE=$CONAH_DIR/state
CONAH_PKG=io.conah.mta
CONAH_APK_REL=system/priv-app/ConAHMta/ConAHMta.apk
CONAH_SERVICE=io.conah.mta/.MtaForegroundService
CONAH_COMMON_SH="${CONAH_COMMON_SH:-${MODDIR:-/data/adb/modules/conah_mta}/scripts/common.sh}"

# ---------------- 日志 ----------------
conah_log() {
    [ -d "$CONAH_DIR" ] || mkdir -p "$CONAH_DIR" 2>/dev/null
    printf '%s %s\n' "$(date '+%m-%d %H:%M:%S' 2>/dev/null)" "$*" >> "$CONAH_LOG" 2>/dev/null
    # 超过 256KB 轮转
    if [ -f "$CONAH_LOG" ]; then
        sz=$(wc -c < "$CONAH_LOG" 2>/dev/null | tr -d ' ')
        case "$sz" in
            ''|*[!0-9]*) ;;
            *)
                if [ "$sz" -gt 262144 ]; then
                    mv -f "$CONAH_LOG" "$CONAH_LOG.old" 2>/dev/null
                fi
                ;;
        esac
    fi
}

# ---------------- 系统识别（HyperOS / MIUI vs AOSP） ----------------
conah_detect_hyperos() {
    os_name=$(getprop ro.mi.os.version.name 2>/dev/null | tr -d '\r\n')
    os_code=$(getprop ro.mi.os.version.code 2>/dev/null | tr -d '\r\n')
    miui_name=$(getprop ro.miui.ui.version.name 2>/dev/null | tr -d '\r\n')
    miui_code=$(getprop ro.miui.ui.version.code 2>/dev/null | tr -d '\r\n')
    if [ -n "$os_name" ] || [ -n "$os_code" ] || [ -n "$miui_name" ] || [ -n "$miui_code" ]; then
        return 0
    fi
    return 1
}

conah_rom_label() {
    os_name=$(getprop ro.mi.os.version.name 2>/dev/null | tr -d '\r\n')
    if [ -n "$os_name" ]; then
        printf 'HyperOS %s' "$os_name"
        return 0
    fi
    miui_name=$(getprop ro.miui.ui.version.name 2>/dev/null | tr -d '\r\n')
    if [ -n "$miui_name" ]; then
        printf 'MIUI %s' "$miui_name"
        return 0
    fi
    printf 'AOSP'
}

conah_is_hyperos_mode() {
    conah_load_conf
    case "$OS_MODE" in
        hyperos) return 0 ;;
        aosp) return 1 ;;
        *) conah_detect_hyperos; return $? ;;
    esac
}

# 按模式切换 App 组件可见性（HyperOS 隐藏文件互传入口；模块模式下可自动隐藏桌面图标）
conah_apply_component_mode() {
    conah_app_installed || return 0
    conah_load_conf
    if conah_is_hyperos_mode; then
        pm disable --user 0 "$CONAH_PKG/.ShareActivity" >/dev/null 2>&1
        pm disable --user 0 "$CONAH_PKG/.ConahTileService" >/dev/null 2>&1
        pm enable --user 0 "$CONAH_PKG/.TextShareActivity" >/dev/null 2>&1
        pm enable --user 0 "$CONAH_PKG/.ClipTileService" >/dev/null 2>&1
    else
        pm enable --user 0 "$CONAH_PKG/.ShareActivity" >/dev/null 2>&1
        pm enable --user 0 "$CONAH_PKG/.ConahTileService" >/dev/null 2>&1
        pm disable --user 0 "$CONAH_PKG/.TextShareActivity" >/dev/null 2>&1
        pm enable --user 0 "$CONAH_PKG/.ClipTileService" >/dev/null 2>&1
    fi
    if [ "$HIDE_ICON" = "true" ]; then
        pm disable --user 0 "$CONAH_PKG/.LauncherAlias" >/dev/null 2>&1
    else
        pm enable --user 0 "$CONAH_PKG/.LauncherAlias" >/dev/null 2>&1
    fi
}

# ---------------- 配置 ----------------
conah_ensure_conf() {
    [ -d "$CONAH_DIR" ] || mkdir -p "$CONAH_DIR" 2>/dev/null
    if [ ! -f "$CONAH_CONF" ]; then
        cat > "$CONAH_CONF" <<'EOF'
# ConAH MTA 配置（推荐在 KernelSU / Magisk 模块 WebUI 中可视化修改）
#
# 运行模式：auto（自动识别 HyperOS/MIUI 与 AOSP）| hyperos（精简模式，仅配对与共享剪贴板）| aosp（完整互传模式）
OS_MODE=auto
#
# 剪贴板后台监听授权方式：auto（自动择优）| root | shizuku | adb
AUTH_MODE=auto
#
# 开机自动唤醒互传 / 共享剪贴板服务（true/false）
AUTO_START=true
#
# 在 Root/模块模式下自动隐藏桌面图标（true/false；隐藏后仍可通过 WebUI 或长按控制中心磁贴打开）
HIDE_ICON=true
#
# 设备显示名称（留空则自动读取系统设备名，如 Mi 10S）。建议 <= 16 字节。
DEVICE_NAME=
#
# 收到 sendRequest 后是否自动接收（true/false，仅 AOSP 完整模式生效）。
AUTO_ACCEPT=true
#
# 是否启用与已配对设备的后台剪贴板双向同步（true/false）。
CLIP_SYNC=true
#
# 是否启用蓝牙靠近自动配对（true/false）。
PROXIMITY_PAIR=true
#
# 互传开启后自动关闭时长（分钟，默认 10；0 表示永不自动关闭）。
SHARE_TIMEOUT_MIN=10
#
# 是否显示通知栏常驻通知图标（true/false，默认 false 静默隐藏）。
SHOW_NOTIF=false
#
# 配对与剪贴板同步监听端口（默认 49315）。
SYNC_PORT=49315
#
# 看门狗检查间隔（秒），最小 10。
WATCHDOG_INTERVAL=30
EOF
    fi
    chmod 644 "$CONAH_CONF" 2>/dev/null
}

# 只解析 KEY=VALUE，不 source，避免执行配置里的任意命令
conah_load_conf() {
    conah_ensure_conf
    OS_MODE=auto
    AUTH_MODE=auto
    AUTO_START=true
    HIDE_ICON=true
    DEVICE_NAME=""
    AUTO_ACCEPT=true
    CLIP_SYNC=true
    PROXIMITY_PAIR=true
    SHARE_TIMEOUT_MIN=10
    SHOW_NOTIF=false
    SYNC_PORT=49315
    WATCHDOG_INTERVAL=30
    while IFS='=' read -r k v; do
        case "$k" in ''|\#*) continue ;; esac
        # 去掉行尾空白 / CR（文件可能在 Windows 上编辑过）
        v=$(printf '%s' "$v" | tr -d '\r' | sed 's/[[:space:]]*$//')
        k=$(printf '%s' "$k" | tr -d '\r' | sed 's/[[:space:]]*$//')
        case "$k" in
            OS_MODE) OS_MODE="$v" ;;
            AUTH_MODE) AUTH_MODE="$v" ;;
            AUTO_START) AUTO_START="$v" ;;
            HIDE_ICON) HIDE_ICON="$v" ;;
            DEVICE_NAME) DEVICE_NAME="$v" ;;
            AUTO_ACCEPT) AUTO_ACCEPT="$v" ;;
            CLIP_SYNC) CLIP_SYNC="$v" ;;
            PROXIMITY_PAIR) PROXIMITY_PAIR="$v" ;;
            SHARE_TIMEOUT_MIN) SHARE_TIMEOUT_MIN="$v" ;;
            SHOW_NOTIF) SHOW_NOTIF="$v" ;;
            SYNC_PORT) SYNC_PORT="$v" ;;
            WATCHDOG_INTERVAL) WATCHDOG_INTERVAL="$v" ;;
        esac
    done < "$CONAH_CONF"

    # 规范化
    case "$OS_MODE" in
        hyperos|HYPEROS|miui|MIUI) OS_MODE=hyperos ;;
        aosp|AOSP) OS_MODE=aosp ;;
        *) OS_MODE=auto ;;
    esac
    case "$AUTH_MODE" in
        root|ROOT) AUTH_MODE=root ;;
        shizuku|SHIZUKU) AUTH_MODE=shizuku ;;
        adb|ADB) AUTH_MODE=adb ;;
        *) AUTH_MODE=auto ;;
    esac
    case "$AUTO_START" in
        true|TRUE|1|yes|on)  AUTO_START=true ;;
        false|FALSE|0|no|off) AUTO_START=false ;;
        *) AUTO_START=true ;;
    esac
    case "$HIDE_ICON" in
        true|TRUE|1|yes|on)  HIDE_ICON=true ;;
        false|FALSE|0|no|off) HIDE_ICON=false ;;
        *) HIDE_ICON=true ;;
    esac
    case "$AUTO_ACCEPT" in
        true|TRUE|1|yes|on)  AUTO_ACCEPT=true ;;
        false|FALSE|0|no|off) AUTO_ACCEPT=false ;;
        *) AUTO_ACCEPT=true ;;
    esac
    case "$CLIP_SYNC" in
        true|TRUE|1|yes|on)  CLIP_SYNC=true ;;
        false|FALSE|0|no|off) CLIP_SYNC=false ;;
        *) CLIP_SYNC=true ;;
    esac
    case "$PROXIMITY_PAIR" in
        true|TRUE|1|yes|on)  PROXIMITY_PAIR=true ;;
        false|FALSE|0|no|off) PROXIMITY_PAIR=false ;;
        *) PROXIMITY_PAIR=true ;;
    esac
    case "$SHOW_NOTIF" in
        true|TRUE|1|yes|on)  SHOW_NOTIF=true ;;
        false|FALSE|0|no|off) SHOW_NOTIF=false ;;
        *) SHOW_NOTIF=false ;;
    esac
    case "$SHARE_TIMEOUT_MIN" in
        ''|*[!0-9]*) SHARE_TIMEOUT_MIN=10 ;;
    esac
    case "$SYNC_PORT" in
        ''|*[!0-9]*) SYNC_PORT=49315 ;;
        *) if [ "$SYNC_PORT" -lt 1024 ] || [ "$SYNC_PORT" -gt 65535 ]; then SYNC_PORT=49315; fi ;;
    esac
    case "$WATCHDOG_INTERVAL" in
        ''|*[!0-9]*) WATCHDOG_INTERVAL=30 ;;
        *) [ "$WATCHDOG_INTERVAL" -lt 10 ] && WATCHDOG_INTERVAL=10 ;;
    esac
    # 留空时自动读取系统设备名（如 Mi 10S）
    if [ -z "$DEVICE_NAME" ]; then
        DEVICE_NAME=$(settings get global device_name 2>/dev/null | tr -d '\r\n')
        [ "$DEVICE_NAME" = "null" ] && DEVICE_NAME=""
        [ -z "$DEVICE_NAME" ] && DEVICE_NAME=$(getprop ro.product.marketname 2>/dev/null | tr -d '\r\n')
        [ -z "$DEVICE_NAME" ] && DEVICE_NAME=$(getprop ro.product.model 2>/dev/null | tr -d '\r\n')
        [ -z "$DEVICE_NAME" ] && DEVICE_NAME="ConAH"
    fi
    DEVICE_NAME=$(printf '%s' "$DEVICE_NAME" | cut -c1-16)
}

# ---------------- 包/应用状态 ----------------
conah_app_installed() {
    pm path "$CONAH_PKG" >/dev/null 2>&1
}

conah_app_path() {
    pm path "$CONAH_PKG" 2>/dev/null | head -n 1 | cut -d: -f2
}

conah_is_system_app() {
    p=$(conah_app_path)
    case "$p" in
        /system/*|/system_ext/*|/product/*|/vendor/*) return 0 ;;
        *) return 1 ;;
    esac
}

conah_app_uid() {
    u=$(stat -c '%u' "/data/user/0/$CONAH_PKG" 2>/dev/null)
    case "$u" in
        ''|*[!0-9]*) ;;
        *) echo "$u"; return 0 ;;
    esac
    dumpsys package "$CONAH_PKG" 2>/dev/null \
        | sed -n 's/.*\(userId\|appId\|uid\)=\([0-9][0-9]*\).*/\2/p' \
        | head -n 1
}

# 判断当前 ROM 是否需要用普通数据应用覆盖 priv-app（仅 HyperOS/MIUI 且 Android 17 / API >= 37）。
# 注意：这里直接看真实系统属性 conah_detect_hyperos，而不是 OS_MODE；
# 即使 HyperOS 17 用户把 OS_MODE 设为 aosp，system/priv-app 启动依然会触发框架 NPE。
conah_needs_data_app() {
    sdk="${API:-$(getprop ro.build.version.sdk 2>/dev/null | tr -d '\r\n')}"
    case "$sdk" in
        ''|*[!0-9]*) return 1 ;;
    esac
    if [ "$sdk" -ge 37 ] && conah_detect_hyperos; then
        return 0
    fi
    return 1
}

conah_apk_fingerprint() {
    f="$1"
    [ -f "$f" ] || return 1
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$f" 2>/dev/null | awk '{print $1}'
    elif command -v md5sum >/dev/null 2>&1; then
        md5sum "$f" 2>/dev/null | awk '{print $1}'
    else
        wc -c < "$f" 2>/dev/null | tr -d ' \r\n'
    fi
}

# 安装或覆盖伴侣 APK：
#   1) 未安装时（KernelSU 未装 meta-overlayfs、或挂载失败）用 pm install 兜底；
#   2) HyperOS/MIUI Android 17+（API >= 37）上若仍为 system/priv-app 形态，用同包数据应用覆盖，
#      规避 Resources.getConfiguration() NPE 启动崩溃；
#   3) 若此前已由模块安装数据应用覆盖（存在 data_app_overlay 记录），APK 更新后同步升级。
# 可选第 2 参数为 force（如 customize.sh 安装/升级时），会忽略同哈希失败缓存。
conah_install_apk_if_needed() {
    mdir="$1"
    mode="${2:-auto}"
    apk="$mdir/$CONAH_APK_REL"
    overlay_mark="$CONAH_DIR/data_app_overlay"
    fail_mark="$CONAH_DIR/data_app_failed_hash"

    need_install=0
    reason=""
    cur_hash=""

    if ! conah_app_installed; then
        need_install=1
        reason="伴侣应用未安装"
    elif conah_needs_data_app && conah_is_system_app; then
        need_install=1
        reason="HyperOS 17+ priv-app 需覆盖为数据应用"
    elif [ -f "$apk" ] && { [ -f "$overlay_mark" ] || { [ "$mode" = "force" ] && conah_needs_data_app; }; }; then
        cur_hash=$(conah_apk_fingerprint "$apk")
        old_hash=$(cat "$overlay_mark" 2>/dev/null | tr -d ' \r\n')
        if [ "$mode" = "force" ] || { [ -n "$cur_hash" ] && [ "$cur_hash" != "$old_hash" ]; }; then
            need_install=1
            reason="同步更新数据应用覆盖副本"
        fi
    fi

    [ "$need_install" -eq 1 ] || return 0

    if [ ! -f "$apk" ]; then
        conah_log "安装跳过 ($reason): 找不到 $apk"
        return 1
    fi
    if ! command -v pm >/dev/null 2>&1; then
        conah_log "安装跳过 ($reason): 当前环境 pm 不可用"
        return 1
    fi

    [ -n "$cur_hash" ] || cur_hash=$(conah_apk_fingerprint "$apk")
    if [ "$mode" != "force" ] && [ -n "$cur_hash" ] && [ -f "$fail_mark" ]; then
        fail_hash=$(cat "$fail_mark" 2>/dev/null | tr -d ' \r\n')
        if [ "$cur_hash" = "$fail_hash" ]; then
            return 1
        fi
    fi

    tmp=/data/local/tmp/conah-mta.apk
    rm -f "$tmp" 2>/dev/null
    cp -f "$apk" "$tmp" 2>/dev/null || { conah_log "复制 APK 失败 ($reason)"; return 1; }
    chmod 644 "$tmp" 2>/dev/null
    out=$(pm install -r -g --user 0 "$tmp" 2>&1)
    res=$?
    rm -f "$tmp" 2>/dev/null
    if [ "$res" -eq 0 ]; then
        rm -f "$fail_mark" 2>/dev/null
        if conah_needs_data_app || [ -f "$overlay_mark" ]; then
            [ -d "$CONAH_DIR" ] || mkdir -p "$CONAH_DIR" 2>/dev/null
            printf '%s\n' "$cur_hash" > "$overlay_mark" 2>/dev/null
            chmod 644 "$overlay_mark" 2>/dev/null
        fi
        conah_log "APK 已通过 pm install 安装（普通应用形态，$reason）"
        return 0
    fi
    if [ -n "$cur_hash" ]; then
        [ -d "$CONAH_DIR" ] || mkdir -p "$CONAH_DIR" 2>/dev/null
        printf '%s\n' "$cur_hash" > "$fail_mark" 2>/dev/null
    fi
    conah_log "pm install 失败 ($reason, code=$res): $(printf '%s' "$out" | tr '\n' ' ' | cut -c1-200)"
    return 1
}

# ---------------- p2p0 MAC ----------------
# 互传联盟(MTA) 把 Wi-Fi Direct 接口 p2p0 的 MAC 当作设备身份。
# root 可通过 sysfs / ip 直接读取；读取不到时 App 侧还会用 LOCAL_MAC_ADDRESS 权限兜底。
conah_read_p2p0_mac() {
    mac=""
    if [ -r /sys/class/net/p2p0/address ]; then
        mac=$(tr 'A-F' 'a-f' < /sys/class/net/p2p0/address 2>/dev/null | tr -d ' \r\n')
    fi
    if [ -z "$mac" ]; then
        mac=$(ip addr show p2p0 2>/dev/null | awk '/link\/ether/{print tolower($2); exit}')
    fi
    if [ -z "$mac" ]; then
        mac=$(ifconfig p2p0 2>/dev/null | awk '/HWaddr|ether/{for(i=1;i<=NF;i++) if($i ~ /^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$/) {print tolower($i); exit}}')
    fi
    if [ -z "$mac" ]; then
        mac=$(dumpsys wifi 2>/dev/null | awk '/p2p0/{for(i=1;i<=NF;i++) if($i ~ /^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$/) {print tolower($i); exit}}' | head -n 1)
    fi
    case "$mac" in
        ''|02:00:00:00:00:00|00:00:00:00:00:00) echo "" ;;
        *) echo "$mac" ;;
    esac
}

# 把 MAC 记入状态文件 + 写进 App 自己的 files 目录（普通应用形态下 App 读不到 sysfs 时的兜底）
conah_push_mac() {
    mac="$1"
    [ -n "$mac" ] || return 0
    printf '%s\n' "$mac" > "$CONAH_DIR/mac" 2>/dev/null
    chmod 644 "$CONAH_DIR/mac" 2>/dev/null

    uid=$(conah_app_uid)
    appdir=/data/data/$CONAH_PKG
    if [ -n "$uid" ] && [ -d "$appdir" ]; then
        mkdir -p "$appdir/files" 2>/dev/null
        printf '%s\n' "$mac" > "$appdir/files/p2p0_mac" 2>/dev/null
        chown "$uid:$uid" "$appdir/files" "$appdir/files/p2p0_mac" 2>/dev/null
        chmod 700 "$appdir/files" 2>/dev/null
        chmod 600 "$appdir/files/p2p0_mac" 2>/dev/null
        chcon --reference="$appdir" "$appdir/files" "$appdir/files/p2p0_mac" 2>/dev/null || restorecon -RF "$appdir/files" 2>/dev/null
    fi
}

# ---------------- 权限 ----------------
conah_grant_perms() {
    if ! conah_app_installed; then
        return 0
    fi
    if conah_is_hyperos_mode; then
        # HyperOS 精简模式不需要蓝牙/位置/附近 Wi-Fi 运行时权限，仅授予通知与后台保活
        pm grant --user 0 "$CONAH_PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
    else
        for p in \
            android.permission.BLUETOOTH_ADVERTISE \
            android.permission.BLUETOOTH_CONNECT \
            android.permission.BLUETOOTH_SCAN \
            android.permission.NEARBY_WIFI_DEVICES \
            android.permission.ACCESS_FINE_LOCATION \
            android.permission.ACCESS_COARSE_LOCATION \
            android.permission.POST_NOTIFICATIONS; do
            pm grant --user 0 "$CONAH_PKG" "$p" >/dev/null 2>&1
        done
    fi

    # 后台运行 / 电池优化白名单 / HyperOS 自启动放行 (appop 10008)
    cmd appops set --user 0 "$CONAH_PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
    cmd appops set --user 0 "$CONAH_PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1
    cmd appops set --user 0 "$CONAH_PKG" 10008 allow >/dev/null 2>&1
    dumpsys deviceidle whitelist +"$CONAH_PKG" >/dev/null 2>&1
    am set-standby-bucket --user 0 "$CONAH_PKG" active >/dev/null 2>&1
    cmd appops set --user 0 "$CONAH_PKG" WAKE_LOCK allow >/dev/null 2>&1
}

# ---------------- 服务控制 ----------------
conah_service_running() {
    dumpsys activity services --user 0 "$CONAH_PKG" 2>/dev/null | grep -q "MtaForegroundService"
}

conah_root_framework() {
    if [ "${KSU:-}" = "true" ] || [ -d /data/adb/ksu ] || [ -x /data/adb/ksud ]; then
        printf 'KernelSU'
        return 0
    fi
    if [ -d /data/adb/magisk ] || command -v magisk >/dev/null 2>&1; then
        printf 'Magisk SU'
        return 0
    fi
    printf 'Root SU'
}

conah_sync_notif_visibility() {
    conah_load_conf
    uid=$(conah_app_uid)
    [ -n "$uid" ] || return 0
    key="0|${CONAH_PKG}|49313|null|${uid}"
    if [ "$SHOW_NOTIF" = "true" ]; then
        cmd notification unsnooze "$key" >/dev/null 2>&1
    else
        (sleep 1; cmd notification snooze --for 604800000 "$key" >/dev/null 2>&1) &
    fi
}

# conah_start_service <mac> [force]
# force: 即使已在运行也再发一次 start（onStartCommand 会更新配置）
conah_start_service() {
    mac="$1"
    force="$2"
    conah_load_conf
    if ! conah_app_installed; then
        conah_log "启动跳过: 伴侣应用未安装"
        return 1
    fi
    if conah_service_running && [ "$force" != "force" ]; then
        return 0
    fi
    if conah_is_hyperos_mode; then
        eff_mode=hyperos
        eff_fs=false
    else
        eff_mode=aosp
        eff_fs=true
    fi
    rf=$(conah_root_framework)
    out=$(am start-foreground-service --user 0 \
        -n "$CONAH_SERVICE" \
        --es mac "$mac" \
        --es device_name "$DEVICE_NAME" \
        --es os_mode "$eff_mode" \
        --es auth_mode "$AUTH_MODE" \
        --es root_framework "$rf" \
        --ez module_mode true \
        --ez file_share "$eff_fs" \
        --ez auto_start "$AUTO_START" \
        --ez hide_icon "$HIDE_ICON" \
        --ez auto_accept "$AUTO_ACCEPT" \
        --ez clip_sync "$CLIP_SYNC" \
        --ez proximity_pair "$PROXIMITY_PAIR" \
        --ez show_notif "$SHOW_NOTIF" \
        --ei share_timeout_min "$SHARE_TIMEOUT_MIN" \
        --ei sync_port "$SYNC_PORT" 2>&1)
    conah_log "am start-foreground-service ($eff_mode): $(printf '%s' "$out" | tr '\n' ' ' | cut -c1-200)"
    conah_sync_notif_visibility
    return 0
}

conah_write_state() {
    mac="$1"
    conah_load_conf
    {
        echo "UPDATED=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null)"
        if conah_is_hyperos_mode; then echo "OS_MODE=hyperos"; else echo "OS_MODE=aosp"; fi
        echo "ROM=$(conah_rom_label)"
        echo "MAC=${mac:-}"
        echo "DEVICE_NAME=$DEVICE_NAME"
        echo "AUTO_ACCEPT=$AUTO_ACCEPT"
        if conah_service_running; then echo "SERVICE=running"; else echo "SERVICE=stopped"; fi
        if conah_app_installed; then echo "PKG=$(conah_app_path)"; else echo "PKG=missing"; fi
    } > "$CONAH_STATE" 2>/dev/null
    chmod 644 "$CONAH_STATE" 2>/dev/null
}

# ---------------- 热点并发 STA 助手（root） ----------------
# 当本机开启个人热点（SoftAP/wlan2）时，WifiP2pService 通常进入 P2pDisabledState（p2p0 不可用），
# 但 wlan0 (STA) 可与 wlan2 并发。本助手监听 App 私有目录的 sta_req，通过 `cmd wifi connect-network`
# 静默把 wlan0 连入发送端的 DIRECT-xxxx 临时网络，传输完毕后再 forget-network 清理，全程不断热点。
conah_sta_write_res() {
    appdir="$1"
    uid="$2"
    msg="$3"
    tmp="$appdir/files/sta_res.tmp"
    dst="$appdir/files/sta_res"
    printf '%s\n' "$msg" > "$tmp" 2>/dev/null
    chown "$uid:$uid" "$tmp" 2>/dev/null
    chmod 600 "$tmp" 2>/dev/null
    chcon --reference="$appdir" "$tmp" 2>/dev/null || restorecon "$tmp" 2>/dev/null
    mv -f "$tmp" "$dst" 2>/dev/null
}

conah_sta_forget_ssid() {
    target="$1"
    [ -n "$target" ] || return 0
    cmd wifi list-networks 2>/dev/null | while IFS= read -r line; do
        # 行格式: "<id>   <ssid>   <security>"
        nid=$(printf '%s\n' "$line" | awk '{print $1}')
        case "$nid" in ''|*[!0-9]*) continue ;; esac
        case "$line" in
            *" $target "*|*"	$target "*)
                cmd wifi forget-network "$nid" >/dev/null 2>&1
                conah_log "sta_helper: 已清理临时网络 id=$nid ssid=$target"
                ;;
        esac
    done
}

# 检测当前活跃的个人热点（SoftAP）接口、真实频点(MHz)、频段(2/5/0)与 BSSID
# 输出: <active:0|1>\t<freq>\t<band:2|5|0>\t<iface>\t<bssid>
conah_read_hotspot_band() {
    hs_iface=""
    for cand in wlan2 ap0 swlan0; do
        if ip -4 addr show "$cand" 2>/dev/null | grep -q "inet "; then
            hs_iface="$cand"
            break
        fi
    done
    if [ -z "$hs_iface" ]; then
        printf '0\t0\t0\t\t\n'
        return 0
    fi

    hs_line=$(dumpsys wifi 2>/dev/null | grep "mCurrentSoftApInfoMap" | grep "${hs_iface}=SoftApInfo" | head -n 1)
    hs_freq=$(printf '%s\n' "$hs_line" | sed -n 's/.*frequency=[[:space:]]*\([0-9][0-9]*\).*/\1/p')
    hs_bssid=$(printf '%s\n' "$hs_line" | sed -n 's/.*bssid=[[:space:]]*\([0-9a-fA-F:]*\).*/\1/p')

    # 若 dumpsys 未给出频点，回退读取 SoftAP 配置 XML 的 Band
    if [ -z "$hs_freq" ] || [ "$hs_freq" = "0" ]; then
        xml=/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml
        [ -f "$xml" ] || xml=/data/misc/wifi/WifiConfigStoreSoftAp.xml
        if [ -r "$xml" ]; then
            cfg_band=$(sed -n 's/.*<int name="Band" value="\([0-9]*\)".*/\1/p' "$xml" | head -n 1)
            case "$cfg_band" in
                1) hs_freq=2437 ;;
                2|3) hs_freq=5745 ;;
                *) hs_freq=0 ;;
            esac
        else
            hs_freq=0
        fi
    fi

    hs_band=0
    case "$hs_freq" in
        ''|*[!0-9]*) hs_freq=0; hs_band=0 ;;
        *)
            if [ "$hs_freq" -ge 5000 ]; then
                hs_band=5
            elif [ "$hs_freq" -ge 2400 ] && [ "$hs_freq" -le 2500 ]; then
                hs_band=2
            fi
            ;;
    esac

    printf '1\t%s\t%s\t%s\t%s\n' "$hs_freq" "$hs_band" "$hs_iface" "$hs_bssid"
    return 0
}

# 读取当前开启的个人热点（SoftAP / wlan2）的 SSID / PSK / 真实频点 / IPv4 / BSSID，供发送端在双 AP 不可用时兜底复用
conah_read_softap_info() {
    TAB=$(printf '\t')
    IFS="$TAB" read -r hs_active hs_freq hs_band hs_iface hs_bssid <<EOF
$(conah_read_hotspot_band)
EOF
    [ "$hs_active" = "1" ] && [ -n "$hs_iface" ] || return 1
    ap_ip=$(ip -4 addr show "$hs_iface" 2>/dev/null | awk '/inet /{split($2,a,"/"); print a[1]; exit}')
    [ -n "$ap_ip" ] || return 1

    xml=/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml
    [ -f "$xml" ] || xml=/data/misc/wifi/WifiConfigStoreSoftAp.xml
    ap_ssid=""
    ap_psk=""
    if [ -r "$xml" ]; then
        ap_ssid=$(sed -n 's/.*<string name="WifiSsid">\(.*\)<\/string>.*/\1/p' "$xml" | head -n 1 | sed 's/^&quot;//;s/&quot;$//;s/^"//;s/"$//')
        [ -z "$ap_ssid" ] && ap_ssid=$(sed -n 's/.*<string name="SSID">\(.*\)<\/string>.*/\1/p' "$xml" | head -n 1 | sed 's/^&quot;//;s/&quot;$//;s/^"//;s/"$//')
        ap_psk=$(sed -n 's/.*<string name="Passphrase">\(.*\)<\/string>.*/\1/p' "$xml" | head -n 1)
        [ -z "$ap_psk" ] && ap_psk=$(sed -n 's/.*<string name="PreSharedKey">\(.*\)<\/string>.*/\1/p' "$xml" | head -n 1)
    fi
    # 兜底：从 dumpsys wifi 提取当前 SoftAp ssid/passphrase
    if [ -z "$ap_ssid" ] || [ -z "$ap_psk" ]; then
        dump=$(dumpsys wifi 2>/dev/null | grep -A 30 "mSoftApConfiguration\|SoftApConfiguration")
        [ -z "$ap_ssid" ] && ap_ssid=$(printf '%s\n' "$dump" | sed -n 's/.*ssid="\([^"]*\)".*/\1/p' | head -n 1)
        [ -z "$ap_psk" ] && ap_psk=$(printf '%s\n' "$dump" | sed -n 's/.*Passphrase: \([^ ,]*\).*/\1/p' | head -n 1)
    fi
    [ -n "$ap_ssid" ] && [ -n "$ap_psk" ] || return 1
    ap_freq="${hs_freq:-5745}"
    [ "$ap_freq" = "0" ] && ap_freq=5745
    printf '%s\t%s\t%s\t%s\t%s\n' "$ap_ssid" "$ap_psk" "$ap_freq" "$ap_ip" "$hs_bssid"
    return 0
}

# 在个人热点不断的前提下，通过 Android LocalOnlyHotspot (LOHS) 在另一频段拉起独立第二 AP (双 AP 并发)
# 输出: <iface>\t<freq>\t<ip>\t<bssid>
conah_start_dual_ap() {
    da_ssid="$1"
    da_psk="$2"
    da_band="$3"
    [ -n "$da_ssid" ] && [ -n "$da_psk" ] || return 1
    case "$da_band" in
        2|5) ;;
        *) da_band=5 ;;
    esac

    TAB=$(printf '\t')
    IFS="$TAB" read -r _ _ _ hs_iface _ <<EOF
$(conah_read_hotspot_band)
EOF

    if ip -4 addr show wlan0 2>/dev/null | grep -q "inet "; then
        touch "$CONAH_DIR/dual_ap_had_sta" 2>/dev/null
    else
        rm -f "$CONAH_DIR/dual_ap_had_sta" 2>/dev/null
    fi

    cmd wifi stop-lohs >/dev/null 2>&1
    da_out=$(cmd wifi start-lohs "$da_ssid" wpa2 "$da_psk" -b "$da_band" 2>&1)
    da_rc=$?
    conah_log "sta_helper: start-lohs band=${da_band}G rc=$da_rc out=$(printf '%s' "$da_out" | tr '\n' ' ' | cut -c1-180)"
    if [ "$da_rc" -ne 0 ]; then
        return 1
    fi

    # 轮询最多 4 秒等待新 LOHS 接口（如 wlan3，排除个人热点 hs_iface）获取频点、BSSID 与 IPv4
    da_iface=""
    da_freq=""
    da_bssid=""
    da_ip=""
    i=0
    while [ "$i" -lt 16 ]; do
        # 优先从 dumpsys wifi 的 mCurrentSoftApInfoMap 找非 hs_iface 的活跃 SoftApInfo
        map_lines=$(dumpsys wifi 2>/dev/null | grep "mCurrentSoftApInfoMap" | grep "SoftApInfo{")
        # 也把 start-lohs 输出拼进去以防 dumpsys 延迟
        combined=$(printf '%s\n%s\n' "$map_lines" "$da_out")
        cand_line=""
        while IFS= read -r ln; do
            case "$ln" in
                *"=SoftApInfo{"*)
                    cand_if=$(printf '%s\n' "$ln" | sed -n 's/.*{\([a-zA-Z0-9_]*\)=SoftApInfo.*/\1/p')
                    if [ -n "$cand_if" ] && [ "$cand_if" != "$hs_iface" ]; then
                        cand_line="$ln"
                        da_iface="$cand_if"
                        break
                    fi
                    ;;
            esac
        done <<EOF
$combined
EOF
        if [ -n "$da_iface" ]; then
            da_freq=$(printf '%s\n' "$cand_line" | sed -n 's/.*frequency=[[:space:]]*\([0-9][0-9]*\).*/\1/p')
            da_bssid=$(printf '%s\n' "$cand_line" | sed -n 's/.*bssid=[[:space:]]*\([0-9a-fA-F:]*\).*/\1/p')
            da_ip=$(ip -4 addr show "$da_iface" 2>/dev/null | awk '/inet /{split($2,a,"/"); print a[1]; exit}')
            if [ -n "$da_ip" ] && [ -n "$da_freq" ]; then
                printf '%s\t%s\t%s\t%s\n' "$da_iface" "$da_freq" "$da_ip" "$da_bssid"
                return 0
            fi
        fi
        sleep 0.25 2>/dev/null || sleep 1
        i=$((i + 1))
    done

    cmd wifi stop-lohs >/dev/null 2>&1
    return 1
}

conah_stop_dual_ap() {
    cmd wifi stop-lohs >/dev/null 2>&1
    conah_log "sta_helper: stop-lohs 已执行（保留个人热点）"
    if [ -f "$CONAH_DIR/dual_ap_had_sta" ]; then
        rm -f "$CONAH_DIR/dual_ap_had_sta" 2>/dev/null
        sleep 0.5 2>/dev/null || sleep 1
        if ! ip -4 addr show wlan0 2>/dev/null | grep -q "inet "; then
            cmd wifi set-wifi-enabled enabled >/dev/null 2>&1
        fi
    fi
    return 0
}

conah_sta_helper_loop() {
    appdir=/data/user/0/$CONAH_PKG
    req=$appdir/files/sta_req
    TAB=$(printf '\t')
    conah_log "sta_helper: 已启动 (pid=$$)"
    while true; do
        if [ -f "$req" ]; then
            cmd_name=""; req_id=""; ssid=""; psk=""; arg5=""
            IFS="$TAB" read -r cmd_name req_id ssid psk arg5 < "$req"
            rm -f "$req" 2>/dev/null
            cmd_name=$(printf '%s' "$cmd_name" | tr -d '\r')
            req_id=$(printf '%s' "$req_id" | tr -d '\r')
            ssid=$(printf '%s' "$ssid" | tr -d '\r')
            psk=$(printf '%s' "$psk" | tr -d '\r')
            arg5=$(printf '%s' "$arg5" | tr -d '\r')
            uid=$(conah_app_uid)

            if [ "$cmd_name" = "CONNECT" ] && [ -n "$ssid" ] && [ -n "$psk" ]; then
                conah_log "sta_helper: CONNECT ssid=$ssid"
                # 清理同名残留（避免重复保存）
                conah_sta_forget_ssid "$ssid"
                out=$(cmd wifi connect-network "$ssid" wpa2 "$psk" -d -r none 2>&1)
                rc=$?
                conah_log "sta_helper: connect-network rc=$rc out=$(printf '%s' "$out" | tr '\n' ' ' | cut -c1-160)"
                if [ "$rc" -eq 0 ]; then
                    conah_sta_write_res "$appdir" "$uid" "OK${TAB}${req_id}"
                else
                    conah_sta_write_res "$appdir" "$uid" "ERR${TAB}${req_id}${TAB}$(printf '%s' "$out" | tr '\n' ' ')"
                fi
            elif [ "$cmd_name" = "DISCONNECT" ] && [ -n "$ssid" ]; then
                conah_sta_forget_ssid "$ssid"
                conah_sta_write_res "$appdir" "$uid" "OK${TAB}${req_id}"
            elif [ "$cmd_name" = "GET_HOTSPOT_BAND" ]; then
                band_info=$(conah_read_hotspot_band)
                conah_sta_write_res "$appdir" "$uid" "OK${TAB}${req_id}${TAB}${band_info}"
            elif [ "$cmd_name" = "START_DUAL_AP" ] && [ -n "$ssid" ] && [ -n "$psk" ]; then
                da_info=$(conah_start_dual_ap "$ssid" "$psk" "$arg5")
                if [ -n "$da_info" ]; then
                    conah_sta_write_res "$appdir" "$uid" "OK${TAB}${req_id}${TAB}${da_info}"
                    conah_log "sta_helper: START_DUAL_AP ok ($da_info)"
                else
                    conah_sta_write_res "$appdir" "$uid" "ERR${TAB}${req_id}${TAB}start_dual_ap_failed"
                    conah_log "sta_helper: START_DUAL_AP 失败"
                fi
            elif [ "$cmd_name" = "STOP_DUAL_AP" ]; then
                conah_stop_dual_ap
                conah_sta_write_res "$appdir" "$uid" "OK${TAB}${req_id}"
            elif [ "$cmd_name" = "GET_SOFTAP" ]; then
                info=$(conah_read_softap_info)
                if [ -n "$info" ]; then
                    conah_sta_write_res "$appdir" "$uid" "OK${TAB}${req_id}${TAB}${info}"
                    conah_log "sta_helper: GET_SOFTAP ok"
                else
                    conah_sta_write_res "$appdir" "$uid" "ERR${TAB}${req_id}${TAB}no_softap"
                    conah_log "sta_helper: GET_SOFTAP 未获取到活跃热点"
                fi
            else
                conah_log "sta_helper: 忽略未知请求 cmd=$cmd_name req=$req_id ssid=$ssid"
            fi
        fi
        sleep 0.2 2>/dev/null || sleep 1
    done
}

conah_ensure_sta_helper() {
    pidfile="$CONAH_DIR/sta_helper.pid"
    if [ -f "$pidfile" ]; then
        oldpid=$(cat "$pidfile" 2>/dev/null)
        if [ -n "$oldpid" ] && kill -0 "$oldpid" 2>/dev/null; then
            return 0
        fi
    fi
    # 脱离调用方会话，防止 action.sh / adb shell 退出时发出 SIGHUP 杀掉守护循环
    if command -v setsid >/dev/null 2>&1; then
        setsid /system/bin/sh -c '. "$1"; conah_sta_helper_loop' _ "$CONAH_COMMON_SH" </dev/null >/dev/null 2>&1 &
    elif command -v nohup >/dev/null 2>&1; then
        nohup /system/bin/sh -c '. "$1"; conah_sta_helper_loop' _ "$CONAH_COMMON_SH" </dev/null >/dev/null 2>&1 &
    else
        ( trap '' HUP; conah_sta_helper_loop ) </dev/null >/dev/null 2>&1 &
    fi
    echo "$!" > "$pidfile" 2>/dev/null
}

conah_ensure_clip_daemon() {
    pidfile="$CONAH_DIR/clip_daemon.pid"
    if [ -f "$pidfile" ]; then
        oldpid=$(cat "$pidfile" 2>/dev/null)
        if [ -n "$oldpid" ] && kill -0 "$oldpid" 2>/dev/null; then
            return 0
        fi
    fi
    conah_load_conf
    if [ "$CLIP_SYNC" != "true" ]; then
        return 0
    fi
    # 仅在 auto 或 root 授权模式下由模块自动以 root 拉起 ClipDaemon；shizuku / adb 模式交由对应授权端启动
    if [ "$AUTH_MODE" = "shizuku" ] || [ "$AUTH_MODE" = "adb" ]; then
        return 0
    fi
    apk=$(conah_app_path)
    if [ -z "$apk" ] || [ ! -f "$apk" ]; then
        return 1
    fi
    if command -v setsid >/dev/null 2>&1; then
        setsid /system/bin/sh -c 'CLASSPATH="$1" exec /system/bin/app_process / io.conah.mta.ClipDaemon "$2" --source=root' _ "$apk" "$SYNC_PORT" </dev/null >/dev/null 2>&1 &
    elif command -v nohup >/dev/null 2>&1; then
        nohup /system/bin/sh -c 'CLASSPATH="$1" exec /system/bin/app_process / io.conah.mta.ClipDaemon "$2" --source=root' _ "$apk" "$SYNC_PORT" </dev/null >/dev/null 2>&1 &
    else
        ( trap '' HUP; CLASSPATH="$apk" /system/bin/app_process / io.conah.mta.ClipDaemon "$SYNC_PORT" --source=root ) </dev/null >/dev/null 2>&1 &
    fi
    echo "$!" > "$pidfile" 2>/dev/null
    conah_log "clip_daemon: 已启动 (pid=$!, port=$SYNC_PORT)"
}

# ---------------- 总入口 ----------------
conah_apply() {
    mdir="$1"
    conah_ensure_conf
    conah_load_conf

    conah_install_apk_if_needed "$mdir"
    conah_grant_perms
    conah_apply_component_mode

    if conah_is_hyperos_mode; then
        # HyperOS 精简模式：不启动 sta_helper、不读取 p2p0 MAC、不开启 BLE/Wi-Fi Direct 互传
        mac=""
        if [ "$AUTO_START" = "true" ] && [ ! -f "/data/user/0/$CONAH_PKG/files/user_stopped" ]; then
            conah_start_service ""
        fi
        conah_ensure_clip_daemon
        conah_write_state ""
        conah_log "apply 完成 [HyperOS精简模式]: rom=$(conah_rom_label) name=$DEVICE_NAME auth=$AUTH_MODE auto_start=$AUTO_START hide_icon=$HIDE_ICON clip_sync=$CLIP_SYNC port=$SYNC_PORT"
    else
        conah_ensure_sta_helper
        mac=$(conah_read_p2p0_mac)
        conah_push_mac "$mac"
        if [ "$AUTO_START" = "true" ] && [ ! -f "/data/user/0/$CONAH_PKG/files/user_stopped" ]; then
            conah_start_service "$mac"
        fi
        conah_ensure_clip_daemon
        conah_write_state "$mac"
        conah_log "apply 完成 [AOSP完整模式]: pkg=$(conah_app_path | tr -d '\n') mac=${mac:-未知} name=$DEVICE_NAME auth=$AUTH_MODE auto_start=$AUTO_START hide_icon=$HIDE_ICON auto_accept=$AUTO_ACCEPT clip_sync=$CLIP_SYNC port=$SYNC_PORT"
    fi
}
