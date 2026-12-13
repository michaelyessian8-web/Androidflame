package com.flametv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flametv.server.MediaServerService

/**
 * Best-effort auto-start of the built-in media server after reboot, so the
 * phone keeps serving its library to TVs without the app being opened.
 * Android 12+ may reject the background foreground-service start; that is
 * caught in MediaServerService.start and simply means the server starts
 * next time the app is opened.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            MediaServerService.start(context)
        }
    }
}
