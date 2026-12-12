package com.offgrid.mesh.net

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import androidx.core.content.ContextCompat
import com.offgrid.mesh.crypto.DeviceIdentity
import com.offgrid.mesh.crypto.WireReader
import com.offgrid.mesh.crypto.WireWriter
import com.offgrid.mesh.crypto.toHex
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

enum class Medium { LAN, WIFI_DIRECT, BLE }

class Discovered(
    val key: String,
    val medium: Medium,
    val name: String,
    val idHex: String?,        // كامل لـ LAN، بادئة 16 خانة لـ BLE، null لـ Wi-Fi Direct
    val host: String? = null,
    val port: Int = 0,
    val address: String? = null, // MAC لـ BLE / Wi-Fi Direct
    val rssi: Int? = null,
    val seenAt: Long = System.currentTimeMillis(),
)

interface DiscoveryListener {
    fun onFound(d: Discovered)
    /** تشكّلت مجموعة Wi-Fi Direct ونحن عميل: اتصل بالمالك. */
    fun onGroupOwnerReady(host: String)
    fun onBleLink(link: Link, initiator: Boolean)
}

/**
 * محرك الاكتشاف الموحّد:
 *  1) بث UDP (بيكون كل 3 ثوانٍ على كل واجهة شبكة بما فيها نقطة الاتصال Hotspot)
 *  2) NSD / mDNS على الشبكة المحلية
 *  3) Wi-Fi Direct (اكتشاف الأقران + الربط)
 *  4) BLE (إعلان + مسح + GATT) عبر BleTransport
 * كل نظام فرعي معزول بـ try/catch حتى لا يُسقط غياب إذن واحد بقية الأنظمة.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class NetworkDiscoveryEngine(
    private val context: Context,
    private val me: DeviceIdentity,
    private val tcpPort: Int,
    private val listener: DiscoveryListener,
) {
    @Volatile private var running = false
    private var udpSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var regListener: NsdManager.RegistrationListener? = null
    private var nsdDiscovery: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile private var resolving = false

    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null

    val ble = BleTransport(context, me, { l, init -> listener.onBleLink(l, init) }) { addr, prefix, rssi ->
        listener.onFound(Discovered("ble:$addr", Medium.BLE, "BLE ${prefix.take(8)}", prefix, address = addr, rssi = rssi))
    }

    fun start() {
        if (running) return
        running = true
        safe { startUdp() }
        safe { startNsd() }
        safe { startWifiDirect() }
        safe { ble.start() }
    }

    fun stop() {
        running = false
        safe { udpSocket?.close() }
        safe { regListener?.let { nsd.unregisterService(it) } }
        safe { nsdDiscovery?.let { nsd.stopServiceDiscovery(it) } }
        safe { p2pReceiver?.let { context.unregisterReceiver(it) } }
        safe { multicastLock?.takeIf { it.isHeld }?.release() }
        safe { ble.stop() }
        regListener = null; nsdDiscovery = null; p2pReceiver = null; udpSocket = null
    }

    /** إعادة مسح يدوي (زر البحث). */
    fun rescan() {
        safe { p2p?.discoverPeers(channel, null) }
        safe { ble.start() }
    }

    private inline fun safe(block: () -> Unit) = try { block() } catch (_: Exception) {}

    // ------------------------------------------------------------------ UDP
    private fun beacon(): ByteArray =
        WireWriter().raw("OGMB".toByteArray()).raw(me.id).i32(tcpPort).str(me.name).toByteArray()

    private fun startUdp() {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("ogm-mc").apply { setReferenceCounted(false); acquire() }
        val sock = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(java.net.InetSocketAddress(UDP_PORT)) }
        udpSocket = sock

        thread(name = "udp-rx", isDaemon = true) {
            val buf = ByteArray(512)
            while (running && !sock.isClosed) {
                try {
                    val p = DatagramPacket(buf, buf.size); sock.receive(p)
                    val r = WireReader(p.data.copyOf(p.length))
                    if (!r.raw(4).contentEquals("OGMB".toByteArray())) continue
                    val id = r.raw(32); val port = r.i32(); val name = r.str()
                    if (id.contentEquals(me.id) || port !in 1..65535) continue
                    val host = p.address.hostAddress ?: continue
                    listener.onFound(Discovered("lan:${id.toHex()}", Medium.LAN, name, id.toHex(), host, port))
                } catch (_: Exception) {}
            }
        }
        thread(name = "udp-tx", isDaemon = true) {
            while (running && !sock.isClosed) {
                try {
                    val data = beacon()
                    for (addr in broadcastAddresses()) {
                        try { sock.send(DatagramPacket(data, data.size, addr, UDP_PORT)) } catch (_: Exception) {}
                    }
                } catch (_: Exception) {}
                Thread.sleep(3_000)
            }
        }
    }

    /** عناوين البث لكل واجهة IPv4 (واي فاي، نقطة اتصال ap0/swlan0، Wi-Fi Direct p2p). */
    private fun broadcastAddresses(): List<InetAddress> {
        val out = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
            if (!ni.isUp || ni.isLoopback) continue
            ni.interfaceAddresses.mapNotNullTo(out) { it.broadcast }
        }
        return out.distinct()
    }

    // ------------------------------------------------------------------ NSD
    private fun startNsd() {
        val info = NsdServiceInfo().apply {
            serviceName = "OGM-" + me.idHex.take(12)
            serviceType = NSD_TYPE
            port = tcpPort
            setAttribute("id", me.idHex)
            setAttribute("n", me.name)
        }
        regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, c: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, c: Int) {}
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)

        nsdDiscovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onStartDiscoveryFailed(t: String, c: Int) {}
            override fun onStopDiscoveryFailed(t: String, c: Int) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                if (i.serviceName.startsWith("OGM-" + me.idHex.take(12))) return
                resolveQueue.add(i); pumpResolve()
            }
        }
        nsd.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, nsdDiscovery)
    }

    @Synchronized private fun pumpResolve() {
        if (resolving) return
        val next = resolveQueue.poll() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, c: Int) { resolving = false; pumpResolve() }
            override fun onServiceResolved(i: NsdServiceInfo) {
                resolving = false
                try {
                    val id = i.attributes["id"]?.toString(Charsets.UTF_8)
                    val name = i.attributes["n"]?.toString(Charsets.UTF_8) ?: i.serviceName
                    val host = i.host?.hostAddress
                    if (id != null && id != me.idHex && host != null)
                        listener.onFound(Discovered("lan:$id", Medium.LAN, name, id, host, i.port))
                } catch (_: Exception) {}
                pumpResolve()
            }
        })
    }

    // ------------------------------------------------------------------ Wi-Fi Direct
    private fun startWifiDirect() {
        val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
        val ch = mgr.initialize(context, context.mainLooper, null)
        p2p = mgr; channel = ch

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try {
                    when (i.action) {
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> mgr.requestPeers(ch) { list ->
                            list.deviceList.forEach { d ->
                                listener.onFound(Discovered("p2p:${d.deviceAddress}", Medium.WIFI_DIRECT,
                                    d.deviceName.ifBlank { d.deviceAddress }, null, address = d.deviceAddress))
                            }
                        }
                        WifiP2pManager.WIFI_P2P_CONNECTION_STATE_CHANGE_ACTION -> mgr.requestConnectionInfo(ch) { info ->
                            if (info.groupFormed && !info.isGroupOwner)
                                info.groupOwnerAddress?.hostAddress?.let { listener.onGroupOwnerReady(it) }
                        }
                    }
                } catch (_: SecurityException) {}
            }
        }
        p2pReceiver = receiver
        val f = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_STATE_CHANGE_ACTION)
        }
        ContextCompat.registerReceiver(context, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        mgr.discoverPeers(ch, null)
    }

    fun connectWifiDirect(deviceAddress: String) {
        safe {
            val cfg = WifiP2pConfig().apply { this.deviceAddress = deviceAddress }
            p2p?.connect(channel, cfg, null)
        }
    }

    fun connectBle(address: String) = ble.connect(address)

    companion object {
        const val UDP_PORT = 48720
        const val TCP_PORT = 48721
        const val NSD_TYPE = "_ogmesh._tcp."
    }
}
