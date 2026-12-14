package com.flametv.data.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row per video file found on the virtual folder.
 * Stores only the URL + parsed/TMDB text metadata + watch progress.
 * Video bytes are NEVER stored on the Onn device (zero-footprint streaming).
 */
@Entity(
    tableName = "media_items",
    indices = [Index(value = ["url"], unique = true), Index(value = ["title", "season", "episode"])]
)
data class MediaItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    /** LAN URL of the video file, e.g. http://192.168.1.20:8000/Severance.S02E01...mkv */
    val url: String,
    /** External .srt URL on the same server, if a sidecar subtitle was found. */
    val subtitleUrl: String? = null,
    val fileName: String = "",

    // Parsed from the torrent filename (see TorrentFilenameParser)
    val title: String = "",
    val year: Int? = null,
    val season: Int? = null,      // null for movies
    val episode: Int? = null,     // null for movies
    val isTv: Boolean = false,

    // TMDB-enriched metadata (URLs + text only)
    val tmdbId: Int? = null,
    val overview: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val rating: Float = 0f,
    val episodeTitle: String = "",
    val episodeOverview: String = "",
    val episodeStillUrl: String = "",

    // Watch progress (saved every 10s by the player)
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastPlayedAt: Long = 0L,

    val addedAt: Long = System.currentTimeMillis(),

    // Host-download state for incomplete (still downloading) titles that are
    // shown in the library so they can be streamed before they finish.
    val incomplete: Boolean = false,
    /** Transmission info-hash of the in-progress torrent (incomplete titles). */
    val streamHash: String = "",
    /** Host-side download progress 0..1 for incomplete titles. */
    val downloadPercent: Float = 0f
) {
    val progressFraction: Float
        get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /**
     * Treat as finished near the end (same 60s tail window the
     * Continue Watching query uses) so such an item never resumes
     * into its closing seconds and instantly ends.
     */
    val isFinished: Boolean
        get() = positionMs > 30_000L && durationMs > 0 && positionMs >= durationMs - 60_000L

    /** Partially watched and worth resuming at [resumePositionMs]. */
    val isInProgress: Boolean
        get() = positionMs > 30_000L && !isFinished

    /** Where playback should start: last known place, or 0 when finished/unstarted. */
    val resumePositionMs: Long
        get() = if (isInProgress) positionMs else 0L

    /** Stable key used to group episodes under one parent TV show. */
    val showKey: String get() = tmdbId?.let { "tmdb:$it" } ?: "title:${title.lowercase()}"
}
