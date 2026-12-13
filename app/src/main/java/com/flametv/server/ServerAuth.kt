package com.flametv.server

import android.content.Context
import java.security.SecureRandom

/**
 * Credentials protecting this device's built-in media server (port 8100).
 *
 * Two modes:
 *  1. Explicit: the user set a username/password in Server Setup
 *     (Advanced). PreferencesRepository mirrors those into private
 *     SharedPreferences so the server can read them synchronously and
 *     pick changes up live. Other FlameTV installs must enter the same
 *     username/password in their Advanced settings.
 *  2. Auto-token (default): a random 48-hex-char token is generated once
 *     and stored in app-private storage. It is advertised in the mDNS
 *     TXT record, so other FlameTV installs on the same Wi-Fi pick it up
 *     during zero-setup discovery and can stream without typing anything.
 *     Browsers, generic scanners and internet hosts that reach the port
 *     (e.g. if port-forwarded by mistake) get 401 - only devices that can
 *     read LAN mDNS (i.e. FlameTV itself, or anything else on the trusted
 *     home Wi-Fi that speaks DNS-SD) can authenticate. Set an explicit
 *     password if your Wi-Fi is not fully trusted.
 */
object ServerAuth {

    const val TOKEN_USER = "flametv"
    const val TXT_TOKEN_KEY = "flametv_token"

    private const val PREFS = "flametv_server_auth"
    private const val KEY_USER = "host_username"
    private const val KEY_PASSWORD = "host_password"
    private const val KEY_TOKEN = "auto_token"

    /** Mirrors from Server Setup into private storage. Called on every save. */
    fun mirrorExplicitCredentials(context: Context, username: String, password: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USER, username.trim())
            .putString(KEY_PASSWORD, password)
            .apply()
    }

    /** User-chosen server password, or null when unset (auto-token mode). */
    fun explicitCredentials(context: Context): Pair<String, String>? {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val user = p.getString(KEY_USER, "") ?: ""
        if (user.isBlank()) return null
        return user to (p.getString(KEY_PASSWORD, "") ?: "")
    }

    /** This install's auto-generated token (created once, then stable). */
    fun autoToken(context: Context): String {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = p.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        p.edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    /** Effective server credentials: explicit password if set, else the auto-token. */
    fun credentials(context: Context): Pair<String, String> =
        explicitCredentials(context) ?: (TOKEN_USER to autoToken(context))

    fun usesAutoToken(context: Context): Boolean = explicitCredentials(context) == null
}
