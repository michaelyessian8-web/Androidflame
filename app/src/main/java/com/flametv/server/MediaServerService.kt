package com.flametv.server

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Foreground service hosting the built-in media server. Serves the canonical
 * library folder (/storage/emulated/0/FlameTV) on [PORT] and advertises it via
 * mDNS (_flametv._tcp.) so FlameTV on TVs/other devices discovers it with zero
 * setup. Only advertises when the folder actually contains videos, so a TV
 * running the same APK never advertises its own empty folder.
 */
class MediaServerService : Service() {

    private var server: EmbeddedHttpServer? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channelId = "flametv_media_server"
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(channelId, "FlameTV media server", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("FlameTV media server")
            .setContentText("Serving this device's FlameTV folder on your Wi-Fi")
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notification)
        }

        val root = pickRoot()
        server = EmbeddedHttpServer(root, PORT, pickLanAddress()).also { it.start() }
        if (hasVideos(root)) {
            advertise()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        server?.stop()
        server = null
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (e: Exception) {
            // already unregistered
        }
        registrationListener = null
        super.onDestroy()
    }

    private fun advertise() {
        try {
            val manager = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = manager
            val info = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                port = PORT
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onServiceRegistered(info: NsdServiceInfo?) {}
                override fun onServiceUnregistered(info: NsdServiceInfo?) {}
            }
            registrationListener = listener
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            // mDNS is a convenience; the server still works by direct URL.
        }
    }

    companion object {
        const val PORT = 8100
        const val SERVICE_TYPE = "_flametv._tcp."
        const val SERVICE_NAME = "FlameTV"

        /**
         * The device's Wi-Fi/LAN IPv4 address (preferred), loopback as
         * fallback. Binding only here keeps the library off every other
         * interface (e.g. mobile data / hotspot WAN side) - the home LAN
         * is the only place it is ever reachable, never the internet.
         */
        fun pickLanAddress(): InetAddress {
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                val preferred = ifaces.firstOrNull { it.name.startsWith("wlan") }
                    ?: ifaces.firstOrNull()
                val addr = preferred?.inetAddresses?.toList()?.firstOrNull {
                    it is Inet4Address && !it.isLoopbackAddress
                }
                if (addr != null) return addr
            } catch (e: Exception) {
                // fall through to loopback
            }
            return InetAddress.getLoopbackAddress()
        }

        fun pickRoot(): File {
            val flame = File("/storage/emulated/0/FlameTV")
            if (flame.isDirectory) return flame
            val download = File("/storage/emulated/0/Download")
            if (download.isDirectory) return download
            flame.mkdirs()
            return flame
        }

        fun hasVideos(root: File): Boolean {
            return try {
                root.walkTopDown().maxDepth(3).any { f ->
                    f.isFile && f.extension.lowercase() in setOf("mkv", "mp4", "avi", "mov", "webm", "m4v", "m2ts", "ts")
                }
            } catch (e: Exception) {
                false
            }
        }

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, MediaServerService::class.java)
                )
            } catch (e: Exception) {
                // Android 12+ may reject background FGS starts; launching the
                // app always works, boot-start is best-effort.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, MediaServerService::class.java))
            } catch (e: Exception) {
                // nothing to stop
            }
        }
    }
}
