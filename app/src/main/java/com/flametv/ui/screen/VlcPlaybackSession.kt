package com.flametv.ui.screen

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.TextureView
import org.videolan.libvlc.IVLCVout
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * Thin wrapper around LibVLC for fallback playback of codecs ExoPlayer cannot
 * handle (10-bit HEVC, AV1, VP9, exotic torrent codecs, etc.).
 *
 * Usage:
 *   val session = VlcPlaybackSession(context, textureView)
 *   session.prepare("http://.../video.mkv")
 *   session.play()
 *   // onStop / when leaving: session.release()
 */
class VlcPlaybackSession(
    private val context: Context,
    private val textureView: TextureView
) {

    private var libVLC: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var vout: IVLCVout? = null
    private var isPrepared = false
    private var partiallyInitialized = false

    private val TAG = "VlcPlaybackSession"

    /** Prepares media from [mediaUrl] (local file:// or http/https). */
    fun prepare(mediaUrl: String) {
        release()
        try {
            // Minimal options: hardware accel when available, network caching.
            val options = arrayListOf<String>(
                "--network-caching=1000",
                "--codec=all"
            )
            libVLC = LibVLC(context, options)
            partiallyInitialized = true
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

            isPrepared = true
            Log.d(TAG, "Prepared media: $mediaUrl")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare VLC media: $mediaUrl", e)
            release()
            throw e
        }
    }

    fun play() {
        mediaPlayer?.play()
        Log.d(TAG, "Play")
    }

    fun pause() {
        mediaPlayer?.pause()
        Log.d(TAG, "Pause")
    }

    fun seekTo(positionMs: Long) {
        mediaPlayer?.setTime(positionMs)
        Log.d(TAG, "Seek to $positionMs")
    }

    fun getCurrentPosition(): Long {
        return mediaPlayer?.time ?: 0
    }

    fun getDuration(): Long {
        return mediaPlayer?.length ?: 0
    }

    fun isPlaying(): Boolean {
        return mediaPlayer?.isPlaying ?: false
    }

    fun setVolume(volume: Float) {
        // volume 0.0 - 1.0
        // Use system volume instead - this is a fallback player
        // In a real implementation you'd use mediaPlayer.audio?.volume
        // For simplicity and compatibility, we'll skip this for now
    }

    fun release() {
        if (!isPrepared && !partiallyInitialized) return
        mediaPlayer?.stop()
        vout?.detachViews()
        vout = null
        mediaPlayer?.release()
        mediaPlayer = null
        libVLC?.release()
        libVLC = null
        isPrepared = false
        partiallyInitialized = false
        Log.d(TAG, "Released")
    }
}
