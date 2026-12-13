package com.flametv.automation

import android.content.Context
import android.os.Build
import android.os.Environment
import com.flametv.data.network.TmdbItem
import org.json.JSONObject
import java.io.File

/**
 * One "please get this title" row, written by the phone app and consumed by
 * the Termux helper (`server-tools/download_requests.py`).
 *
 * Persisted as one JSON object per line so appends are atomic, Termux can read
 * the file with no database access, and a partially-written line is simply
 * skipped. Video bytes never pass through here - only a title/magnet.
 */
data class DownloadRequest(
    val key: String,
    val tmdbId: Int,
    val mediaType: String,          // "movie" or "tv"
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val magnet: String = "",
    val torrentUrl: String = "",
    val requestedBy: String = "phone",
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("tmdbId", tmdbId)
        put("mediaType", mediaType)
        put("title", title)
        year?.let { put("year", it) }
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
        if (magnet.isNotBlank()) put("magnet", magnet)
        if (torrentUrl.isNotBlank()) put("torrentUrl", torrentUrl)
        put("requestedBy", requestedBy)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): DownloadRequest? {
            val title = obj.optString("title").trim()
            val key = obj.optString("key").trim()
            if (title.isBlank() || key.isBlank()) return null
            return DownloadRequest(
                key = key,
                tmdbId = obj.optInt("tmdbId", 0),
                mediaType = obj.optString("mediaType", "movie"),
                title = title,
                year = if (obj.has("year")) obj.optInt("year") else null,
                season = if (obj.has("season")) obj.optInt("season") else null,
                episode = if (obj.has("episode")) obj.optInt("episode") else null,
                magnet = obj.optString("magnet"),
                torrentUrl = obj.optString("torrentUrl"),
                requestedBy = obj.optString("requestedBy", "phone"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis())
            )
        }

        /** De-duplication key: a title/episode is requested only once. */
        fun keyFor(
            mediaType: String,
            tmdbId: Int,
            season: Int? = null,
            episode: Int? = null
        ): String = buildString {
            append(mediaType.trim().lowercase())
            append(':')
            append(tmdbId)
            if (mediaType == "tv" && season != null) {
                append(":s").append(season)
                if (episode != null) append("e").append(episode)
            }
        }

        fun fromTmdb(
            item: TmdbItem,
            mediaType: String,
            season: Int? = null,
            episode: Int? = null
        ): DownloadRequest {
            val yearText = (if (mediaType == "tv") item.firstAirDate else item.releaseDate)
                ?.take(4)?.toIntOrNull()
            return DownloadRequest(
                key = keyFor(mediaType, item.id, season, episode),
                tmdbId = item.id,
                mediaType = mediaType,
                title = item.displayTitle,
                year = yearText,
                season = season,
                episode = episode
            )
        }

        /** A manually pasted magnet/torrent link. There is no TMDB id, so the
         *  link itself is the de-duplication key. */
        fun fromMagnet(title: String, link: String): DownloadRequest {
            val clean = link.trim()
            val isMagnet = clean.startsWith("magnet:", ignoreCase = true)
            val name = title.trim().ifBlank {
                if (isMagnet) "Magnet download" else "Torrent download"
            }
            return DownloadRequest(
                key = (if (isMagnet) "magnet:" else "torrent:") +
                    Integer.toHexString(clean.hashCode()),
                tmdbId = 0,
                mediaType = "other",
                title = name,
                magnet = if (isMagnet) clean else "",
                torrentUrl = if (isMagnet) "" else clean
            )
        }
    }
}

enum class EnqueueResult { QUEUED, DUPLICATE, BLOCKED, ERROR }

object DownloadRequests {

    /** Hidden folder inside the served library. Both HTTP servers refuse any
     *  path segment that starts with ".", so a queued magnet is never exposed. */
    private const val QUEUE_DIR = "FlameTV/.requests"
    private const val QUEUE_FILE = "queue.jsonl"
    private const val STATUS_FILE = "status.json"
    private const val WRITE_PROBE = ".write-test"

    /** Shared storage is preferred because Termux must be able to read it. */
    private fun sharedDir(): File =
        File(Environment.getExternalStorageDirectory(), QUEUE_DIR)

    private fun appDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "requests")

    private fun sharedUsable(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                !Environment.isExternalStorageManager()
            ) {
                return false
            }
            val dir = sharedDir()
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val probe = File(dir, WRITE_PROBE)
            probe.writeText("ok")
            probe.delete()
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Folder that currently receives the queue (shared when All-files access
     *  is granted, otherwise this app's private external folder). */
    fun queueDir(context: Context): File =
        if (sharedUsable(context)) sharedDir() else appDir(context)

    fun queueFile(context: Context): File = File(queueDir(context), QUEUE_FILE)

    @Synchronized
    fun requests(context: Context): List<DownloadRequest> {
        val file = queueFile(context)
        if (!file.isFile) return emptyList()
        val out = ArrayList<DownloadRequest>()
        runCatching {
            file.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    runCatching { DownloadRequest.fromJson(JSONObject(trimmed)) }
                        .getOrNull()?.let { out.add(it) }
                }
            }
        }
        return out
    }

    @Synchronized
    fun pendingKeys(context: Context): Set<String> =
        requests(context).map { it.key }.toSet()

    /** state values written by the Termux helper: matched/downloading/etc. */
    @Synchronized
    fun statuses(context: Context): Map<String, String> {
        val file = File(queueDir(context), STATUS_FILE)
        if (!file.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(file.readText())
            val out = HashMap<String, String>()
            root.keys().forEach { key ->
                val state = root.optJSONObject(key)?.optString("state").orEmpty()
                if (state.isNotBlank()) out[key] = state
            }
            out
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun enqueue(context: Context, request: DownloadRequest): EnqueueResult {
        if (!DeviceRole.canManageDownloads(context)) return EnqueueResult.BLOCKED
        if (request.title.isBlank()) return EnqueueResult.ERROR
        return try {
            val dir = queueDir(context)
            if (!dir.isDirectory && !dir.mkdirs()) return EnqueueResult.ERROR
            if (requests(context).any { it.key == request.key }) {
                return EnqueueResult.DUPLICATE
            }
            val line = request.toJson().toString()
            java.io.FileOutputStream(File(dir, QUEUE_FILE), true).use { stream ->
                stream.write((line + "\n").toByteArray(Charsets.UTF_8))
                stream.flush()
            }
            EnqueueResult.QUEUED
        } catch (e: Exception) {
            EnqueueResult.ERROR
        }
    }
}
