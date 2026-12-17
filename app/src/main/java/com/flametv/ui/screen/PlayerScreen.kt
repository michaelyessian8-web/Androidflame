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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.flametv.automation.DeviceRole
import com.flametv.data.database.MediaItemEntity
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.nextEpisodeAfter
import com.flametv.ui.tvActivate
import okhttp3.Credentials
import okhttp3.Interceptor
import java.io.File
import java.net.URLDecoder
import java.util.Locale
import com.flametv.server.AppNet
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
 * True when the source is plain H.264 (video/avc) - a codec every phone/TV
 * decodes natively, so the compatible-stream transcode is never needed.
 * The actual stream MIME (from onTracksChanged) wins over filename hints.
 */
private fun isNativeH264(fileName: String, url: String, videoMime: String): Boolean {
    if (videoMime == MimeTypes.VIDEO_H264) return true
    val name = (fileName + " " + url).lowercase()
    return name.contains("x264") || name.contains("h264") ||
        name.contains("avc1") || name.contains(".avc.")
}

/**
 * Auto-switch to the server-transcoded (?tr=1) stream ONLY when the
 * failure is clearly an unsupported-source-codec case (e.g. HEVC Main10 /
 * AV1 / VP9 on a device whose MediaCodec rejects it) AND the source
 * actually is such a codec. This prevents false positives on plain
 * H.264 files (e.g. Wildwood): a transient decoder/network glitch on an
 * H.264 file must NOT trigger the no-seek live transcode stream, which
 * would freeze/restart playback. Batman (x265/10bit) still auto-switches.
 *
 * Two extra guards:
 *  - If playback already reached READY (heuristic cases only), this
 *    device CAN decode the file; any later error is transient and must
 *    never restart it transcoded. An explicit hard-codec stream MIME
 *    (incl. Dolby Vision) bypasses this: the decoder error itself is
 *    conclusive proof, READY or not.
 *  - The real video MIME from the stream beats filename guessing:
 *    video/avc (H.264) never switches; hevc/av01/vp9 may. The filename
 *    heuristic is only a fallback before tracks are known.
 */
private fun shouldAutoTranscode(
    error: PlaybackException,
    fileName: String,
    url: String,
    videoMime: String = "",
    reachedReady: Boolean = false
): Boolean {
    // Explicit hard-codec stream MIME (HEVC/AV1/VP9/Dolby Vision): a
    // decoder error here is conclusive - this device cannot decode the
    // stream - even if STATE_READY was briefly reached (audio up, video
    // decoder dying on frame one) or the MIME is "video/dolby-vision"
    // (which previously vetoed the filename heuristic entirely, e.g.
    // Street Fighter 2160p H.265 DV on the TV: hardMime missed DV, the
    // non-blank-MIME veto fired, and auto-transcode never happened).
    val hardMime = videoMime == MimeTypes.VIDEO_H265 || videoMime == MimeTypes.VIDEO_AV1 ||
        videoMime == MimeTypes.VIDEO_VP9 || videoMime.contains("dolby", ignoreCase = true)
    if (!hardMime) {
        if (reachedReady) return false
        if (videoMime.isNotBlank()) return false
        if (isNativeH264(fileName, url, videoMime)) return false
        val name = (fileName + " " + url).lowercase()
        val looksLikeHardCodec = name.contains("x265") || name.contains("hevc") || name.contains("h265") ||
            name.contains("10bit") || name.contains("10-bit") || name.contains("hi10") ||
            name.contains("av01") || name.contains(" av1") || name.contains(".av1") ||
            name.contains("vp9") || name.contains("vp09") || name.contains("hdr10") ||
            name.contains("main10") || name.contains("hev1") || name.contains("hvc1") ||
            name.contains("dovi") || name.contains("dolby vision")
        if (!looksLikeHardCodec) return false
    }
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
 * True when the video should ALWAYS go through the server transcode
 * up front (at track discovery, before any decoder error): every
 * non-H.264 codec. H.264 (video/avc) is the one format every phone/TV
 * decodes natively and is never forced. Everything else - HEVC (incl.
 * Dolby Vision / Main10, whose MKV track MIME and missing codec
 * string often hide the profile from onTracksChanged), AV1, VP9, or a
 * blank MIME with a hard-codec filename - converts to H.264/AAC on
 * the phone, which plays correctly everywhere this setup reaches.
 * Devices that could decode HEVC natively trade a little quality/CPU
 * for certainty; that is the requested behaviour for this setup. The
 * error gate (shouldAutoTranscode) remains as the safety net for
 * anything missed here (blank MIME + plain filename, audio failures).
 */
private fun shouldProactivelyTranscode(format: Format, fileName: String, url: String): Boolean {
    val mime = format.sampleMimeType.orEmpty()
    if (mime == MimeTypes.VIDEO_H264) return false
    if (mime.isNotBlank()) return true
    // MIME unknown yet (rare): filename heuristic, mirrors the gate.
    val name = (fileName + " " + url).lowercase()
    if (name.contains("x264") || name.contains("h264") || name.contains("avc1")) return false
    return name.contains("x265") || name.contains("hevc") || name.contains("h265") ||
        name.contains("10bit") || name.contains("10-bit") || name.contains("hi10") ||
        name.contains("av01") || name.contains(" av1") || name.contains(".av1") ||
        name.contains("vp9") || name.contains("vp09") || name.contains("hdr10") ||
        name.contains("main10") || name.contains("dovi") || name.contains("dolby vision") ||
        name.contains("2160p")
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
private fun compatibleStreamUrl(url: String, resumeMs: Long, maxWidth: Int): String {
    val base = if (url.contains(":8100/")) url.replaceFirst(":8100/", ":8000/") else url
    val sep = if (base.contains("?")) "&" else "?"
    val start = if (resumeMs > 0) "&start=$resumeMs" else ""
    // Server scales the re-encode to fit this device: phones get a
    // cheaper 720p encode (smoother, less phone/server load), TVs
    // keep up to 1080p.
    return base + sep + "tr=1&w=$maxWidth" + start
}

/**
 * Single-active-player registry: only one ExoPlayer may stream at a
 * time across the whole app. Claiming a slot releases the previous
 * player first, so opening a new title (or an Up Next episode) closes
 * the old stream — LAN sockets and server transcode slots included —
 * instead of letting two instances overlap.
 */
private object ActivePlayerRegistry {
    @Volatile private var current: ExoPlayer? = null
    @Volatile private var owner: Any? = null

    @Synchronized
    fun claim(player: ExoPlayer, token: Any) {
        val prev = current
        if (prev != null && prev !== player && owner !== token) {
            runCatching { prev.release() }
        }
        current = player
        owner = token
    }

    @Synchronized
    fun release(player: ExoPlayer, token: Any) {
        if (current === player && owner === token) {
            current = null
            owner = null
        }
    }
}

/** Human-readable failure text for the error panel, by Media3 errorCode. */
private fun friendlyPlayerError(error: PlaybackException): String {
    return when (error.errorCode) {
        in 1001..1004 -> "The file couldn't be read. It may be incomplete or damaged — try re-downloading it, or play the compatible stream."
        2001 -> "The server returned an error. Check that the phone library server is running, then tap Retry."
        2002, 2003 -> "Couldn't reach the library server. Check the connection and that the server is running, then tap Retry — playback resumes where it stopped."
        2004 -> "The server sent something unexpected instead of video. Tap Retry to try again."
        in 3001..3004 -> "This device can't decode this video format. Play the compatible stream below to re-encode it on the server."
        in 4001..4004 -> "Playback failed while rendering. Tap Retry to resume."
        else -> "Playback failed (error ${error.errorCode}). Tap Retry to resume where it stopped."
    }
}

/**
 * Offline playback on the phone host: if a library file downloaded by
 * the autodownloader exists in the shared library folder
 * (/storage/emulated/0/FlameTV), return it so the player can open it
 * directly with file:// - no media server, no Wi-Fi, no LAN hairpin.
 * Play-now stream URLs (/stream/...) never match a library file, so
 * transient streams are unaffected. On a TV there are no local files
 * and this always returns null (server playback as before).
 */
private fun localLibraryFile(url: String, fileName: String): File? {
    val roots = listOf(File("/storage/emulated/0/FlameTV"), File("/sdcard/FlameTV"))
    val rel = runCatching {
        URLDecoder.decode(Uri.parse(url).path.orEmpty().trimStart('/'), "UTF-8")
    }.getOrDefault("")
    val names = LinkedHashSet<String>()
    if (fileName.isNotBlank()) names += fileName
    if (rel.isNotBlank()) {
        names += rel
        names += rel.substringAfterLast('/')
    }

    fun resolveInRoot(rootFile: File, name: String): File? {
        val clean = name.trim().trimStart('/')
        if (clean.isBlank()) return null
        for (candidate in listOf(File(rootFile, clean), File(rootFile, clean.substringAfterLast('/')))) {
            val c = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
            val rootPath = rootFile.path + File.separator
            if (c.path.startsWith(rootPath) && c.isFile && c.length() > 0) return c
        }
        return null
    }

    // Prefer a pre-converted compatible copy when present (same folder).
    for (root in roots) {
        val rootFile = runCatching { root.canonicalFile }.getOrNull() ?: continue
        val rootPath = rootFile.path + File.separator
        for (name in names) {
            val clean = name.trim().trimStart('/')
            if (clean.isBlank()) continue
            val base = clean.substringAfterLast('/').substringBeforeLast('.', clean.substringAfterLast('/'))
            val compat = "$base.compatible.mp4"
            val hit = resolveInRoot(rootFile, compat)
                ?: rootFile.listFiles()?.firstOrNull {
                    it.isFile && it.length() > 0 && it.name.equals(compat, ignoreCase = true)
                }
            if (hit != null) {
                val c = runCatching { hit.canonicalFile }.getOrNull() ?: hit
                if (c.path.startsWith(rootPath)) return c
            }
        }
    }

    for (root in roots) {
        val rootFile = runCatching { root.canonicalFile }.getOrNull() ?: continue
        val rootPath = rootFile.path + File.separator
        for (name in names) {
            val hit = resolveInRoot(rootFile, name)
            if (hit != null) return hit
        }
        // Last resort: case-insensitive basename match in root (handles
        // URL/name mismatches from different server encodings).
        val base = (fileName.ifBlank { rel.substringAfterLast('/') }).trim()
        if (base.isNotBlank()) {
            val match = rootFile.listFiles()?.firstOrNull {
                it.isFile && it.length() > 0 && it.name.equals(base, ignoreCase = true)
            }
            if (match != null) {
                val c = runCatching { match.canonicalFile }.getOrNull() ?: match
                if (c.path.startsWith(rootPath)) return c
            }
        }
    }
    // Absolute file:// or plain path already pointing at an existing file.
    val direct = runCatching {
        val p = Uri.parse(url).path?.takeIf { url.startsWith("file://") }
        if (p != null) File(p) else null
    }.getOrNull()
    if (direct != null && direct.isFile && direct.length() > 0) return direct
    return null
}

/** One selectable audio track in the language dropdown. */
private data class AudioTrackOption(
    val index: Int,
    val label: String,
    val language: String,
    val selected: Boolean
)

/** "English (2)" style label for a track with an ISO language tag. */
private fun audioTrackLabel(language: String?, displayNumber: Int): String {
    val name = language?.takeIf { it.isNotBlank() }?.let { tag ->
        runCatching { Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH) }
            .getOrNull()?.takeIf { it.isNotBlank() && it != tag } ?: tag
    }
    return if (name.isNullOrBlank()) "Track $displayNumber" else "$name ($displayNumber)"
}

/**
 * Full-screen Media3/ExoPlayer streaming straight from the LAN HTTP/WebDAV URL.
 * HTTP Range requests give instant seeking; video bytes are never cached on the Onn box.
 *
 * D-pad: Left/Right = seek -/+10s, Up = audio-language dropdown, Down = cycle subtitles/off,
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
    val streamState by viewModel.streamStatus.collectAsState()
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
    // Only one playback instance may be active at a time (any title):
    // creating a player claims the registry slot and releases the
    // previous player first, so two streams can never overlap.
    val instanceToken = remember { Any() }
    // Last good position, sampled while playing; auto-recovery and the
    // Retry button resume from here instead of restarting the title.
    var lastPositionMs by remember(item.id) { mutableLongStateOf(0L) }
    // One-shot seek target applied on the next STATE_READY (after an
    // auto-retry re-prepare or a manual Retry).
    var pendingSeekMs by remember(item.id) { mutableLongStateOf(0L) }
    // Auto-recovery attempts used in the current hiccup burst; reset
    // after ~10s of healthy playback (see the sampler below).
    var autoRetryCount by remember(item.id) { mutableIntStateOf(0) }
    var healthyTicks by remember(item.id) { mutableIntStateOf(0) }
    // The exact MediaItem the player was built with, reused to
    // re-prepare after an error without losing subtitles/MIME type.
    var currentMediaItem by remember(item.id) { mutableStateOf<MediaItem?>(null) }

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
    // Transcode start offset (ms). For transcoded streams, seeking means
    // restarting ffmpeg from a new offset because the live transcode has
    // no seekable timeline.
    var transcodeStartMs by remember(item.id, startFromBeginning) { mutableLongStateOf(initialResumeMs) }
    // One-shot audio-decoder probe: on a decoder error (often the forced
    // English track is DTS/TrueHD this device cannot decode) retry once
    // with audio disabled. If that reaches READY the video codec is fine
    // and only audio is unsupported, so flip to the transcoded stream
    // (AAC sound) automatically; if it fails too, the panel shows below.
    var audioProbeDone by remember(item.id) { mutableStateOf(false) }
    var audioProbePending by remember(item.id) { mutableStateOf(false) }
    // Tracks whether auto-skip opening credits has run for this playback
    // session so it only seeks once, not on every state change.
    var autoSkipDone by remember(item.id) { mutableStateOf(false) }
    val effectiveResumeMs = if (useTranscoded) 0L else initialResumeMs
    val isTelevisionDevice = remember(context) { DeviceRole.isTelevision(context) }
    val transcodeMaxWidth = if (isTelevisionDevice) 1920 else 1280
    val streamUrl = remember(item.url, useTranscoded, transcodeStartMs, transcodeMaxWidth) {
        if (!useTranscoded) {
            // Offline-first on the phone: a downloaded torrent file in
            // the local library folder plays directly from storage.
            // Falls back to the server URL on TVs / missing files.
            localLibraryFile(item.url, item.fileName)
                ?.let { Uri.fromFile(it).toString() } ?: item.url
        } else {
            compatibleStreamUrl(item.url, transcodeStartMs, transcodeMaxWidth)
        }
    }
    val containerFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    var audioChoice by remember(item.id) { mutableIntStateOf(-1) }
    var textChoice by remember(item.id) { mutableIntStateOf(-1) }
    // Audio-language dropdown: options rebuilt from onTracksChanged. English
    // is forced once when a multi-language track list appears (the player
    // also starts with English as preferred language), then the dropdown
    // lets the viewer override it.
    var audioOptions by remember(item.id) { mutableStateOf<List<AudioTrackOption>>(emptyList()) }
    // Actual video codec MIME from the stream (e.g. "video/avc") plus
    // whether playback ever reached READY. Together they decide whether a
    // decoder error may auto-switch to the compatible transcode: never
    // for native H.264, never after successful playback started.
    var sourceVideoMime by remember(item.id) { mutableStateOf("") }
    var playbackReachedReady by remember(item.id) { mutableStateOf(false) }
    var showAudioMenu by remember(item.id) { mutableStateOf(false) }
    var englishForced by remember(item.id) { mutableStateOf(false) }
    val audioTrackRefs = remember(item.id) { mutableListOf<Pair<Tracks.Group, Int>>() }
    val retryFocus = remember { FocusRequester() }
    val transcodeFocus = remember { FocusRequester() }
    val originalFocus = remember { FocusRequester() }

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

    val player = remember(item.id, streamUrl, settings.username, startFromBeginning, useTranscoded) {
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
            .proxySelector(AppNet.proxySelector)
            .build()
        // Wrap OkHttp in DefaultDataSource: passing the OkHttp factory alone
        // makes Media3 hand it EVERY scheme, so phone-local file:// playback
        // (localLibraryFile) dies with an IO error. DefaultDataSource serves
        // file/content locally and delegates http(s) to OkHttp (auth/proxy).
        val dataSourceFactory = DefaultDataSource.Factory(
            context, OkHttpDataSource.Factory(httpClient)
        )
        ExoPlayer.Builder(context)
            // Fall back to a lower-priority (often software) decoder when
            // the primary MediaCodec fails init, instead of erroring out.
            .setRenderersFactory(
                DefaultRenderersFactory(context).setEnableDecoderFallback(true)
            )
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .setBufferDurationsMs(
                        if (useTranscoded) 30_000 else 15_000,
                        if (useTranscoded) 120_000 else 60_000,
                        if (useTranscoded) 3_000 else 1_500,
                        if (useTranscoded) 8_000 else 3_000
                    )
                    .build()
            )
            .build()
            .apply {
                // Always prefer English audio (and English text when
                // subtitles are enabled) for multi-language files - many
                // rips put Italian or another language first, which used
                // to play by default. Must be set before prepare().
                trackSelectionParameters = TrackSelectionParameters.Builder(context)
                    .setPreferredAudioLanguage("en")
                    .setPreferredTextLanguage("en")
                    .build()
                val mediaBuilder = MediaItem.Builder().setUri(streamUrl)
                // Explicit container MIME type: Media3 then demuxes correctly
                // even when a server sends application/octet-stream, so MP4,
                // MKV, MOV, WebM, AVI, TS/M2TS, MPG, WMV, FLV, 3GP, OGV,
                // VOB and RMVB all play the same way.
                if (useTranscoded) {
                    // The server transcode always outputs fragmented MP4,
                    // whatever container the source file is - say so.
                    mediaBuilder.setMimeType(MimeTypes.VIDEO_MP4)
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
                    // Offline sidecar subtitles from the local library
                    // folder when present; server URL otherwise.
                    val subUri = localLibraryFile(sub, "")
                        ?.let { Uri.fromFile(it) } ?: Uri.parse(sub)
                    mediaBuilder.setSubtitleConfigurations(
                        listOf(
                            MediaItem.SubtitleConfiguration.Builder(subUri)
                                .setMimeType(mime)
                                .setLanguage("en")
                                .setLabel("External")
                                .build()
                        )
                    )
                }
                val builtItem = mediaBuilder.build()
                // Kept for error recovery: re-preparing this exact item
                // preserves subtitle configurations and MIME type.
                currentMediaItem = builtItem
                setMediaItem(builtItem)
                prepare()
                playWhenReady = true
                // No seek here: seeking before STATE_READY can be dropped
                // by the player. The resume seek happens once, on READY,
                // in the listener below.
            }
            .also { created ->
                // Single active playback: release any previous player
                // before this one starts streaming.
                ActivePlayerRegistry.claim(created, instanceToken)
                created
            }
    }

    /** Selects flattened audio track [flatIndex] (dropdown choice). */
    fun selectAudioTrack(flatIndex: Int, announce: Boolean = true) {
        val (group, idx) = audioTrackRefs.getOrNull(flatIndex) ?: return
        player.trackSelectionParameters = TrackSelectionParameters.Builder(context)
            .setPreferredAudioLanguage("en")
            .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(idx)))
            .build()
        audioChoice = flatIndex
        if (announce) {
            val label = audioOptions.getOrNull(flatIndex)?.label ?: "Track ${flatIndex + 1}"
            hint = "Audio: $label"
        }
    }

    DisposableEffect(player, effectiveResumeMs) {
        var resumeSeekDone = false
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                audioTrackRefs.clear()
                val opts = mutableListOf<AudioTrackOption>()
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_VIDEO && sourceVideoMime.isBlank()) {
                        val vfmt = group.getTrackFormat(0)
                        sourceVideoMime = vfmt.sampleMimeType.orEmpty()
                        // No proactive transcode: the server transcode (?tr=1) is
                        // live/no-seek and breaks fast-forward. Play directly like
                        // a normal file player; onPlayerError falls back to
                        // transcode only on a real decoder failure before READY.
                    }
                    if (group.type != C.TRACK_TYPE_AUDIO) continue
                    for (i in 0 until group.length) {
                        val fmt = group.getTrackFormat(i)
                        audioTrackRefs.add(group to i)
                        val flat = opts.size
                        opts.add(
                            AudioTrackOption(
                                index = flat,
                                label = audioTrackLabel(fmt.language, flat + 1),
                                language = fmt.language.orEmpty(),
                                selected = group.isTrackSelected(i)
                            )
                        )
                    }
                }
                audioOptions = opts
                // Multi-language file: always land on English first. Runs
                // once; a later manual dropdown choice is never overridden.
                if (opts.size > 1 && !englishForced) {
                    val engIndex = opts.indexOfFirst {
                        it.language.equals("en", true) ||
                            it.language.equals("eng", true) ||
                            it.label.startsWith("English", true)
                    }
                    if (engIndex >= 0) {
                        englishForced = true
                        if (!opts[engIndex].selected) {
                            selectAudioTrack(engIndex, announce = false)
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    playbackReachedReady = true
                    playbackError = ""
                    codecError = false
                    // Silent-audio probe reached READY: video decodes fine,
                    // only the audio codec is unsupported. Ask before switching
                    // to transcode (transcode is live/no-seek).
                    if (audioProbePending && !useTranscoded) {
                        audioProbePending = false
                        codecError = true
                        playbackError = "Video plays, but this audio format isn't supported on this device. Play a compatible (transcoded) stream for sound? (Seek may be limited.)"
                        player.pause()
                        return
                    }
                    // Recovery seek: after an auto-retry or manual Retry we
                    // re-prepared from scratch; jump back to where playback
                    // died instead of restarting the title. For live transcode
                    // streams (no seekable timeline) the offset is baked into
                    // transcodeStartMs, so do not seek again here.
                    if (pendingSeekMs > 0) {
                        val target = pendingSeekMs
                        pendingSeekMs = 0
                        if (!useTranscoded && (player.duration <= 0 || target < player.duration)) {
                            player.seekTo(target)
                        }
                    }
                    if (!resumeSeekDone && effectiveResumeMs > 0) {
                        resumeSeekDone = true
                        // Guard against a stale saved position past the
                        // (possibly re-downloaded) file's real duration.
                        if (!useTranscoded && (player.duration <= 0 || effectiveResumeMs < player.duration)) {
                            player.seekTo(effectiveResumeMs)
                        }
                    }
                    // Auto-skip opening credits/recap for TV episodes when
                    // enabled - only when playback starts near the top of
                    // the episode, never when resuming mid-episode.
                    // On transcode (no seek) restart from the skip offset.
                    if (!autoSkipDone && settings.autoSkipOpening && item.isTv) {
                        autoSkipDone = true
                        val resume = if (resumeSeekDone) effectiveResumeMs else 0L
                        if (resume < INTRO_RESUME_GUARD_MS) {
                            val dur = player.duration
                            val target = maxOf(resume, INTRO_MIN_SKIP_MS)
                            if (target > resume && (dur <= 0 || target < dur)) {
                                if (useTranscoded) {
                                    transcodeStartMs = target
                                    hint = "Skipping opening credits…"
                                } else {
                                    player.seekTo(target)
                                    hint = "Skipping opening credits…"
                                }
                            }
                        }
                    }
                }
                if (state == Player.STATE_ENDED && nextEpisode != null) showNext = true
            }

            override fun onPlayerError(error: PlaybackException) {
                // Remember exactly where playback died so recovery (auto
                // or manual) resumes from the same spot.
                val pos = player.currentPosition.takeIf { it > 0 } ?: lastPositionMs
                if (pos > 0) lastPositionMs = pos
                // Decoder failure on the original stream: offer transcode but
                // DO NOT auto-switch. Auto-transcoding breaks seek/fast-forward
                // (live no-seek stream) and can surprise users. Ask first via the
                // on-screen button.
                if (shouldAutoTranscode(error, item.fileName, item.url, sourceVideoMime, playbackReachedReady) && !useTranscoded) {
                    codecError = true
                    playbackError = "This device can't decode this format directly. Play a compatible (transcoded) stream instead? (Fast-forward/rewind may be limited in transcode mode.)"
                    return
                }
                // Auto-fix transport/parser hiccups: re-prepare the same
                // stream and resume from the same position. Bounded to 2
                // attempts per burst (budget reset after healthy playback).
                val retryable = error.errorCode in 2001..2004 ||
                    error.errorCode in 1001..1004
                if (retryable && autoRetryCount < 2 && currentMediaItem != null) {
                    autoRetryCount++
                    playbackError = ""
                    pendingSeekMs = pos
                    hint = "Connection hiccup — resuming…"
                    runCatching {
                        player.setMediaItem(currentMediaItem!!)
                        player.prepare()
                        player.playWhenReady = true
                    }
                    return
                }
                // Audio-decoder probe (once): most "can't decode anything"
                // failures that survive READY are an unsupported audio codec
                // (DTS/TrueHD/EAC3 on the forced-English track) killing the
                // whole player. Retry without audio; reaching READY flips to
                // the transcoded stream in the listener above, failing again
                // falls through to the panel. Video-codec failures land here
                // too and simply fail the probe, then show the panel.
                if (error.errorCode in 3001..3004 && !useTranscoded && !audioProbeDone) {
                    audioProbeDone = true
                    audioProbePending = true
                    playbackError = ""
                    hint = "Sound format unsupported by this device — retrying…"
                    runCatching {
                        player.trackSelectionParameters = TrackSelectionParameters
                            .Builder(context)
                            .setPreferredAudioLanguage("en")
                            .setPreferredTextLanguage("en")
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                            .build()
                        currentMediaItem?.let { player.setMediaItem(it) }
                        player.prepare()
                        player.playWhenReady = true
                    }
                    return
                }
                // Probe didn't reach READY: cancel any pending flip so a
                // later manual Retry/original choice can't bounce the
                // player back into the transcoded stream unexpectedly.
                audioProbePending = false
                // Retries exhausted (or not retryable): show a classified,
                // actionable message instead of a raw exception string.
                playbackError = friendlyPlayerError(error)
                // Offer the manual compatible stream on ANY decoder error,
                // including after READY (e.g. an audio codec that only fails
                // when its track is actually selected): the button is manual,
                // so showing it can never force a transcode unasked, and
                // hiding it after READY left users with a dead panel and no
                // way forward.
                codecError = !useTranscoded &&
                    (error.errorCode in 3001..3004 || isCodecError(error))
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
            ActivePlayerRegistry.release(player, instanceToken)
            player.release()
        }
    }

    // Auto-save progress every 10 seconds while playing.
    LaunchedEffect(player, useTranscoded, transcodeStartMs) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            if (!transient && player.isPlaying && player.duration > 0) {
                val pos = if (useTranscoded) transcodeStartMs + player.currentPosition else player.currentPosition
                val dur = if (useTranscoded) 0L else player.duration
                viewModel.saveProgress(item.id, pos, dur)
            }
        }
    }

    // Sample the playhead every 2s so auto-recovery resumes from the
    // exact spot playback died at; ~10s of healthy playback resets the
    // auto-retry budget for the next hiccup.
    LaunchedEffect(player, useTranscoded, transcodeStartMs) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            if (player.isPlaying && player.currentPosition > 0) {
                lastPositionMs = if (useTranscoded) transcodeStartMs + player.currentPosition else player.currentPosition
                if (++healthyTicks >= 5) {
                    healthyTicks = 0
                    autoRetryCount = 0
                }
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

    // When the error panel appears, move remote focus onto its buttons.
    // Without this, focus stays on the video surface (which swallows
    // D-pad keys), so the transcode/retry buttons could not be reached
    // from a TV remote.
    LaunchedEffect(playbackError, codecError, useTranscoded) {
        if (playbackError.isNotBlank()) {
            val target = when {
                codecError && !useTranscoded -> transcodeFocus
                useTranscoded -> originalFocus
                else -> retryFocus
            }
            runCatching { target.requestFocus() }
        }
    }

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
                // While the error panel or the audio dropdown is up, let
                // key events go to the focused button/menu item instead of
                // seeking/cycling underneath them.
                if (playbackError.isNotBlank() || showAudioMenu) {
                    false
                } else when (event.key) {
                    Key.DirectionLeft -> {
                        if (useTranscoded) {
                            val currentAbs = if (player.currentPosition > 0) transcodeStartMs + player.currentPosition else lastPositionMs
                            val target = (currentAbs - 10_000L).coerceAtLeast(0L)
                            lastPositionMs = target
                            transcodeStartMs = target
                            hint = "-10s"
                        } else {
                            player.seekBack(); hint = "-10s"
                        }
                        true
                    }
                    Key.DirectionRight -> {
                        if (useTranscoded) {
                            val currentAbs = if (player.currentPosition > 0) transcodeStartMs + player.currentPosition else lastPositionMs
                            val target = (currentAbs + 10_000L).coerceAtLeast(0L)
                            lastPositionMs = target
                            transcodeStartMs = target
                            hint = "+10s"
                        } else {
                            player.seekForward(); hint = "+10s"
                        }
                        true
                    }
                    Key.DirectionUp -> {
                        // Audio language dropdown (cycling never worked
                        // reliably through the video surface, so Up now
                        // opens the menu instead).
                        if (audioOptions.size > 1) {
                            showAudioMenu = true
                        } else {
                            hint = "Only one audio track"
                        }
                        true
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
            // stays black. While an error panel is shown the controller is
            // hidden and the surface unfocusable so remote focus can land
            // on the panel buttons.
            update = { view ->
                view.player = player
                val panelOpen = playbackError.isNotBlank()
                view.useController = !panelOpen
                view.isFocusable = !panelOpen
            },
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

        // Stream-type label for transient (host-streamed) playback, so the
        // viewer can tell a temporary magnet stream from a saved library
        // file on both phone and TV. Library-file playback (non-transient)
        // needs no chip.
        if (transient) {
            val chipLabel = streamState?.label?.takeIf { it.isNotBlank() }
                ?: if (streamState?.kind == "library") {
                    "Library file · saved on phone"
                } else {
                    "Magnet stream · temporary (auto-deletes)"
                }
            Box(
                Modifier.align(Alignment.TopStart).padding(16.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    "⚡ $chipLabel",
                    color = Color.White, fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // Audio-language dropdown, shown whenever the file has more than one
        // audio track. D-pad Up opens it on TV; tap opens it on the phone.
        // English is already preselected (see onTracksChanged / preferred
        // language), this only overrides it.
        if (audioOptions.size > 1 && playbackError.isBlank()) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(16.dp)
            ) {
                Button(
                    onClick = { showAudioMenu = true },
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.Black.copy(alpha = 0.65f),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.tvActivate { showAudioMenu = true }
                ) {
                    val current = audioOptions.firstOrNull { it.selected }?.label
                        ?: "Audio"
                    Text("🌐 $current ▾", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                DropdownMenu(
                    expanded = showAudioMenu,
                    onDismissRequest = { showAudioMenu = false }
                ) {
                    audioOptions.forEach { option ->
                        DropdownMenuItem(
                            text = {
                                Text((if (option.selected) "✓ " else "") + option.label)
                            },
                            onClick = {
                                selectAudioTrack(option.index)
                                showAudioMenu = false
                            }
                        )
                    }
                }
            }
        }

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
                    "Tap Retry to resume from where it stopped.",
                    color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Button(
                    onClick = {
                        playbackError = ""
                        autoRetryCount = 0
                        pendingSeekMs = lastPositionMs
                        runCatching {
                            currentMediaItem?.let { player.setMediaItem(it) }
                            player.prepare()
                            player.playWhenReady = true
                        }
                    },
                    shape = RoundedCornerShape(8),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
                    modifier = Modifier.padding(top = 16.dp).focusRequester(retryFocus).tvActivate {
                        playbackError = ""
                        autoRetryCount = 0
                        pendingSeekMs = lastPositionMs
                        runCatching {
                            currentMediaItem?.let { player.setMediaItem(it) }
                            player.prepare()
                            player.playWhenReady = true
                        }
                    }
                ) { Text("↺  Retry", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                if (codecError && !useTranscoded) {
                    Text(
                        "This device's video decoder can't play this file's codec. " +
                            "The compatible stream re-encodes it on the phone server as H.264 " +
                            "(scaled to fit this device). Seeking/fast-forward works by restarting from the chosen position.",
                        color = Color(0xFFB3B3B3), fontSize = 13.sp,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    Button(
                        onClick = {
                            transcodeStartMs = lastPositionMs
                            useTranscoded = true
                            codecError = false
                            playbackError = ""
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        modifier = Modifier.padding(top = 12.dp).focusRequester(transcodeFocus).tvActivate {
                            transcodeStartMs = lastPositionMs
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
                            pendingSeekMs = lastPositionMs
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        modifier = Modifier.padding(top = 12.dp).focusRequester(originalFocus).tvActivate {
                            useTranscoded = false
                            codecError = false
                            playbackError = ""
                            pendingSeekMs = lastPositionMs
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
