#!/system/bin/sh
# ConAH MTA - 卸载清理：停止服务、卸载 App（若为普通应用安装形态）、删除配置。
# 由 Magisk / KernelSU 在移除模块时执行。

CONAH_PKG=io.conah.mta

if [ -f /data/adb/conah/sta_helper.pid ]; then
    kill "$(cat /data/adb/conah/sta_helper.pid 2>/dev/null)" 2>/dev/null
fi
if [ -f /data/adb/conah/clip_daemon.pid ]; then
    kill "$(cat /data/adb/conah/clip_daemon.pid 2>/dev/null)" 2>/dev/null
fi
am force-stop "$CONAH_PKG" 2>/dev/null

# 仅当包仍存在（说明不是 systemless 挂载的 priv-app，而是模块 pm install 的普通应用）才卸载
if pm path "$CONAH_PKG" >/dev/null 2>&1; then
    pm uninstall --user 0 "$CONAH_PKG" >/dev/null 2>&1
    pm uninstall "$CONAH_PKG" >/dev/null 2>&1
fi

rm -rf /data/adb/conah 2>/dev/null
exit 0
