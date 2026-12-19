package io.conah.mta

import android.content.Context
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 局域网 / 热点 UDP 自动发现器（端口 49317，零第三方依赖）：
 *  - 定期向所有活跃局域网 / 热点网卡广播本机 deviceId / deviceName / syncPort
 *  - 监听同网段其他 ConAH 设备（Windows / AOSP / HyperOS 伴侣）的广播与探测包
 *  - 发现已配对设备 IP/端口变化时立即回调上层自动刷新，解决切换 Wi-Fi/热点后 IP 失效问题
 */
class LanDiscovery(
    private val context: Context,
    private val deviceId: String,
    private val deviceNameProvider: () -> String,
    private val syncPort: Int,
    private val onPeerDiscovered: (DiscoveredPeer) -> Unit
) {
    companion object {
        const val UDP_PORT = 49317
        const val PROTO = "conah-clip-v1"
        private const val PEER_TTL_MS = 90_000L
        private const val BEACON_INTERVAL_SEC = 15L
    }

    data class DiscoveredPeer(
        val id: String,
        val name: String,
        val type: String,
        val host: String,
        val port: Int,
        val lastSeen: Long
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("type", type)
            .put("host", host)
            .put("port", port)
            .put("lastSeen", lastSeen)
    }

    private val peers = ConcurrentHashMap<String, DiscoveredPeer>()
    private var socket: DatagramSocket? = null
    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var running = false

    private fun log(msg: String) = ConahLog.d(context, "[LAN] $msg")

    fun start() {
        if (running) return
        try {
            val s = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 3000
                bind(InetSocketAddress(UDP_PORT))
            }
            socket = s
            running = true

            val exec = Executors.newScheduledThreadPool(2) { r ->
                Thread(r, "conah-lan-disc").apply { isDaemon = true }
            }
            scheduler = exec
            exec.execute { listenLoop(s) }
            exec.scheduleWithFixedDelay(
                { broadcastPacket("hello") },
                1,
                BEACON_INTERVAL_SEC,
                TimeUnit.SECONDS
            )
            log("UDP 局域网发现已启动 :$UDP_PORT")
        } catch (t: Throwable) {
            log("UDP 局域网发现启动失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
        peers.clear()
    }

    fun triggerProbe() {
        val exec = scheduler ?: return
        runCatching { exec.execute { broadcastPacket("probe") } }
    }

    fun snapshot(): List<DiscoveredPeer> {
        val now = System.currentTimeMillis()
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.lastSeen > PEER_TTL_MS) it.remove()
        }
        return peers.values.sortedByDescending { it.lastSeen }
    }

    private fun buildPayload(op: String): ByteArray = JSONObject()
        .put("proto", PROTO)
        .put("op", op)
        .put("deviceId", deviceId)
        .put("deviceName", deviceNameProvider())
        .put("type", "android")
        .put("port", syncPort)
        .toString()
        .toByteArray(Charsets.UTF_8)

    private fun broadcastPacket(op: String) {
        val s = socket ?: return
        if (!running || s.isClosed) return
        val bytes = buildPayload(op)
        val targets = LinkedHashSet<InetAddress>()
        runCatching {
            val nics = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (nic in nics) {
                if (!nic.isUp || nic.isLoopback) continue
                val n = nic.name.lowercase()
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) {
                    continue
                }
                for (ia in nic.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) targets.add(bcast)
                }
            }
        }
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }

        for (addr in targets) {
            runCatching {
                val pkt = DatagramPacket(bytes, bytes.size, addr, UDP_PORT)
                s.send(pkt)
            }
        }
    }

    private fun listenLoop(s: DatagramSocket) {
        val buf = ByteArray(2048)
        while (running && !s.isClosed) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                val remoteIp = pkt.address?.hostAddress ?: continue
                if (remoteIp == "127.0.0.1" || remoteIp == "0.0.0.0") continue
                val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
                if (o.optString("proto") != PROTO) continue
                val peerId = o.optString("deviceId", "").trim()
                if (peerId.isEmpty() || peerId == deviceId) continue
                val peerName = o.optString("deviceName", peerId).trim().ifEmpty { peerId }
                val peerType = o.optString("type", "android").trim().ifEmpty { "android" }
                val peerPort = o.optInt("port", ClipSyncServer.DEFAULT_PORT)
                val op = o.optString("op", "hello")

                val peer = DiscoveredPeer(
                    id = peerId,
                    name = peerName,
                    type = peerType,
                    host = remoteIp,
                    port = peerPort,
                    lastSeen = System.currentTimeMillis()
                )
                peers[peerId] = peer
                runCatching { onPeerDiscovered(peer) }

                if (op == "probe") {
                    // 单播立即回应，确保对方秒速发现我们
                    runCatching {
                        val reply = buildPayload("hello")
                        s.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                // 正常超时，继续循环
            } catch (_: Throwable) {
                if (!running) break
            }
        }
    }
}
