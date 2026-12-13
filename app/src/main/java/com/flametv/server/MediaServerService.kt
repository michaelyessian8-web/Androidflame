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
        server = EmbeddedHttpServer(
            root, PORT, pickBindAddresses(),
            credentialsProvider = { ServerAuth.credentials(applicationContext) }
        ).also { it.start() }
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
                // Zero-setup pairing: FlameTV clients on this Wi-Fi read
                // the auto-token from TXT and use it as their server
                // password automatically. Never advertised when the user
                // set an explicit password (then no secret leaves the
                // device and clients must enter it manually).
                if (ServerAuth.usesAutoToken(applicationContext)) {
                    setAttribute(ServerAuth.TXT_TOKEN_KEY, ServerAuth.autoToken(applicationContext))
                }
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
         * Addresses to bind: loopback (this device's own installs) plus
         * the Wi-Fi/LAN IPv4 address when it is a private (RFC1918,
         * site-local) address. Never 0.0.0.0 and never a public/mobile
         * address - the library must be reachable from the home LAN
         * only, never from the internet or other networks.
         */
        fun pickBindAddresses(): List<InetAddress> {
            val result = mutableListOf(InetAddress.getLoopbackAddress())
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                // Prefer wlan*, then any other interface, but only ever
                // accept site-local (private) IPv4 addresses.
                val ordered = ifaces.filter { it.name.startsWith("wlan") } + ifaces
                for (iface in ordered) {
                    val addr = iface.inetAddresses.toList().firstOrNull {
                        it is Inet4Address && it.isSiteLocalAddress
                    }
                    if (addr != null) {
                        result.add(addr)
                        break
                    }
                }
            } catch (e: Exception) {
                // loopback only
            }
            return result.distinct()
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
