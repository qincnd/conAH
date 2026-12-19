package io.conah.mta

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 与模块 root 守护进程 `sta_helper` 通信的统一线程安全封装：
 *  - 检测本机个人热点（SoftAP）活跃状态与真实频段（2.4GHz / 5GHz）
 *  - 在个人热点不断的前提下，于另一频段启停独立临时传输 AP（LocalOnlyHotspot，双 AP 并发）
 *  - 兜底读取当前活跃个人热点信息
 */
object RootWifiHelper {

    data class HotspotBandInfo(
        val active: Boolean,
        val freqMhz: Int,
        val band: Int,   // 2 = 2.4GHz, 5 = 5GHz, 0 = 未知/未开启
        val iface: String
    ) {
        val is5Ghz: Boolean get() = band == 5 || freqMhz >= 5000
        val is24Ghz: Boolean get() = band == 2 || freqMhz in 2400..2500
    }

    data class DualApInfo(
        val iface: String,
        val freqMhz: Int,
        val ip: String,
        val bssid: String,
        val ssid: String,
        val psk: String
    )

    data class ActiveSoftApInfo(
        val ssid: String,
        val psk: String,
        val freqMhz: Int,
        val ip: String,
        val bssid: String
    )

    private val ipcLock = Any()
    private val HOTSPOT_IFACES = setOf("wlan2", "ap0", "swlan0")

    /** 快速零 IPC 检测：当前是否存在 UP 且带有 IPv4 地址的个人热点网卡 */
    fun hasLocalHotspotInterface(): Boolean = runCatching {
        val nics = NetworkInterface.getNetworkInterfaces()?.toList() ?: return false
        nics.any { nic ->
            nic.name in HOTSPOT_IFACES && nic.isUp &&
                nic.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
        }
    }.getOrDefault(false)

    fun queryHotspotBand(context: Context): HotspotBandInfo {
        if (!hasLocalHotspotInterface()) {
            return HotspotBandInfo(active = false, freqMhz = 0, band = 0, iface = "")
        }
        val parts = sendCommand(context, "GET_HOTSPOT_BAND", emptyList(), timeoutMs = 2500L)
        if (parts != null && parts.size >= 5 && parts[0] == "OK") {
            val active = parts[2] == "1"
            val freq = parts[3].toIntOrNull() ?: 0
            val band = parts[4].toIntOrNull() ?: when {
                freq >= 5000 -> 5
                freq in 2400..2500 -> 2
                else -> 0
            }
            val iface = parts.getOrNull(5) ?: "wlan2"
            return HotspotBandInfo(active = active, freqMhz = freq, band = band, iface = iface)
        }
        return HotspotBandInfo(active = true, freqMhz = 0, band = 0, iface = "wlan2")
    }

    fun startDualAp(context: Context, ssid: String, psk: String, targetBand: Int): DualApInfo? {
        val bandArg = if (targetBand == 2) "2" else "5"
        val parts = sendCommand(context, "START_DUAL_AP", listOf(ssid, psk, bandArg), timeoutMs = 8000L)
        if (parts == null) {
            ConahLog.d(context, "[DUAL_AP] START_DUAL_AP 超时无响应（请确认模块 sta_helper 运行中）")
            return null
        }
        if (parts[0] != "OK" || parts.size < 6) {
            ConahLog.d(context, "[DUAL_AP] START_DUAL_AP 失败: ${parts.joinToString(" | ")}")
            return null
        }
        val iface = parts[2]
        val freq = parts[3].toIntOrNull() ?: if (targetBand == 2) 2437 else 5745
        val ip = parts[4]
        val bssid = parts[5]
        return DualApInfo(
            iface = iface,
            freqMhz = freq,
            ip = ip,
            bssid = bssid,
            ssid = ssid,
            psk = psk
        )
    }

    fun stopDualAp(context: Context) {
        val parts = sendCommand(context, "STOP_DUAL_AP", emptyList(), timeoutMs = 4000L)
        ConahLog.d(context, "[DUAL_AP] STOP_DUAL_AP -> ${parts?.joinToString(" | ") ?: "timeout"}")
    }

    fun queryActiveSoftAp(context: Context): ActiveSoftApInfo? {
        val parts = sendCommand(context, "GET_SOFTAP", emptyList(), timeoutMs = 3000L)
        if (parts != null && parts.size >= 6 && parts[0] == "OK") {
            val ssid = parts[2]
            val psk = parts[3]
            val freq = parts[4].toIntOrNull() ?: 5745
            val ip = parts[5]
            val bssid = parts.getOrNull(6) ?: ""
            if (ssid.isNotBlank() && psk.isNotBlank()) {
                return ActiveSoftApInfo(ssid = ssid, psk = psk, freqMhz = freq, ip = ip, bssid = bssid)
            }
        }
        ConahLog.d(context, "[DUAL_AP] GET_SOFTAP -> ${parts?.joinToString(" | ") ?: "timeout"}")
        return null
    }

    private fun sendCommand(
        context: Context,
        cmd: String,
        args: List<String>,
        timeoutMs: Long
    ): List<String>? = synchronized(ipcLock) {
        val reqId = System.nanoTime().toString()
        val reqFile = File(context.filesDir, "sta_req")
        val resFile = File(context.filesDir, "sta_res")
        runCatching { resFile.delete() }

        val line = buildString {
            append(cmd).append('\t').append(reqId)
            for (a in args) append('\t').append(a)
            append('\n')
        }
        val wrote = runCatching {
            val tmp = File(context.filesDir, "sta_req.tmp")
            tmp.writeText(line, Charsets.UTF_8)
            tmp.renameTo(reqFile)
        }.getOrDefault(false)
        if (!wrote) return@synchronized null

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (resFile.exists()) {
                val txt = runCatching { resFile.readText(Charsets.UTF_8).trim() }.getOrNull()
                if (!txt.isNullOrEmpty() && txt.contains(reqId)) {
                    runCatching { resFile.delete() }
                    return@synchronized txt.split('\t')
                }
            }
            SystemClock.sleep(80)
        }
        return@synchronized null
    }
}
