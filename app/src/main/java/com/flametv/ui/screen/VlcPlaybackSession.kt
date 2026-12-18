package com.flametv.ui.screen

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.TextureView
import org.videolan.libvlc.IVLCVout
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.MediaPlayer.EventListener

/**
 * Full-featured wrapper around LibVLC for primary playback.
 *
 * Handles:
 *   - Media playback from file:// or http/https URLs via TextureView
 *   - Position seeking (left/right D-pad, seek bars)
 *   - Play / Pause
 *   - Audio track selection (via getAudioTracks/setAudioTrack)
*   - Subtitle track selection (via getSpuTracks/setSpuTrack)
*   - Duration / position reporting (via getLength/getTime)
*   - Error events with actionable messages
*   - Preparation from TextureView surface
*
* Usage:
*   val session = VlcPlaybackSession(context, textureView)
*   session.prepare("http://.../video.mkv")
*   session.play()
*   session.seekTo(120_000)
*   session.release()
 */
class VlcPlaybackSession(
    private val context: Context,
    private val textureView: TextureView
) {

    private var libVLC: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var vout: IVLCVout? = null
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

    private val TAG = "VlcPlaybackSession"

    /** Minimal LibVLC options: full codec support, network caching. */
    private val defaultOptions = listOf<String>(
        "--network-caching=2000",
        "--codec=all",
        "--avcodec-hw", "auto",
        "--subtitle-forced-only", "no"
    )

    /** Track description for LibVLC audio/subtitle tracks. */
    private data class TrackDesc(
        val id: Int,
        val name: String
    )

    // ---------- Public API ----------

    /** Prepare media from [mediaUrl] (local file:// or http/https). */
    fun prepare(mediaUrl: String) {
        release()
        try {
            currentUrl = mediaUrl
            libVLC = LibVLC(context, defaultOptions.toMutableList())
            mediaPlayer = MediaPlayer(libVLC!!)

            val media = Media(libVLC!!, Uri.parse(mediaUrl))
            mediaPlayer!!.media = media
            media.release()

            // Attach the TextureView surface via VLC video output.
            val voutInstance = mediaPlayer!!.vlcVout
            if (voutInstance != null) {
                vout = voutInstance
                vout!!.setVideoView(textureView)
                vout!!.attachViews()
            }

            // Set up LibVLC MediaPlayer event listener
            mediaPlayer!!.addEventListener(object : EventListener {
                override fun onEvent(event: MediaPlayer.Event) {
                    // Handle state changes
                    when (event.type) {
                        MediaPlayer.Event.Opening -> {
                            isPrepared = true
                            Log.d(TAG, "VLC opened/prepared")
                            enumerateTracks()
                            onPositionChanged?.(mediaPlayer?.time ?: 0L, mediaPlayer?.length ?: 0L)
                            onStateChanged?.(mediaPlayer?.isPlaying ?: false)
                        }

                        MediaPlayer.Event.Playing -> {
                            Log.d(TAG, "VLC playing")
                            playbackStarted = true
                            onStateChanged?.(true)
                            onPositionChanged?.(mediaPlayer?.time ?: 0L, mediaPlayer?.length ?: 0L)
                        }

                        MediaPlayer.Event.Paused -> {
                            Log.d(TAG, "VLC paused")
                            onStateChanged?.(false)
                        }

                        MediaPlayer.Event.Stopped -> {
                            Log.d(TAG, "VLC stopped")
                            onStateChanged?.(false)
                        }

                        MediaPlayer.Event.EndReached -> {
                            Log.d(TAG, "VLC end reached")
                            onStateChanged?.(false)
                        }

                        MediaPlayer.Event.EncounteredError -> {
                            Log.e(TAG, "VLC encountered error")
                            onError?.("Playback failed. Tap Retry to resume, or open in an external player.")
                            onStateChanged?.(false)
                        }

                        MediaPlayer.Event.TimeChanged -> {
                            onPositionChanged?.(mediaPlayer?.time ?: 0L, mediaPlayer?.length ?: 0L)
                        }

                        MediaPlayer.Event.LengthChanged -> {
                            onPositionChanged?.(mediaPlayer?.time ?: 0L, event.getLengthChanged())
                        }

                        MediaPlayer.Event.Buffering -> {
                            // Log buffering progress
                            val percent = (event.argf1 * 100).toInt()
                            Log.d(TAG, "VLC buffering: $percent%")
                        }

                        MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted,
                        MediaPlayer.Event.ESSelected -> {
                            // Track list changed: refresh dropdown options
                            enumerateTracks()
                        }

                        else -> {
                            // Unhandled event type - ignore
                        }
                    }
                }
            })

            isPrepared = true
            Log.d(TAG, "Prepared media: $mediaUrl")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare VLC media: $mediaUrl", e)
            onError?.("Could not prepare video: ${e.message}")
            release()
            throw e
        }
    }

    /** Start/resume playback. */
    fun play() {
        mediaPlayer?.play()
        Log.d(TAG, "Play")
        onStateChanged?.(mediaPlayer?.isPlaying ?: false)
    }

    /** Pause playback. */
    fun pause() {
        mediaPlayer?.pause()
        Log.d(TAG, "Pause")
        onStateChanged?.(mediaPlayer?.isPlaying ?: false)
    }

    /** Seek to [positionMs] position. Only effective after preparation. */
    fun seekTo(positionMs: Long) {
        mediaPlayer?.setTime(positionMs)
        Log.d(TAG, "Seek to $positionMs")
    }

    /** Get current playback position in milliseconds. */
    fun getCurrentPosition(): Long {
        return mediaPlayer?.time ?: 0L
    }

    /** Get total duration in milliseconds. */
    fun getDuration(): Long {
        return mediaPlayer?.length ?: 0L
    }

    /** Is currently playing? */
    fun isPlaying(): Boolean {
        return mediaPlayer?.isPlaying ?: false
    }

    /** Get current audio track index, or -1 if none/mono. */
    fun getCurrentAudioTrackIndex(): Int {
        return mediaPlayer?.audioTrack ?: -1
    }

    /** Select audio track by [index]. */
    fun setAudioTrack(index: Int) {
        if (mediaPlayer?.setAudioTrack(index) == true) {
            Log.d(TAG, "Set audio track to $index")
            enumerateTracks()
        } else {
            Log.w(TAG, "Failed to set audio track to $index")
        }
    }

    /** Get current subtitle track index, or -1 if none. */
    fun getCurrentSubtitleTrackIndex(): Int {
        return mediaPlayer?.subtitleTrack ?: -1
    }

    /** Select subtitle track by [index]. */
    fun setSubtitleTrack(index: Int) {
        if (mediaPlayer?.setSpuTrack(index) == true) {
            Log.d(TAG, "Set subtitle track to $index")
            enumerateTracks()
        } else {
            Log.w(TAG, "Failed to set subtitle track to $index")
        }
    }

    /** Enumerate available audio and subtitle tracks and fire the callback. */
    private fun enumerateTracks() {
        try {
            val audioTracks = mediaPlayer?.audioTracks ?: emptyArrayOf<MediaPlayer.TrackDescription>()
            val audioNames = mutableListOf<String>()
            for (i in audioTracks.indices) {
                val fmt = audioTracks[i]
                // TrackDescription only has id and name; use name directly
                val name = if (fmt.name.isNotBlank()) {
                    fmt.name
                } else {
                    "Audio track ${i + 1}"
                }
                audioNames.add(name)
            }

            val subTracks = mediaPlayer?.spuTracks ?: emptyArrayOf<MediaPlayer.TrackDescription>()
            val subtitleNames = mutableListOf<String>()
            for (i in subTracks.indices) {
                val name = if (i == 0) "External/Embedded" else "Subtitle track ${i + 1}"
                subtitleNames.add(name)
            }

            onTracksChanged?.(audioNames, subtitleNames)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate tracks", e)
            onTracksChanged?.(emptyList(), emptyList())
        }
    }

    /** Release all LibVLC resources. */
    fun release() {
        if (mediaPlayer != null) {
            try {
                mediaPlayer!!.stop()
                vout?.detachViews()
                vout = null
                mediaPlayer!!.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing mediaPlayer", e)
            }
            mediaPlayer = null
        }
        if (libVLC != null) {
            try {
                libVLC!!.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing libVLC", e)
            }
            libVLC = null
        }
        isPrepared = false
        playbackStarted = false
        currentUrl = null
        Log.d(TAG, "Released")
    }
}