#!/system/bin/sh
# ConAH MTA - late_start service：等待开机完成后应用配置、启动伴侣服务并看门狗保活。
MODDIR=${0%/*}
. "$MODDIR/scripts/common.sh"

conah_service_main() {
    # ---- 等待 boot_completed（最多 240s）----
    n=0
    while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ "$n" -lt 120 ]; do
        sleep 2
        n=$((n + 1))
    done

    # 给 PackageManager / Wi-Fi / 蓝牙一点初始化时间
    sleep 10

    conah_apply "$MODDIR"

    # ---- 看门狗循环 ----
    while true; do
        conah_load_conf
        if ! conah_is_hyperos_mode; then
            conah_ensure_sta_helper
        fi
        conah_ensure_clip_daemon
        sleep "$WATCHDOG_INTERVAL"

        if ! conah_app_installed || { conah_needs_data_app && conah_is_system_app; }; then
            conah_log "看门狗: 检查/补装伴侣应用（缺失或需覆盖 priv-app）"
            conah_install_apk_if_needed "$MODDIR"
            conah_apply_component_mode
            sleep 2
        fi

        if ! conah_service_running; then
            if [ "$AUTO_START" != "true" ] || [ -f "/data/user/0/$CONAH_PKG/files/user_stopped" ]; then
                # 未启用开机/自动唤醒或用户通过快捷磁贴主动关闭，看门狗不强行拉起
                :
            else
                conah_log "看门狗: 服务未运行，重新拉起"
                if conah_is_hyperos_mode; then
                    conah_start_service ""
                else
                    mac=$(conah_read_p2p0_mac)
                    conah_push_mac "$mac"
                    conah_start_service "$mac"
                fi
            fi
        elif ! conah_is_hyperos_mode; then
            # AOSP 运行中：检测 p2p0 MAC 变化（Wi-Fi 开关、随机 MAC 轮换等）并同步给 App
            newmac=$(conah_read_p2p0_mac)
            oldmac=$(cat "$CONAH_DIR/mac" 2>/dev/null)
            if [ -n "$newmac" ] && [ "$newmac" != "$oldmac" ]; then
                conah_log "检测到 p2p0 MAC 变化: ${oldmac:-无} -> $newmac"
                conah_push_mac "$newmac"
            fi
        fi
    done
}

conah_service_main &
exit 0
