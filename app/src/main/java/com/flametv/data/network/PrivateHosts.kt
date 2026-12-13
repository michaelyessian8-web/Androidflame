package com.flametv.data.network

import okhttp3.HttpUrl

/**
 * Decides whether a host is on a private/LAN address, by literal form
 * only (no DNS lookup): loopback, RFC1918 (10/8, 172.16/12, 192.168/16),
 * link-local, IPv6 ULA/loopback/link-local, "localhost"/single-label
 * names, and LAN suffixes (.local, .lan, .home, .internal).
 *
 * Used to gate two things:
 *  1. Sending the user's server username/password (Basic auth) - only
 *     over HTTPS or to a private host, never in plaintext to the internet.
 *  2. Accepting a plain-HTTP server URL at all: http:// to a public host
 *     is refused, https:// anywhere is fine.
 */
object PrivateHosts {

    fun isPrivateOrLoopback(host: String): Boolean {
        val h = host.trim().trim('[', ']') .lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h.contains(':')) return isPrivateV6(h)
        if (isPrivateV4(h)) return true
        if (!h.contains('.')) return true // single-label LAN/mDNS name
        return h.endsWith(".local") || h.endsWith(".lan") ||
            h.endsWith(".home") || h.endsWith(".internal")
    }

    fun credentialsAllowed(url: HttpUrl): Boolean =
        url.isHttps || isPrivateOrLoopback(url.host)

    private fun isPrivateV4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val n = parts.map { it.toIntOrNull() ?: return false }
        if (n.any { it !in 0..255 }) return false
        val (a, b) = n[0] to n[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            a == 127 ||
            (a == 169 && b == 254)
    }

    private fun isPrivateV6(host: String): Boolean {
        if (host == "::1") return true
        val first = host.substringBefore(':')
        // fe80::/10 link-local, fc00::/7 unique-local
        return first.startsWith("fe8") || first.startsWith("fe9") ||
            first.startsWith("fea") || first.startsWith("feb") ||
            first.startsWith("fc") || first.startsWith("fd")
    }
}
