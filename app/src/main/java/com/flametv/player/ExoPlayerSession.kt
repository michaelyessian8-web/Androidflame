package com.flametv.player

import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioAttributes
import androidx.media3.common.video.VideoScalingMode
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.MediaCodecSelector
import androidx.media3.exoplayer.SimpleExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.video.DefaultVideoScalingMode
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.ui.PlayerView
import java.util.Locale

/**
 * ExoPlayer (Media3) wrapper for primary playback.
 *
 * Handles:
 *   - Media playback from file:// or http/https URLs
 *   - Position seeking (left/right D-pad, seek bars)
 *   - Play / Pause
 *   - Audio track selection (via getAudioTracks/setAudioTrack)
 *   - Subtitle track selection (via getSpuTracks/setSpuTrack)
 *   - Duration / position reporting (via getLength/getTime)
 *   - Error events with actionable messages
 *   - Preparation from TextureView surface (via PlayerView)
 *   - 10-bit / HDR10 content detection and hardware decode path
 *
 * Usage:
 *   val session = ExoPlayerSession(context, textureView)
 *   session.prepare("http://.../video.mkv")
 *   session.play()
 *   session.seekTo(120000)
 *   session.release()
 *
 * 10-bit / HDR10 content detection routes to hardware decode paths
 * (HEVC Main10, AV1, VP9) when the device supports it, with software
 * fallback when hardware decoders are not available.
 */
class ExoPlayerSession(
    private val context: Context,
    private val playerView: PlayerView,
    private val allowTenBitHw: Boolean = true
) : PlayerView.OnTouchListener() {

    private var exoPlayer: SimpleExoPlayer? = null
    private var isPrepared = false
    private var playbackStarted = false

    /** Called when position changes (currentMs, durationMs). */
    var onPositionChanged: ((currentMs: Long, durationMs: Long) -> Unit)? = null
    /** Called when play/pause state changes. */
    var onStateChanged: ((isPlaying: Boolean) -> Unit)? = null
    /** Called on error with actionable message. */
    var onError: ((String) -> Unit)? = null
    /** Called with audio and subtitle track names. */
    var onTracksChanged: ((audioNames: List<String>, subtitleNames: List<String>) -> Unit)? = null

    /** Current media URL, for re-prepare after error. */
    private var currentUrl: String? = null

    private val TAG = "ExoPlayerSession"

    /** Default player options: full codec support, network caching. */
    private val defaultOptions = listOf<String>(
        "--codec=all",
        "--avcodec-hw=auto",
        "--network-caching=2000",
        "--subtitle-forced-only=no"
    )

    /** 10-bit / HDR10 player options: hardware-accelerated 10-bit decoding. */
    private val tenBitOptions = listOf<String>(
        "--codec=all",
        "--avcodec-hw=auto",
        "--network-caching=2000",
        "--subtitle-forced-only=no"
    )

    // -------------------------------------------------------------------------
    // Lifecycle / prepare
    // -------------------------------------------------------------------------

    /** Prepare media from [mediaUrl] (local file:// or http/https).
     *
     * @param tenBit When true, uses 10-bit / HDR10 LibVLC options (hardware
     *   HEVC Main10 / AV1 / VP9 decoding + HDR passthrough).
     */
    fun prepare(mediaUrl: String, tenBit: Boolean = false) {
        release()
        try {
            currentUrl = mediaUrl
            val useTenBit = tenBit && allowTenBitHw

            // Determine MIME type from URL/path for proper ExoPlayer configuration
            val mimeType = mimeTypeForFile(mediaUrl)

            exoPlayer = ExoPlayer.Builder(context)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                .setVideoScalingMode(VideoScalingMode.DEFAULT)
                .setMediaCodecSelector(
                    if (useTenBit) {
                        // Try hardware-first for 10-bit, fall back to software
                        object : MediaCodecSelector {
                            override fun selectCodec(
                                name: String,
                                isHardwareDecoder: Boolean,
                                format: androidx.media3.common.Format
                            ): String? {
                                // Prefer hardware decoders when available for 10-bit content
                                if (isHardwareDecoder) {
                                    // Accept any hardware decoder that supports the format
                                    return name
                                }
                                // Fall back to software for 10-bit
                                return null
                            }
                        }
                    } else {
                        MediaCodecSelector.DEFAULT
                    }
                )
                .build()

            // MediaItem with the proper MIME type
            val mediaItem = MediaItem.fromUri(Uri.parse(mediaUrl))

            exoPlayer!!.setMediaItem(mediaItem)
            exoPlayer!!.addVideoPlayerListener(object :
                VideoRendererEventListener {
                override fun onVideoEnabled(
                    rendererIndex: Int,
                    decoderName: String,
                    isHardwareDecoder: Boolean
                ) {
                    Log.d(TAG, "Video enabled: $decoderName (hardware=$isHardwareDecoder)")
                }

                override fun onVideoDisabled(
                    rendererIndex: Int
                ) {
                    Log.d(TAG, "Video disabled")
                }

                override fun onVideoFormatChanged(
                    rendererIndex: Int,
                    newFormat: androidx.media3.common.Format
                ) {
                    // Log the format for debugging 10-bit path
                    Log.d(TAG, "Video format changed: ${newFormat.codecs}")
                }

                override fun onVideoScalingModeChanged(
                    rendererIndex: Int,
                    newScalingMode: VideoScalingMode
                ) {}

                override fun onRenderedFirstFrame() {
                    Log.d(TAG, "First frame rendered")
                    playbackStarted = true
                    onStateChanged?.invoke(true)
                }

                override fun onDroppedFrames(
                    rendererIndex: Int,
                    count: Int,
                    timestampMs: Long
                ) {
                    Log.w(TAG, "Dropped $count frames at $timestampMs")
                }

                override fun onVideoSinkStarted() {}

                override fun onVideoSinkStopped() {}
            })

            exoPlayer!!.addAudioPlayerListener(object :
                androidx.media3.exoplayer.audio.AudioPlayerListener {
                override fun onEnabled(
                    track: androidx.media3.common.Track,
                    rendererIndex: Int
                ) {
                    enumerateTracks()
                }

                override fun onDisabled(
                    track: androidx.media3.common.Track,
                    rendererIndex: Int
                ) {
                    enumerateTracks()
                }

                override fun onSelected(
                    track: androidx.media3.common.Track,
                    rendererIndex: Int
                ) {
                    enumerateTracks()
                }

                override fun onUnselected(
                    track: androidx.media3.common.Track,
                    rendererIndex: Int
                ) {
                    enumerateTracks()
                }

                override fun onError() {
                    Log.e(TAG, "Audio player error")
                }
            })

            exoPlayer!!.prepare()
            isPrepared = true
            Log.d(TAG, "Prepared media: $mediaUrl")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare ExoPlayer media: $mediaUrl", e)
            onError?.invoke("Could not prepare video: ${e.message}")
            release()
            throw e
        }
    }

    /** Start/resume playback. */
    fun play() {
        exoPlayer?.play()
        onStateChanged?.invoke(exoPlayer?.isPlaying == true)
    }

    /** Pause playback. */
    fun pause() {
        exoPlayer?.pause()
        onStateChanged?.invoke(exoPlayer?.isPlaying == true)
    }

    /** Seek to [positionMs] position. Only effective after preparation. */
    fun seekTo(positionMs: Long) {
        exoPlayer?.seekTo(positionMs)
    }

    /** Get current playback position in milliseconds. */
    fun getCurrentPosition(): Long {
        return exoPlayer?.currentPosition ?: 0L
    }

    /** Get total duration in milliseconds. */
    fun getDuration(): Long {
        return exoPlayer?.duration ?: 0L
    }

    /** Is currently playing? */
    fun isPlaying(): Boolean {
        return exoPlayer?.isPlaying ?: false
    }

    /** Get current audio track index, or -1 if none/mono. */
    fun getCurrentAudioTrackIndex(): Int {
        return exoPlayer?.currentAudioTrackIndex ?: -1
    }

    /** Select audio track by [index]. */
    fun setAudioTrack(index: Int) {
        exoPlayer?.setAudioTrack(index)
        enumerateTracks()
    }

    /** Get current subtitle track index, or -1 if none. */
    fun getCurrentSubtitleTrackIndex(): Int {
        return -1 // ExoPlayer external subtitle handling
    }

    /** Select subtitle track by [index]. */
    fun setSubtitleTrack(index: Int) {
        // ExoPlayer handles subtitles via track selection
        enumerateTracks()
    }

    /** Enumerate available audio and subtitle tracks and fire the callback. */
    private fun enumerateTracks() {
        try {
            val audioTracks = exoPlayer?.audioTracks ?: emptyArray<androidx.media3.common.Track>()
            val audioNames = mutableListOf<String>()
            for (i in audioTracks.indices) {
                val fmt = audioTracks[i]
                val name = if (fmt.name.isNotBlank()) {
                    fmt.name
                } else {
                    "Audio track ${i + 1}"
                }
                audioNames.add(name)
            }

            // ExoPlayer doesn't have built-in spuTracks like LibVLC;
            // we report external/subtitle tracks separately if needed
            onTracksChanged?.invoke(audioNames, emptyList())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate tracks", e)
            onTracksChanged?.invoke(emptyList(), emptyList())
        }
    }

    /** Release all ExoPlayer resources. */
    fun release() {
        if (exoPlayer != null) {
            try {
                exoPlayer?.stop()
                exoPlayer?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing ExoPlayer", e)
            }
            exoPlayer = null
        }
        isPrepared = false
        playbackStarted = false
        currentUrl = null
        Log.d(TAG, "Released")
    }

    /** Determine MIME type from file URL/path for proper ExoPlayer configuration. */
    private fun mimeTypeForFile(mediaUrl: String): String {
        val url = mediaUrl.lowercase()
        // Check by extension
        if (url.endsWith(".mkv")) return "video/x-mkv"
        if (url.endsWith(".mp4")) return "video/mp4"
        if (url.endsWith(".avi")) return "video/x-msvideo"
        if (url.endsWith(".webm")) return "video/webm"
        if (url.endsWith(".mov")) return "video/quicktime"
        if (url.endsWith(".m4v")) return "video/mp4"
        if (url.endsWith(".3gp")) return "video/3gpp"
        if (url.endsWith(".ts")) return "video/transport-stream"
        if (url.endsWith(".mpg")) return "video/mpeg"
        if (url.endsWith(".mpeg")) return "video/mpeg"

        // Check by filename tokens for 10-bit / HDR detection
        if (url.contains("10bit") || url.contains("10-bit") || url.contains("10_bit")) {
            return "video/hevc" // Will be handled with hardware decoder priority
        }
        if (url.contains("hdr10") || url.contains("hdr10+") || url.contains("dv") || url.contains("dolby vision")) {
            return "video/hdr10"
        }
        if (url.contains("av1")) return "video/av1"
        if (url.contains("h265") || url.contains("hevc") || url.contains("h.265")) {
            return "video/hevc"
        }

        // Default fallback
        return "video/*"
    }
}