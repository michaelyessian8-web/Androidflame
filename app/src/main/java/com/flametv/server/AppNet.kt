package com.flametv.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.flametv.data.network.PrivateHosts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * Lets the TV actually reach the phone over Wi-Fi Direct - and gives it
 * internet there.
 *
 * Two problems this solves:
 * 1. Routing: when a TV joins the direct group, Android does NOT send
 *    the app's sockets over the p2p interface by default - they follow
 *    the "default network" (home Wi-Fi, or a dead Ethernet that wins on
 *    many TV boxes), so connecting to 192.168.49.1 silently fails even
 *    though the link is up. Binding the process to the p2p network
 *    forces every socket (sync, playback, proxy) onto the direct link.
 * 2. Internet: the p2p network has no gateway, so the TV has no
 *    internet while direct-connected. Internet hosts (TMDB, GitHub,
 *    poster art) are routed through the phone's HTTP proxy
 *    (192.168.49.1:8000 - the library server itself answers CONNECT
 *    tunnels and absolute-URI requests); phone-hosted
 *    traffic (private/loopback hosts, incl. the :8000 library) always
 *    bypasses the proxy and goes direct.
 *
 * TV-side only: on the phone (group owner) nothing is ever bound and
 * the selector returns NO_PROXY, so normal networking is untouched.
 */
object AppNet {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile private var boundNetwork: Network? = null
    private var bindJob: Job? = null

    // Recent routing/binding decisions, shown on the Internet page.
    // Bounded ring; appended from many threads (OkHttp selector calls).
    private val eventsLock = Any()
    private val events = ArrayDeque<String>()
    val eventVersion = MutableStateFlow(0)

    @Volatile private var lastRouteKey: String? = null

    fun recordEvent(message: String) {
        synchronized(eventsLock) {
            events.addLast(message)
            while (events.size > 150) events.removeFirst()
        }
        eventVersion.value++
    }

    fun eventsSnapshot(): List<String> = synchronized(eventsLock) { events.toList() }

    private fun noteRoute(key: String) {
        if (key == lastRouteKey) return
        lastRouteKey = key
        recordEvent("route: $key")
    }

    /**
     * Per-connection routing for every OkHttp client in the app:
     * private/loopback hosts -> direct; internet hosts -> the phone's
     * HTTP proxy (:8000 on the phone) while this device is a direct-link client; anything
     * else -> direct (normal routing).
     */
    val proxySelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            val host = uri.host?.lowercase() ?: return listOf(Proxy.NO_PROXY)
            if (PrivateHosts.isPrivateOrLoopback(host)) return listOf(Proxy.NO_PROXY)
            val st = DirectLink.state.value
            if (st.groupFormed && !st.isGroupOwner) {
                val proxyHost = st.ownerAddress?.takeIf { it.isNotBlank() }
                    ?: FlameServer.DIRECT_HOST
                noteRoute("$host -> proxy $proxyHost:${FlameServer.DIRECT_PROXY_PORT}")
                return listOf(
                    Proxy(
                        Proxy.Type.HTTP,
                        InetSocketAddress(proxyHost, FlameServer.DIRECT_PROXY_PORT)
                    )
                )
            }
            noteRoute("$host -> direct connection")
            return listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, e: java.io.IOException?) {
            // The next connection attempt re-selects; nothing to record.
        }
    }

    /**
     * Called by DirectLink on every direct-link state change. While this
     * device is a Wi-Fi Direct client (TV), binds the whole process to
     * the p2p network so sockets egress via the direct link instead of
     * whatever the system picked as default (a dead Ethernet included).
     * Unbinds as soon as the group drops. Never binds on the phone
     * (group owner), where the p2p network has no internet at all.
     */
    @Synchronized
    fun syncBinding(context: Context) {
        val app = context.applicationContext
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val st = DirectLink.state.value
        val want = st.groupFormed && !st.isGroupOwner
        if (!want) {
            bindJob?.cancel()
            bindJob = null
            if (boundNetwork != null) {
                setProcessNetwork(cm, null)
                boundNetwork = null
                recordEvent("unbound from Wi-Fi Direct network (link down)")
            }
            return
        }
        if (cm == null) return
        // Already bound to a live p2p network? Validity is checked via
        // link properties - Network instances are not reliably equal
        // across ConnectivityManager calls, and a dropped-and-reformed
        // group is a different network than the stale binding.
        boundNetwork?.let { current ->
            val lp = cm.getLinkProperties(current)
            val stillDirect = lp != null && isDirectLink(lp)
            if (!stillDirect) boundNetwork = null
        }
        if (boundNetwork != null || bindJob?.isActive == true) return
        bindJob = scope.launch {
            // The p2p Network can lag the group-formed callback by a
            // long time on some TV firmwares; poll until bound (or the
            // link drops and this job is cancelled). Giving up after a
            // fixed window left every socket on the default network -
            // the wrong network - until the next link flap, which made
            // sync, updates and playback all silently use the dead
            // Ethernet/home-Wi-Fi path instead of the direct link.
            var notVisibleAnnounced = false
            var bindFailAnnounced = false
            while (isActive) {
                val net = findP2pNetwork(cm)
                if (net != null) {
                    if (setProcessNetwork(cm, net)) {
                        boundNetwork = net
                        recordEvent("bound process to Wi-Fi Direct network (sync/playback/proxy egress here)")
                        break
                    }
                    if (!bindFailAnnounced) {
                        bindFailAnnounced = true
                        recordEvent("found Wi-Fi Direct network but the process bind failed - retrying")
                    }
                } else if (!notVisibleAnnounced) {
                    notVisibleAnnounced = true
                    recordEvent("Wi-Fi Direct network not visible yet - keeps retrying while the link is up")
                }
                delay(5_000)
            }
        }
    }

    private fun isDirectLink(lp: android.net.LinkProperties): Boolean =
        lp.interfaceName?.startsWith("p2p") == true ||
            lp.linkAddresses.any {
                (it.address as? Inet4Address)?.hostAddress?.startsWith("192.168.49.") == true
            }

    /** The Wi-Fi Direct network: a Wi-Fi network that is the p2p link. */
    private fun findP2pNetwork(cm: ConnectivityManager): Network? {
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            if (isDirectLink(lp)) return n
        }
        return null
    }

    private fun setProcessNetwork(cm: ConnectivityManager?, network: Network?): Boolean {
        if (cm == null) return false
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                cm.bindProcessToNetwork(network)
            } else {
                // setProcessDefaultNetwork is public API since 21; going
                // through reflection keeps this compiling on every SDK
                // (the direct call is hidden/deprecated on newer ones).
                ConnectivityManager::class.java
                    .getMethod("setProcessDefaultNetwork", Network::class.java)
                    .invoke(cm, network) as Boolean
            }
        } catch (e: Exception) {
            false
        }
    }
}
