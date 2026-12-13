package com.flametv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val apkUrl: String,
    val apkName: String
)

/**
 * In-app auto-update from GitHub Releases: install FlameTV once, then every
 * future release tagged vX.Y.Z is detected automatically (checked on launch,
 * throttled in the ViewModel), downloaded over the internet in the
 * background, and installed with a single tap. Android never allows truly
 * silent installs for regular apps - the final system install confirmation
 * is the one unavoidable tap.
 */
object UpdateChecker {

    private const val REPO = "michaelyessian8-web/flametv"
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/$REPO/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Latest release with an .apk asset, or null when none/unreachable. Call from IO. */
    fun fetchLatest(): ReleaseInfo? {
        val body = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "FlameTV-Updater")
            .build().let { req ->
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    resp.body?.string()
                }
            } ?: return null
        val json = JSONObject(body)
        val tag = json.optString("tag_name")
        if (tag.isBlank()) return null
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                return ReleaseInfo(tagName = tag, apkUrl = url, apkName = name)
            }
        }
        return null
    }

    fun isNewer(latestTag: String, currentVersion: String): Boolean {
        fun parts(s: String): List<Int> =
            s.trim().lowercase().removePrefix("v").substringBefore('-')
                .split('.')
                .map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(latestTag)
        val b = parts(currentVersion)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    fun canInstall(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings(context: Context) {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            // Settings screen unavailable; user can enable installs manually.
        }
    }

    /** Downloads the release APK into cache/updates. Call from IO. */
    fun downloadApk(context: Context, release: ReleaseInfo, onProgress: (Float) -> Unit): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, release.apkName.ifBlank { "FlameTV-${release.tagName}.apk" })
        if (outFile.exists() && outFile.length() > 0) {
            onProgress(1f)
            return outFile
        }
        val req = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", "FlameTV-Updater")
            .build()
        client.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Download failed: HTTP ${resp.code}" }
            val body = resp.body ?: error("Empty response")
            val total = body.contentLength().takeIf { it > 0 } ?: -1L
            var copied = 0L
            body.byteStream().use { input ->
                outFile.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        copied += read
                        if (total > 0) onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        return outFile
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
