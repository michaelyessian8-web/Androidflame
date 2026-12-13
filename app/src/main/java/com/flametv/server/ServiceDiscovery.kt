package com.flametv.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Finds a FlameTV media server on the local Wi-Fi via mDNS (_flametv._tcp.),
 * as advertised by MediaServerService running on another device (e.g. the
 * phone hosting the library). Blocks up to [timeoutMs]; call from a
 * background dispatcher. Returns a base URL like http://192.168.1.20:8100
 * or null when nothing answered in time.
 */
object ServiceDiscovery {

    fun discover(context: Context, timeoutMs: Long = 6000): String? {
        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                latch.countDown()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                try {
                    @Suppress("DEPRECATION")
                    val host = serviceInfo.host?.hostAddress
                    if (!host.isNullOrBlank() && serviceInfo.port > 0) {
                        val h = if (host.contains(':')) "[$host]" else host
                        resultRef.set("http://$h:${serviceInfo.port}")
                    }
                } catch (e: Exception) {
                    // resolved with unusable address; treat as not found
                }
                latch.countDown()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                latch.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                try {
                    @Suppress("DEPRECATION")
                    manager.resolveService(serviceInfo, resolveListener)
                } catch (e: Exception) {
                    latch.countDown()
                }
            }
        }

        try {
            manager.discoverServices(
                MediaServerService.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener
            )
        } catch (e: Exception) {
            return null
        }
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // fall through with whatever we have
        }
        try {
            manager.stopServiceDiscovery(discoveryListener)
        } catch (e: Exception) {
            // ignore
        }
        return resultRef.get()
    }
}
