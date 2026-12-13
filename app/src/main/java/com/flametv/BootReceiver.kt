package com.flametv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flametv.data.repository.PreferencesRepository
import com.flametv.server.MediaServerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Best-effort auto-start of the built-in media server after reboot, so the
 * phone keeps serving its library to TVs without the app being opened.
 * Android 12+ may reject the background foreground-service start; that is
 * caught in MediaServerService.start and simply means the server starts
 * next time the app is opened. A Stop chosen in Server Setup is respected.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (PreferencesRepository(context).hostServerEnabled.first()) {
                    MediaServerService.start(context)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
