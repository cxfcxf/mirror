package com.cxfcxf.mirror.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.util.Log
import java.net.Inet4Address
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Advertises the AirPlay services with our own mDNS responder, and keeps repeating the announcement.
 *
 * Normally senders multicast a query and we answer it. On some Wi-Fi setups multicast stops reaching
 * the TV while sending still works (seen on a Shield: the kernel counted no inbound multicast at
 * all), so queries never arrive and the receiver vanishes from senders once their cached records
 * expire. Repeating the announcement keeps it visible without having to hear the query.
 */
class MdnsAdvertiser(private val ctx: Context) {

    private data class Service(val type: String, val name: String, val port: Int, val txt: Map<String, String>)

    private val connectivity = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // touched only on the executor
    private val addresses = LinkedHashMap<Network, Pair<String, InetAddress>>()
    private var services = emptyList<Service>()
    private var jmdns: JmDNS? = null
    private var boundAddress: InetAddress? = null
    private var registered = emptyList<ServiceInfo>()
    private var announcer: ScheduledFuture<*>? = null
    private var announceFailed = false

    fun acquireMulticastLock() {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("airplay_mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    fun start(
        port: Int,
        raopName: String, raopTxt: Map<String, String>,
        airplayName: String, airplayTxt: Map<String, String>,
    ) {
        executor.execute {
            services = listOf(
                Service("_airplay._tcp.local.", airplayName, port, airplayTxt),
                Service("_raop._tcp.local.", raopName, port, raopTxt),
            )
        }
        // follow Wi-Fi/Ethernet changes: the responder is bound to one local address
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                val address = link.linkAddresses.map { it.address }
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                val iface = link.interfaceName.orEmpty()
                executor.execute {
                    if (address != null) addresses[network] = iface to address else addresses.remove(network)
                    rebind()
                }
            }

            override fun onLost(network: Network) {
                executor.execute {
                    addresses.remove(network)
                    rebind()
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        connectivity.registerNetworkCallback(request, callback)
        networkCallback = callback
    }

    private fun rebind() {
        // one network only: advertising the same name twice on one LAN would conflict with itself
        val target = (addresses.values.firstOrNull { it.first.startsWith("eth") }
            ?: addresses.values.firstOrNull())?.second
        if (target == boundAddress && (jmdns != null || target == null)) return
        closeResponder()
        if (target == null || services.isEmpty()) return
        try {
            val responder = JmDNS.create(target, HOST_NAME)
            jmdns = responder
            boundAddress = target
            registered = services.map {
                ServiceInfo.create(it.type, it.name, it.port, 0, 0, it.txt)
                    .also { info -> responder.registerService(info) }
            }
            announcer = executor.scheduleWithFixedDelay(
                ::announce, ANNOUNCE_INTERVAL_S, ANNOUNCE_INTERVAL_S, TimeUnit.SECONDS)
            Log.i(TAG, "Advertising on ${target.hostAddress}")
        } catch (e: Exception) {
            Log.e(TAG, "mDNS advertising failed", e)
            closeResponder()
        }
    }

    private fun announce() {
        val address = boundAddress ?: return
        val host = jmdns?.hostName ?: return
        try {
            // Receivers ignore mDNS responses that don't come from port 5353. The socket is short
            // lived so that it doesn't take unicast queries away from the responder.
            MulticastSocket(MDNS_PORT).use { socket ->
                socket.networkInterface = NetworkInterface.getByInetAddress(address)
                socket.timeToLive = 255
                registered.forEach {
                    val packet = MdnsAnnouncement.encode(
                        it.name, it.type, host, it.port, it.textBytes, address.address, RECORD_TTL_S)
                    socket.send(DatagramPacket(packet, packet.size, MDNS_GROUP, MDNS_PORT))
                }
            }
            announceFailed = false
        } catch (e: Exception) {
            // an exception would cancel the schedule; log only the first of a run of failures
            if (!announceFailed) Log.w(TAG, "mDNS announcement failed", e)
            announceFailed = true
        }
    }

    private fun closeResponder() {
        announcer?.cancel(false)
        announcer = null
        registered = emptyList()
        // close() also sends goodbyes for the registered services
        try { jmdns?.close() } catch (e: Exception) { Log.w(TAG, "mDNS close failed", e) }
        jmdns = null
        boundAddress = null
    }

    fun release() {
        networkCallback?.let {
            try { connectivity.unregisterNetworkCallback(it) } catch (_: IllegalArgumentException) {}
        }
        networkCallback = null
        val lock = multicastLock
        multicastLock = null
        executor.execute {
            services = emptyList()
            addresses.clear()
            closeResponder()
            lock?.release()
        }
    }

    companion object {
        private const val TAG = "MdnsAdvertiser"
        private const val HOST_NAME = "mirror-airplay"
        private const val MDNS_PORT = 5353
        private val MDNS_GROUP = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))
        // short, because Wi-Fi multicast is lossy and a sender that misses a few gives up connecting
        private const val ANNOUNCE_INTERVAL_S = 2L
        private const val RECORD_TTL_S = 120

        // JmDNS blocks on the network. Shared so that a restarted server only advertises once the
        // previous one has withdrawn its records, otherwise it would be renamed "Mirror (2)".
        private val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mdns").apply { isDaemon = true }
        }
    }
}
