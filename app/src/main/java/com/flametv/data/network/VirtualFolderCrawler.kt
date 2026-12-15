package com.flametv.data.network

import com.flametv.data.parser.TorrentFilenameParser
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

data class DiscoveredFile(
    val url: String,
    val fileName: String,
    val subtitleUrl: String? = null
)

/**
 * Recursively crawls a free LAN HTTP/WebDAV directory index
 * (python3 -m http.server, miniserve, rclone serve http/webdav, Apache, ...)
 * and returns only video URLs + matching .srt sidecars.
 * No video bytes are downloaded - only small HTML/XML index pages are fetched.
 */
class VirtualFolderCrawler(
    private val username: String = "",
    private val password: String = ""
) {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .proxySelector(AppNet.proxySelector)
        .build()

    suspend fun crawl(baseUrl: String): List<DiscoveredFile> {
        val root = baseUrl.trim().trimEnd('/') + "/"
        val videos = mutableMapOf<String, String>() // decoded name -> url
        val subtitles = mutableMapOf<String, String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.add(root)

        var guard = 0
        while (queue.isNotEmpty() && guard++ < 500) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            val hrefs = fetchLinks(current)
            for (href in hrefs) {
                val absolute = resolve(current, href) ?: continue
                if (!absolute.startsWith(root)) continue
                val decoded = URLDecoder.decode(absolute.substringAfterLast('/'), "UTF-8")
                when {
                    TorrentFilenameParser.isVideoFile(decoded) && !isCamRelease(decoded) ->
                        videos[absolute] = decoded
                    TorrentFilenameParser.isSubtitleFile(decoded) ->
                        subtitles[absolute.substringBeforeLast('.')] = absolute
                    absolute.endsWith("/") -> queue.add(absolute)
                    // Extensionless entries are treated as possible sub-directories.
                    !decoded.contains('.') -> queue.add(if (absolute.endsWith("/")) absolute else "$absolute/")
                }
            }
        }

        return videos.entries.map { (url, name) ->
            DiscoveredFile(
                url = url,
                fileName = name,
                subtitleUrl = subtitles[url.substringBeforeLast('.')]
            )
        }
    }

    /**
     * CAM-quality rips (camrip/hdcam/hdts/telesync/telecine) never enter the
     * library: they stay hidden until a proper source replaces them.
     */
    private fun isCamRelease(fileName: String): Boolean {
        val tokens = fileName.lowercase().split(Regex("[^a-z0-9]+")).toSet()
        return tokens.any {
            it in setOf("camrip", "hdcam", "hdts", "telesync", "telecine")
        } || fileName.lowercase().contains("cam rip")
    }

    private fun fetchLinks(url: String): List<String> {
        return try {
            val builder = Request.Builder().url(url).header("Accept", "text/html,application/xml,text/xml,*/*")
            // Never send the server password in plaintext to a public
            // host (redirects included): HTTPS or private/LAN only.
            val targetUrl = url.toHttpUrlOrNull()
            if (username.isNotBlank() && targetUrl != null && PrivateHosts.credentialsAllowed(targetUrl)) {
                builder.header("Authorization", Credentials.basic(username, password))
            }
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string() ?: return emptyList()
                val contentType = resp.header("Content-Type") ?: ""
                if (contentType.contains("xml") || body.trimStart().startsWith("<?xml") || body.contains("<D:multistatus")) {
                    // WebDAV PROPFIND-style MULTISTATUS listing / rclone serve webdav GET fallback
                    Regex("""<[^>]*:?href[^>]*>([^<]+)</[^>]*:?href>""", RegexOption.IGNORE_CASE)
                        .findAll(body).map { it.groupValues[1].trim() }.toList()
                } else {
                    val doc = Jsoup.parse(body, url)
                    doc.select("a[href]").map { it.attr("href") }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun resolve(base: String, href: String): String? {
        val clean = href.trim().split('#', '?').firstOrNull() ?: return null
        if (clean.isBlank() || clean.startsWith("javascript:") || clean.startsWith("mailto:")) return null
        val joined = when {
            clean.startsWith("http://") || clean.startsWith("https://") -> clean
            clean.startsWith("/") -> base.toHttpUrlOrNull()?.let {
                it.newBuilder().encodedPath(clean).build().toString()
            } ?: return null
            else -> base + clean
        }
        // Normalise ../ and ./ segments
        return try { URL(joined).toURI().normalize().toString() } catch (e: Exception) { joined }
    }
}
