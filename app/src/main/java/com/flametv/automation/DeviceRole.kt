package com.flametv.automation

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration

/**
 * Which side of the download pipeline this install is on.
 *
 * Downloads are a hosting responsibility: the phone (Termux + Transmission)
 * fetches torrents and keeps the library, while a TV is a pure streaming
 * client. The same APK runs on both, so the automation features are gated
 * here instead of shipping a second "TV-only" build.
 */
object DeviceRole {

    /** True for Android TV / leanback devices (Onn 4K, Google TV, ...). */
    fun isTelevision(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and
            Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return true
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
    }

    /** Only the phone/tablet host may create download requests or write the
     *  queue. A TV can browse, but never starts a phone-side download. */
    fun canManageDownloads(context: Context): Boolean = !isTelevision(context)

    /** Explanation shown wherever an automation action is unavailable. */
    fun automationBlockedReason(): String =
        "Downloads are managed on the phone. This TV only streams from the " +
            "LAN library and never stores video or starts downloads."
}
