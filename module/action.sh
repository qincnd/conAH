#!/system/bin/sh
# ConAH MTA - 模块「操作」按钮（Magisk App / KernelSU Manager）
# 作用：显示状态 + 立即重新应用配置并拉起服务（修改 conah.conf 后点一下即可，无需重启）。
MODDIR=${0%/*}
. "$MODDIR/scripts/common.sh"

conah_load_conf
conah_ensure_conf

echo "================ ConAH MTA 状态 ================"
if conah_app_installed; then
    p=$(conah_app_path)
    echo "伴侣应用 : 已安装 ($p)"
    if conah_is_system_app; then
        echo "安装形态 : 系统应用 (systemless priv-app)"
    else
        echo "安装形态 : 普通用户应用 (APK 由模块 pm install)"
    fi
else
    echo "伴侣应用 : 未安装 (请确认模块包内 system/priv-app/ConAHMta/ConAHMta.apk 存在并重启)"
fi

if conah_is_hyperos_mode; then
    echo "运行模式 : HyperOS/MIUI 精简模式（$(conah_rom_label)，仅配对与共享剪贴板，文件传输走系统小米互传）"
    mac=""
else
    echo "运行模式 : AOSP 完整互传模式（$(conah_rom_label)）"
    mac=$(conah_read_p2p0_mac)
    echo "p2p0 MAC : ${mac:-未读到（Wi-Fi 未开或 p2p0 尚未创建）}"
    echo "自动接收 : $AUTO_ACCEPT"
fi
echo "设备名称 : $DEVICE_NAME"
echo "授权模式 : $AUTH_MODE · 开机唤醒: $AUTO_START · 隐藏图标: $HIDE_ICON"
echo "共享剪贴板: $CLIP_SYNC (端口 $SYNC_PORT)"
if conah_service_running; then
    echo "前台服务 : 运行中"
else
    echo "前台服务 : 未运行"
fi
echo "配置文件 : $CONAH_CONF"
echo "日志文件 : $CONAH_LOG"

echo "------------------------------------------------"
echo "正在重新应用配置..."
rm -f "/data/user/0/$CONAH_PKG/files/user_stopped" 2>/dev/null
conah_grant_perms
conah_apply_component_mode
if ! conah_is_hyperos_mode; then
    conah_ensure_sta_helper
    conah_push_mac "$mac"
fi
conah_ensure_clip_daemon
if conah_service_running; then
    conah_start_service "$mac" force
else
    conah_start_service "$mac"
fi
conah_write_state "$mac"
conah_log "action.sh: 手动重新应用"

echo "---------------- 最近日志 ----------------"
tail -n 15 "$CONAH_LOG" 2>/dev/null
echo "================================================"
