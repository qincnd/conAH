package io.conah.mta

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 连接到发送端（HyperOS / Windows / 其他 MTA 设备）的传输网络：
 *  0) 若 P2pInfo 携带直连 host（例如同热点/同局域网的 Windows 端），直接返回该 IP，不切 Wi-Fi；
 *  1) 优先用标准 WifiP2pManager.connect() 加入 p2p0 群组（热点关闭时约 400ms 完成）；
 *  2) 若 p2p0 不可用（例如本机开启了个人热点 SoftAP 导致 WifiP2pService 处于 P2pDisabledState / BUSY）：
 *     在不关闭热点（wlan2）的前提下，自动降级通过 STA 接口（wlan0）加入发送端的 DIRECT-xxxx WPA2 热点：
 *       2a) 若模块 root 助手在线（files/sta_req → files/sta_res），静默执行 `cmd wifi connect-network`（无弹窗）；
 *       2b) 否则回退到系统标准 `WifiNetworkSpecifier`（ConnectivityManager.requestNetwork）；
 *     拿到 wlan0 的 Network 对象与网关 IP（通常为 192.168.49.1），后续 Socket 通过 network.bindSocket()
 *     精确走 wlan0，不影响蜂窝网络与个人热点（wlan2）对外部设备的网络共享。
 */
class P2pConnector(private val context: Context) {

    enum class Mode { DIRECT_LAN, P2P, STA_ROOT, STA_SPECIFIER }

    data class Connection(
        val host: String,
        val network: Network?,
        val mode: Mode
    )

    private val p2pManager: WifiP2pManager? = context.getSystemService(WifiP2pManager::class.java)
    private val connManager: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private val wifiManager: WifiManager? = context.getSystemService(WifiManager::class.java)

    private var p2pChannel: WifiP2pManager.Channel? = null
    private var staCallback: ConnectivityManager.NetworkCallback? = null
    private var staRootSsid: String? = null
    private var activeMode: Mode? = null

    private fun log(msg: String) = ConahLog.d(context, "[P2P] $msg")

    fun join(info: P2pInfo, timeoutMs: Long = MtaProtocol.P2P_TIMEOUT_MS): Connection? {
        // 0) 同局域网 / 同热点直连（用于 Windows 端或同网段互联）
        val directHost = info.host?.trim()
        if (!directHost.isNullOrEmpty()) {
            log("使用直连地址: $directHost (不切换 Wi-Fi/P2P)")
            activeMode = Mode.DIRECT_LAN
            return Connection(host = directHost, network = null, mode = Mode.DIRECT_LAN)
        }

        val ssid = info.ssid
        val psk = info.psk
        if (ssid.isNullOrBlank() || psk.isNullOrBlank()) {
            log("ssid/psk 为空，无法连接")
            return null
        }

        // 1) 标准 Wi-Fi Direct (p2p0)
        val p2pResult = joinViaWifiP2p(ssid, psk, info.freq, timeoutMs)
        if (p2pResult != null) {
            activeMode = Mode.P2P
            return p2pResult
        }

        // 2) p2p0 不可用（常见于本机开启个人热点 SoftAP）→ 降级走 wlan0 STA 并发加入
        log("尝试在不关闭热点的情况下通过 wlan0 (STA) 加入 $ssid …")
        val staRoot = joinViaStaRootHelper(ssid, psk, timeoutMs)
        if (staRoot != null) {
            activeMode = Mode.STA_ROOT
            return staRoot
        }

        val staSpec = joinViaWifiNetworkSpecifier(ssid, psk, timeoutMs)
        if (staSpec != null) {
            activeMode = Mode.STA_SPECIFIER
            return staSpec
        }

        return null
    }

    // ---------------- 1) 标准 WifiP2pManager (p2p0) ----------------

    private fun joinViaWifiP2p(ssid: String, psk: String, freq: Int, timeoutMs: Long): Connection? {
        val mgr = p2pManager ?: run { log("WifiP2pManager 不可用"); return null }
        val ch = mgr.initialize(context, Looper.getMainLooper(), null)
            ?: run { log("WifiP2pManager.initialize 失败"); return null }
        p2pChannel = ch

        val config = try {
            val builder = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(psk)
            if (freq > 0) {
                builder.setGroupOperatingFrequency(freq)
            }
            builder.build().apply {
                groupOwnerIntent = 0 // 尽量作为 client 加入现有群组
            }
        } catch (t: Throwable) {
            log("构造 WifiP2pConfig 失败: ${t.javaClass.simpleName}: ${t.message}")
            return null
        }

        val latch = CountDownLatch(1)
        val failReason = AtomicReference<Int?>(null)
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = latch.countDown()
            override fun onFailure(reason: Int) {
                failReason.set(reason)
                latch.countDown()
            }
        })

        if (!latch.await(12, TimeUnit.SECONDS)) {
            log("connect() 回调超时")
            return null
        }
        failReason.get()?.let {
            log("connect() 失败 reason=$it " + reasonText(it))
            return null
        }

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val info = requestConnectionInfo(mgr, ch)
            if (info != null && info.groupFormed) {
                val addr = info.groupOwnerAddress?.hostAddress
                if (!addr.isNullOrEmpty()) {
                    log("群组已形成: GO=$addr isGroupOwner=${info.isGroupOwner}")
                    return Connection(host = addr, network = null, mode = Mode.P2P)
                }
            }
            try {
                Thread.sleep(400)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        log("等待 P2P 连接超时 (${timeoutMs}ms)")
        return null
    }

    private fun requestConnectionInfo(mgr: WifiP2pManager, ch: WifiP2pManager.Channel): WifiP2pInfo? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<WifiP2pInfo?>(null)
        val ok = try {
            mgr.requestConnectionInfo(ch, WifiP2pManager.ConnectionInfoListener { info ->
                ref.set(info)
                latch.countDown()
            })
            true
        } catch (t: Throwable) {
            log("requestConnectionInfo 异常: ${t.message}")
            false
        }
        if (!ok) return null
        latch.await(3, TimeUnit.SECONDS)
        return ref.get()
    }

    // ---------------- 2a) 模块 Root 助手 STA 加入 (wlan0，无弹窗，不关热点) ----------------

    private fun joinViaStaRootHelper(ssid: String, psk: String, timeoutMs: Long): Connection? {
        val cm = connManager ?: return null
        val reqId = System.currentTimeMillis().toString()
        val reqFile = File(context.filesDir, "sta_req")
        val resFile = File(context.filesDir, "sta_res")
        runCatching { resFile.delete() }

        // 注册回调监听 TRANSPORT_WIFI（不要求 NET_CAPABILITY_INTERNET，因为 DIRECT-xxxx 无外网）
        val netLatch = CountDownLatch(1)
        val netRef = AtomicReference<Pair<Network, String>?>(null)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                checkWifiNetwork(cm, network, ssid)?.let { gw ->
                    if (netRef.compareAndSet(null, network to gw)) netLatch.countDown()
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                checkWifiNetwork(cm, network, ssid, linkProperties)?.let { gw ->
                    if (netRef.compareAndSet(null, network to gw)) netLatch.countDown()
                }
            }
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, cb) }
        staCallback = cb

        // 下发给模块 root 助手：CONNECT\t<reqId>\t<ssid>\t<psk>
        val wrote = runCatching {
            val tmp = File(context.filesDir, "sta_req.tmp")
            tmp.writeText("CONNECT\t$reqId\t$ssid\t$psk\n", Charsets.UTF_8)
            tmp.renameTo(reqFile)
        }.getOrDefault(false)
        if (!wrote) {
            log("写入 sta_req 失败")
            unregisterStaCallback()
            return null
        }

        // 等待模块 root 助手响应（最多 2.5s；若模块未运行则快速回退到 WifiNetworkSpecifier）
        var helperAck: String? = null
        val ackDeadline = SystemClock.elapsedRealtime() + 2500L
        while (SystemClock.elapsedRealtime() < ackDeadline) {
            if (resFile.exists()) {
                val txt = runCatching { resFile.readText(Charsets.UTF_8).trim() }.getOrNull()
                if (txt != null && txt.contains(reqId)) {
                    helperAck = txt
                    break
                }
            }
            Thread.sleep(100)
        }
        if (helperAck == null) {
            log("未检测到模块 root STA 助手响应（跳过静默 STA 模式）")
            runCatching { reqFile.delete() }
            unregisterStaCallback()
            return null
        }
        log("root STA 助手响应: $helperAck")
        if (!helperAck.startsWith("OK")) {
            unregisterStaCallback()
            return null
        }
        staRootSsid = ssid

        // 等待 wlan0 连上并分配 IP / 网关
        val waitMs = minOf(timeoutMs, 20_000L)
        val deadline = SystemClock.elapsedRealtime() + waitMs
        while (SystemClock.elapsedRealtime() < deadline) {
            netRef.get()?.let { (net, gw) ->
                log("STA(root) 已连入 $ssid: gateway=$gw")
                return Connection(host = gw, network = net, mode = Mode.STA_ROOT)
            }
            // 兜底轮询当前活跃的 Wi-Fi Network
            findActiveWifiNetwork(cm, ssid)?.let { (net, gw) ->
                log("STA(root) 已连入 $ssid (轮询命中): gateway=$gw")
                return Connection(host = gw, network = net, mode = Mode.STA_ROOT)
            }
            netLatch.await(400, TimeUnit.MILLISECONDS)
        }
        log("等待 wlan0 加入 $ssid 超时")
        disconnectStaRoot()
        unregisterStaCallback()
        return null
    }

    // ---------------- 2b) 系统 WifiNetworkSpecifier 回退 (无 root 时可用，不关热点) ----------------

    private fun joinViaWifiNetworkSpecifier(ssid: String, psk: String, timeoutMs: Long): Connection? {
        val cm = connManager ?: return null
        log("尝试使用 WifiNetworkSpecifier 加入 $ssid …")
        val spec = try {
            WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(psk)
                .build()
        } catch (t: Throwable) {
            log("构造 WifiNetworkSpecifier 失败: ${t.message}")
            return null
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()

        val latch = CountDownLatch(1)
        val result = AtomicReference<Pair<Network, String>?>(null)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val gw = extractGateway(cm.getLinkProperties(network))
                if (gw != null && result.compareAndSet(null, network to gw)) {
                    latch.countDown()
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val gw = extractGateway(linkProperties)
                if (gw != null && result.compareAndSet(null, network to gw)) {
                    latch.countDown()
                }
            }

            override fun onUnavailable() {
                log("WifiNetworkSpecifier.onUnavailable")
                latch.countDown()
            }
        }
        staCallback = cb
        try {
            cm.requestNetwork(req, cb, minOf(timeoutMs, 25_000L).toInt())
        } catch (t: Throwable) {
            log("requestNetwork 异常: ${t.message}")
            unregisterStaCallback()
            return null
        }

        latch.await(minOf(timeoutMs, 26_000L), TimeUnit.MILLISECONDS)
        val pair = result.get()
        if (pair == null) {
            log("WifiNetworkSpecifier 加入 $ssid 失败或超时")
            unregisterStaCallback()
            return null
        }
        log("STA(Specifier) 已连入 $ssid: gateway=${pair.second}")
        return Connection(host = pair.second, network = pair.first, mode = Mode.STA_SPECIFIER)
    }

    @Suppress("DEPRECATION")
    private fun checkWifiNetwork(
        cm: ConnectivityManager,
        network: Network,
        targetSsid: String,
        lpOverride: LinkProperties? = null
    ): String? {
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val lp = lpOverride ?: cm.getLinkProperties(network) ?: return null
        val gw = extractGateway(lp) ?: return null

        // 若 WifiManager 能读到当前 SSID，确认匹配目标 SSID（避免误命中旧路由器 Wi-Fi）
        val curSsid = runCatching { wifiManager?.connectionInfo?.ssid?.trim('"') }.getOrNull()
        if (!curSsid.isNullOrEmpty() && curSsid != "<unknown ssid>" && curSsid != targetSsid) {
            return null
        }
        // 对于 MTA DIRECT-xxxx，GO 网关通常为 192.168.49.1；若拿到有效 IPv4 网关即可用
        return gw
    }

    private fun findActiveWifiNetwork(cm: ConnectivityManager, targetSsid: String): Pair<Network, String>? {
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks ?: return null
        for (net in nets) {
            val gw = checkWifiNetwork(cm, net, targetSsid)
            if (gw != null) return net to gw
        }
        return null
    }

    private fun extractGateway(lp: LinkProperties?): String? {
        lp ?: return null
        // 1) DHCP Server 地址（API 30+，最直接对应 Wi-Fi Direct GO 192.168.49.1）
        lp.dhcpServerAddress?.hostAddress?.takeIf { it.isNotBlank() }?.let { return it }
        // 2) 默认路由网关（IPv4）
        for (r in lp.routes) {
            val gw = r.gateway
            if (gw is Inet4Address && !gw.isAnyLocalAddress) {
                return gw.hostAddress
            }
        }
        // 3) 若接口本身已有 192.168.49.x 地址，GO 默认为 192.168.49.1
        for (la in lp.linkAddresses) {
            val ip = la.address.hostAddress ?: continue
            if (ip.startsWith("192.168.49.")) return "192.168.49.1"
        }
        return null
    }

    // ---------------- 断开清理 ----------------

    fun disconnect() {
        when (activeMode) {
            Mode.P2P -> disconnectP2p()
            Mode.STA_ROOT -> {
                disconnectStaRoot()
                unregisterStaCallback()
            }
            Mode.STA_SPECIFIER -> unregisterStaCallback()
            Mode.DIRECT_LAN, null -> {}
        }
        activeMode = null
    }

    private fun disconnectP2p() {
        val mgr = p2pManager ?: return
        val ch = p2pChannel ?: return
        p2pChannel = null
        runCatching {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    log("群组已断开 (removeGroup)")
                }

                override fun onFailure(reason: Int) {
                    log("removeGroup 失败 reason=$reason " + reasonText(reason))
                }
            })
        }
    }

    private fun disconnectStaRoot() {
        val ssid = staRootSsid ?: return
        staRootSsid = null
        runCatching {
            val reqId = System.currentTimeMillis().toString()
            val tmp = File(context.filesDir, "sta_req.tmp")
            val reqFile = File(context.filesDir, "sta_req")
            tmp.writeText("DISCONNECT\t$reqId\t$ssid\n", Charsets.UTF_8)
            tmp.renameTo(reqFile)
            log("已请求 root 助手断开并清理临时 STA 网络: $ssid")
        }
    }

    private fun unregisterStaCallback() {
        val cb = staCallback ?: return
        staCallback = null
        runCatching { connManager?.unregisterNetworkCallback(cb) }
    }

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "(P2P_UNSUPPORTED)"
        WifiP2pManager.BUSY -> "(BUSY)"
        WifiP2pManager.ERROR -> "(ERROR)"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "(NO_SERVICE_REQUESTS)"
        else -> ""
    }
}
