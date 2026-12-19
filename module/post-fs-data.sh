#!/system/bin/sh
# ConAH MTA - post-fs-data：只做与 zygote 无关的早期准备工作。
# 注意：此时 Wi-Fi / 蓝牙 / PackageManager 尚未就绪，不能在此获取 p2p0 MAC 或启动 App。
MODDIR=${0%/*}
. "$MODDIR/scripts/common.sh"

conah_ensure_conf
conah_log "post-fs-data: 配置就绪 ($CONAH_CONF)"
