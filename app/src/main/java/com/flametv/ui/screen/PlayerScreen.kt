package com.flametv.ui.screen

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.flametv.data.database.MediaItemEntity
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.nextEpisodeAfter
import com.flametv.ui.tvActivate
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import kotlin.math.max
import kotlin.math.roundToInt
import java.util.concurrent.TimeUnit

/**
 * Opening credits/recap skip for TV episodes when the "Auto-skip opening
 * credits/recaps" setting is on. Only applies when playback starts near
 * the top of the episode (resume point below the guard) - never when
 * resuming mid-episode. Seeks to at least [INTRO_MIN_SKIP_MS].
 */
private const val INTRO_RESUME_GUARD_MS = 120_000L
private const val INTRO_MIN_SKIP_MS = 90_000L

/** Show the Up Next card this close to the end (closing credits). */
private const val CREDITS_WINDOW_MS = 120_000L

/**
 * True when a playback failure is a codec/decoder problem (e.g. this
 * device's MediaCodec rejects an HEVC Main10 file) rather than a network
 * or parsing failure - the case the compatible-stream transcode fixes.
 * Checks the Media3 decoder-error code range (3001-3004), the wrapped
 * cause chain (DecoderInitializationException / MediaCodec exceptions),
 * and codec keywords in messages.
 */
private fun isCodecError(error: PlaybackException): Boolean {
    if (error.errorCode in 3001..3004) return true
    var cause: Throwable? = error
    while (cause != null) {
        val name = cause.javaClass.simpleName.lowercase()
        if (name.contains("decoder") || name.contains("mediacodec")) return true
        val msg = cause.message?.lowercase().orEmpty()
        if (msg.contains("mediacodec") || msg.contains("decoder") ||
            msg.contains("decoding failed") || msg.contains("video/hevc") ||
            msg.contains("video/av01") || msg.contains("video/vp9") ||
            msg.contains("unsupported profile") || msg.contains("unsupported level")
        ) return true
        cause = cause.cause
    }
    return false
}

/**
 * Auto-switch to the server-transcoded (?tr=1) stream ONLY when the
 * failure is clearly an unsupported-source-codec case (e.g. HEVC Main10 /
 * AV1 / VP9 on a device whose MediaCodec rejects it) AND the source
 * filename/URL looks like such a codec. This prevents false positives on
 * plain H.264 files (e.g. Wildwood): a transient decoder/network glitch
 * on an H.264 file must NOT trigger the no-seek live transcode stream,
 * which would freeze/restart playback. Batman (x265/10bit) still
 * auto-switches.
 */
private fun shouldAutoTranscode(error: PlaybackException, fileName: String, url: String): Boolean {
    val name = (fileName + " " + url).lowercase()
    val looksLikeHardCodec = name.contains("x265") || name.contains("hevc") || name.contains("h265") ||
        name.contains("10bit") || name.contains("10-bit") || name.contains("hi10") ||
        name.contains("av01") || name.contains(" av1") || name.contains(".av1") ||
        name.contains("vp9") || name.contains("hdr10") || name.contains("dovi") || name.contains("dolby vision")
    if (!looksLikeHardCodec) return false
    if (error.errorCode in 3001..3004) return true
    var cause: Throwable? = error
    while (cause != null) {
        val cn = cause.javaClass.simpleName.lowercase()
        val m = cause.message?.lowercase().orEmpty()
        if (cn.contains("mediacodec") || cn.contains("decoder")) return true
        if (m.contains("video/hevc") || m.contains("video/av01") || m.contains("main10") ||
            m.contains("unsupported profile") || m.contains("unsupported level") ||
            m.contains("decoder") || m.contains("mediacodec") || m.contains("decoding failed")
        ) return true
        cause = cause.cause
    }
    return false
}

/**
 * Builds the compatible-stream (transcoded) URL for an item.
 *
 * The built-in APK server (:8100) serves files directly and cannot
 * transcode, but the Termux server (:8000, same folder on the host
 * phone) re-encodes with ffmpeg via ?tr=1 - so library URLs that came
 * from :8100 are rewritten to :8000 (same host) for the transcoded
 * request. URLs already on :8000 (or any other port) pass through.
 */
private fun compatibleStreamUrl(url: String, resumeMs: Long): String {
    val base = if (url.contains(":8100/")) url.replaceFirst(":8100/", ":8000/") else url
    val sep = if (base.contains("?")) "&" else "?"
    val start = if (resumeMs > 0) "&start=$resumeMs" else ""
    return base + sep + "tr=1" + start
}

/**
 * Full-screen Media3/ExoPlayer streaming straight from the LAN HTTP/WebDAV URL.
 * HTTP Range requests give instant seeking; video bytes are never cached on the Onn box.
 *
 * D-pad: Left/Right = seek -/+10s, Up = cycle audio track, Down = cycle subtitles/off,
 *        Center (via on-screen controller) = play/pause, VolumeUp/Down = volume.
 * Touch: swipe up/down on the left half = brightness, on the right half = volume.
 * The screen is kept awake (FLAG_KEEP_SCREEN_ON) while this screen is open.
 */
@Composable
fun PlayerScreen(
    viewModel: LibraryViewModel,
    itemId: Int,
    onExit: () -> Unit,
    onPlayNext: (Int) -> Unit,
    /** True = ignore saved position and start at 0 (Details "Restart"). */
    startFromBeginning: Boolean = false,
    /** Play-now stream: an in-memory item that is never stored in Room. */
    itemOverride: MediaItemEntity? = null
) {
    val context = LocalContext.current
    val all by viewModel.allItems.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val transient = itemOverride != null
    val item = itemOverride ?: remember(all, itemId) { all.firstOrNull { it.id == itemId } }

    if (item == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("Loading…", color = Color.White, fontSize = 18.sp)
        }
        return
    }

    // Back (phone gesture or TV remote) must run the caller's exit hook so a
    // Play-now stream can delete its temporary copy on the host.
    BackHandler { onExit() }

    val nextEpisode = remember(all, item, transient) {
        if (transient) null else nextEpisodeAfter(all, item)
    }
    var showNext by remember(item.id) { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    var playbackError by remember(item.id, startFromBeginning) { mutableStateOf("") }
    // Last known position to resume from, captured once for this playback
    // session. Finished items report 0 (see MediaItemEntity.resumePositionMs),
    // as does an explicit Restart. Later progress saves must not move it.
    val initialResumeMs = remember(item.id, item.url, startFromBeginning) {
        if (startFromBeginning) 0L else item.resumePositionMs
    }
    // Compatible-stream mode: server re-encodes to H.264 (?tr=1) for
    // devices whose decoder cannot handle the source codec (e.g. HEVC
    // 10-bit on some phones, while TVs decode it fine). The resume
    // offset is baked into the transcode request instead of a seek.
    var useTranscoded by remember(item.id) { mutableStateOf(false) }
    var codecError by remember(item.id) { mutableStateOf(false) }
    // Tracks whether auto-skip opening credits has run for this playback
    // session so it only seeks once, not on every state change.
    var autoSkipDone by remember(item.id) { mutableStateOf(false) }
    val effectiveResumeMs = if (useTranscoded) 0L else initialResumeMs
    val streamUrl = remember(item.url, useTranscoded, initialResumeMs) {
        if (!useTranscoded) {
            item.url
        } else {
            compatibleStreamUrl(item.url, initialResumeMs)
        }
    }
    val containerFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    var audioChoice by remember(item.id) { mutableIntStateOf(-1) }
    var textChoice by remember(item.id) { mutableIntStateOf(-1) }

    // Keep the screen awake while the player is open; restore the
    // system brightness override when leaving.
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
    }
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    var gestureLabel by remember { mutableStateOf("") }
    var gestureFraction by remember { mutableFloatStateOf(-1f) }
    var dragIsVolume by remember { mutableStateOf(true) }
    var dragStartVolume by remember { mutableIntStateOf(0) }
    var dragStartBrightness by remember { mutableFloatStateOf(0.5f) }
    var dragAccum by remember { mutableFloatStateOf(0f) }

    DisposableEffect(activity) {
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val lp = window?.attributes
            if (lp != null && lp.screenBrightness >= 0f) {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }
        }
    }

    fun showLevel(label: String, fraction: Float) {
        gestureLabel = label
        gestureFraction = fraction.coerceIn(0f, 1f)
    }

    fun applyVolumeFraction(fraction: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val f = fraction.coerceIn(0f, 1f)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (f * max).roundToInt().coerceIn(0, max), 0
        )
        showLevel("Volume", f)
    }

    fun adjustVolume(steps: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val next = (cur + steps).coerceIn(0, max)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
        showLevel("Volume", next.toFloat() / max)
    }

    fun currentBrightness(): Float {
        val cur = activity?.window?.attributes?.screenBrightness ?: -1f
        if (cur >= 0f) return cur.coerceIn(0.02f, 1f)
        return try {
            Settings.System.getInt(
                context.contentResolver, Settings.System.SCREEN_BRIGHTNESS
            ) / 255f
        } catch (e: Exception) {
            0.5f
        }
    }

    fun applyBrightness(fraction: Float) {
        val b = fraction.coerceIn(0.02f, 1f)
        val window = activity?.window ?: return
        val lp = window.attributes
        lp.screenBrightness = b
        window.attributes = lp
        showLevel("Brightness", b)
    }

    val player = remember(item.id, item.url, settings.username, startFromBeginning, useTranscoded) {
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            // Transcoding startup (decode + first GOP encode) can be slow
            // on a phone CPU; give the compatible stream more slack.
            .readTimeout(if (useTranscoded) 60 else 30, TimeUnit.SECONDS)
            .apply {
                if (settings.username.isNotBlank()) {
                    addInterceptor(Interceptor { chain ->
                        val request = chain.request()
                        // Only attach credentials over HTTPS or to a
                        // private/LAN host - never in plaintext to the
                        // public internet (also covers redirects).
                        if (com.flametv.data.network.PrivateHosts.credentialsAllowed(request.url)) {
                            chain.proceed(
                                request.newBuilder()
                                    .header(
                                        "Authorization",
                                        Credentials.basic(settings.username, settings.password)
                                    )
                                    .build()
                            )
                        } else {
                            chain.proceed(request)
                        }
                    })
                }
            }
            .build()
        val dataSourceFactory = OkHttpDataSource.Factory(httpClient)
        ExoPlayer.Builder(context)
            // Fall back to a lower-priority (often software) decoder when
            // the primary MediaCodec fails init, instead of erroring out.
            .setRenderersFactory(
                DefaultRenderersFactory(context).setEnableDecoderFallback(true)
            )
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
            .apply {
                val mediaBuilder = MediaItem.Builder().setUri(streamUrl)
                // Explicit container MIME type: Media3 then demuxes correctly
                // even when a server sends application/octet-stream, so MP4,
                // MKV, MOV, WebM, AVI, TS/M2TS, MPG, WMV, FLV, 3GP, OGV,
                // VOB and RMVB all play the same way.
                if (useTranscoded) {
                    // The server transcode always outputs Matroska, whatever
                    // container the source file is - say so explicitly.
                    mediaBuilder.setMimeType("video/x-matroska")
                } else {
                    com.flametv.data.parser.TorrentFilenameParser
                        .mimeTypeForFile(item.fileName.ifBlank { item.url })
                        ?.let { mediaBuilder.setMimeType(it) }
                }
                item.subtitleUrl?.let { sub ->
                    val mime = when {
                        sub.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
                        sub.endsWith(".ass", true) || sub.endsWith(".ssa", true) -> MimeTypes.TEXT_SSA
                        else -> MimeTypes.APPLICATION_SUBRIP
                    }
                    mediaBuilder.setSubtitleConfigurations(
                        listOf(
                            MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub))
                                .setMimeType(mime)
                                .setLanguage("en")
                                .setLabel("External")
                                .build()
                        )
                    )
                }
                setMediaItem(mediaBuilder.build())
                prepare()
                playWhenReady = true
                // No seek here: seeking before STATE_READY can be dropped
                // by the player. The resume seek happens once, on READY,
                // in the listener below.
            }
    }

    DisposableEffect(player, effectiveResumeMs) {
        var resumeSeekDone = false
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    playbackError = ""
                    codecError = false
                    if (!resumeSeekDone && effectiveResumeMs > 0) {
                        resumeSeekDone = true
                        // Guard against a stale saved position past the
                        // (possibly re-downloaded) file's real duration.
                        if (player.duration <= 0 || effectiveResumeMs < player.duration) {
                            player.seekTo(effectiveResumeMs)
                        }
                    }
                    // Auto-skip opening credits/recap for TV episodes when
                    // enabled - only when playback starts near the top of
                    // the episode, never when resuming mid-episode.
                    if (!autoSkipDone && settings.autoSkipOpening && item.isTv) {
                        autoSkipDone = true
                        val resume = if (resumeSeekDone) effectiveResumeMs else 0L
                        if (resume < INTRO_RESUME_GUARD_MS) {
                            val dur = player.duration
                            val target = maxOf(resume, INTRO_MIN_SKIP_MS)
                            if (target > resume && (dur <= 0 || target < dur)) {
                                player.seekTo(target)
                                hint = "Skipping opening credits…"
                            }
                        }
                    }
                }
                if (state == Player.STATE_ENDED && nextEpisode != null) showNext = true
            }

            override fun onPlayerError(error: PlaybackException) {
                playbackError = error.message ?: "Playback error (code ${error.errorCode})"
                // Auto-switch to the server-transcoded (?tr=1) stream only for
                // files that are actually an unsupported codec on this device
                // (HEVC 10-bit/AV1/VP9 by filename) AND the error is a decoder
                // failure. This prevents plain H.264 (e.g. Wildwood) from being
                // forced into the no-seek live transcode stream on a transient
                // glitch, which caused freezing/restart. Manual "Play compatible
                // stream" remains available on the error panel for real cases.
                if (!transient && shouldAutoTranscode(error, item.fileName, item.url) && !useTranscoded) {
                    codecError = true
                    useTranscoded = true
                    playbackError = ""
                    hint = "Re-encoding a compatible stream…"
                } else {
                    codecError = isCodecError(error)
                }
            }
        }
        player.addListener(listener)
        onDispose {
            runCatching {
                if (!transient && player.duration > 0) {
                    viewModel.saveProgress(item.id, player.currentPosition, player.duration)
                }
            }
            player.removeListener(listener)
            player.release()
        }
    }

    // Auto-save progress every 10 seconds while playing.
    LaunchedEffect(player) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            if (!transient && player.isPlaying && player.duration > 0) {
                viewModel.saveProgress(item.id, player.currentPosition, player.duration)
            }
        }
    }

    // Show the Up Next card as the closing credits start (last ~2 min),
    // instead of waiting for playback to fully end.
    LaunchedEffect(player) {
        while (true) {
            kotlinx.coroutines.delay(5_000)
            val dur = player.duration
            if (nextEpisode != null && dur > 0 && !showNext) {
                val remaining = dur - player.currentPosition
                if (remaining in 0..CREDITS_WINDOW_MS) showNext = true
            }
        }
    }

    LaunchedEffect(showNext) {
        if (showNext) runCatching { nextFocus.requestFocus() }
    }
    LaunchedEffect(Unit) { runCatching { containerFocus.requestFocus() } }

    fun cycleTrack(type: Int, currentChoice: Int): Int {
        val options = mutableListOf<Pair<Tracks.Group, Int>>()
        for (group in player.currentTracks.groups) {
            if (group.type == type) for (i in 0 until group.length) options.add(group to i)
        }
        if (options.isEmpty()) { hint = "No track of this type"; return currentChoice }
        val next = (currentChoice + 1) % (options.size + 1) // last slot = off / auto-reset
        val builder = player.trackSelectionParameters.buildUpon()
        if (next >= options.size) {
            builder.setTrackTypeDisabled(type, type == C.TRACK_TYPE_TEXT)
            if (type == C.TRACK_TYPE_AUDIO) hint = "Audio: Auto"
            else hint = "Subtitles: Off"
        } else {
            val (group, idx) = options[next]
            builder.setTrackTypeDisabled(type, false)
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(idx)))
            hint = if (type == C.TRACK_TYPE_AUDIO) "Audio track ${next + 1}/${options.size}"
            else "Subtitle track ${next + 1}/${options.size}"
        }
        player.trackSelectionParameters = builder.build()
        return if (next >= options.size) -1 else next
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(containerFocus)
            .onKeyEvent { event ->
                when (event.key) {
                    Key.DirectionLeft -> {
                        player.seekBack(); hint = "-10s"; true
                    }
                    Key.DirectionRight -> {
                        player.seekForward(); hint = "+10s"; true
                    }
                    Key.DirectionUp -> {
                        audioChoice = cycleTrack(C.TRACK_TYPE_AUDIO, audioChoice); true
                    }
                    Key.DirectionDown -> {
                        textChoice = cycleTrack(C.TRACK_TYPE_TEXT, textChoice); true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (player.isPlaying) player.pause() else player.play(); true
                    }
                    Key.VolumeUp -> {
                        adjustVolume(1); true
                    }
                    Key.VolumeDown -> {
                        adjustVolume(-1); true
                    }
                    else -> false
                }
            }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    controllerShowTimeoutMs = 4_000
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                }
            },
            // Re-bind whenever the player instance is recreated (direct ->
            // transcoded switch): factory runs once, so without this the
            // view keeps the released player - audio plays, video surface
            // stays black.
            update = { view -> view.player = player },
            modifier = Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    // Left half: swipe up/down = brightness. Right half: volume.
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            dragIsVolume = offset.x > size.width / 2f
                            dragAccum = 0f
                            dragStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                            dragStartBrightness = currentBrightness()
                        },
                        onVerticalDrag = { _, dragAmount ->
                            dragAccum += -dragAmount / size.height.coerceAtLeast(1)
                            if (dragIsVolume) {
                                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                    .coerceAtLeast(1)
                                applyVolumeFraction(dragStartVolume.toFloat() / max + dragAccum)
                            } else {
                                applyBrightness(dragStartBrightness + dragAccum)
                            }
                        }
                    )
                }
        )

        if (hint.isNotBlank()) {
            Text(
                hint, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 28.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )
            LaunchedEffect(hint) {
                kotlinx.coroutines.delay(1_800); hint = ""
            }
        }

        if (gestureFraction >= 0f) {
            Column(
                Modifier.align(Alignment.TopCenter).padding(top = 84.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "$gestureLabel ${(gestureFraction * 100).roundToInt()}%",
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                )
                Box(
                    Modifier.padding(top = 8.dp).width(160.dp).height(6.dp)
                        .background(Color.White.copy(alpha = 0.3f), RoundedCornerShape(3.dp))
                ) {
                    Box(
                        Modifier.fillMaxSize().fillMaxWidth(gestureFraction)
                            .background(Color.White, RoundedCornerShape(3.dp))
                    )
                }
            }
            LaunchedEffect(gestureLabel, gestureFraction) {
                kotlinx.coroutines.delay(1_500); gestureFraction = -1f
            }
        }

        if (playbackError.isNotBlank()) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp)
                    .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Playback failed", color = Color.White, fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    playbackError, color = Color(0xFFB3B3B3), fontSize = 14.sp,
                    modifier = Modifier.padding(top = 10.dp)
                )
                Text(
                    "Check that the phone library server is running, then retry.",
                    color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Button(
                    onClick = {
                        playbackError = ""
                        runCatching {
                            player.seekToDefaultPosition()
                            player.prepare()
                        }
                    },
                    shape = RoundedCornerShape(8),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
                    modifier = Modifier.padding(top = 16.dp).tvActivate {
                        playbackError = ""
                        runCatching {
                            player.seekToDefaultPosition()
                            player.prepare()
                        }
                    }
                ) { Text("↺  Retry", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                if (!transient && codecError && !useTranscoded) {
                    Text(
                        "This device's video decoder can't play this file's codec. " +
                            "The compatible stream re-encodes it on the phone server as H.264 (up to 720p, no seeking).",
                        color = Color(0xFFB3B3B3), fontSize = 13.sp,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    Button(
                        onClick = {
                            useTranscoded = true
                            codecError = false
                            playbackError = ""
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        modifier = Modifier.padding(top = 12.dp).tvActivate {
                            useTranscoded = true
                            codecError = false
                            playbackError = ""
                        }
                    ) { Text("▶  Play compatible stream", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                }
                if (useTranscoded) {
                    Text(
                        "The compatible stream failed too (server transcoding may be unavailable).",
                        color = Color(0xFFB3B3B3), fontSize = 13.sp,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    Button(
                        onClick = {
                            useTranscoded = false
                            codecError = false
                            playbackError = ""
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        modifier = Modifier.padding(top = 12.dp).tvActivate {
                            useTranscoded = false
                            codecError = false
                            playbackError = ""
                        }
                    ) { Text("▶  Play original stream", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }

        if (showNext && nextEpisode != null) {
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp)
                    .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Up Next: ${nextEpisode.episodeTitle.ifBlank { nextEpisode.title }}",
                    color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold
                )
                Button(
                    onClick = {
                        viewModel.saveProgress(item.id, player.currentPosition, player.duration)
                        onPlayNext(nextEpisode.id)
                    },
                    shape = RoundedCornerShape(8),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
                    modifier = Modifier.focusRequester(nextFocus).padding(top = 14.dp)
                        .tvActivate {
                            viewModel.saveProgress(item.id, player.currentPosition, player.duration)
                            onPlayNext(nextEpisode.id)
                        }
                ) { Text("▶  Next Episode", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                Text("Press Back to return to details", color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp))
            }
        }
    }
}
