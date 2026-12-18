package com.flametv.ui.screen

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import com.flametv.ui.screen.VlcPlaybackSession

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
 * Single-active-player registry: only one VLC player may stream at a
 * time across the whole app. Claiming a slot releases the previous
 * player first, so opening a new title (or an Up Next episode) closes
 * the old stream — LAN sockets and player slots included —
 * instead of letting two instances overlap.
 */
private object ActiveVlcPlayerRegistry {
    @Volatile private var current: VlcPlaybackSession? = null
    @Volatile private var owner: Any? = null

    @Synchronized
    fun claim(session: VlcPlaybackSession, token: Any) {
        val prev = current
        if (prev != null && prev !== session && owner !== token) {
            runCatching { prev.release() }
        }
        current = session
        owner = token
    }

    @Synchronized
    fun release(session: VlcPlaybackSession, token: Any) {
        if (current === session && owner === token) {
            current = null
            owner = null
        }
    }
}

/** Human-readable failure text for the error panel. */
private fun friendlyPlaybackError(error: String): String {
    return when {
        error.contains("error code 2001") -> "The server returned an error. Check that the phone library server is running, then tap Retry."
        error.contains("error code 2002") || error.contains("error code 2003") -> "Couldn't reach the library server. Check the connection and that the server is running, then tap Retry — playback resumes where it stopped."
        error.contains("error code 2004") -> "The server sent something unexpected instead of video. Tap Retry to try again."
        error.contains("error code 1001") || error.contains("error code 1002") ||
            error.contains("error code 1003") || error.contains("error code 1004") -> "The file couldn't be read. It may be incomplete or damaged — try re-downloading it, then tap Retry."
        error.contains("error code 3001") || error.contains("error code 3002") ||
            error.contains("error code 3003") || error.contains("error code 3004") -> "This device can't decode this video format. Tap Convert & play H.264 to re-encode it on disk, or open in an external player."
        else -> "Playback failed. Tap Retry to resume where it stopped."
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

/**"English (2)" style label for a track with an ISO language tag. */
private fun audioTrackLabel(language: String?, displayNumber: Int): String {
    val name = language?.takeIf { it.isNotBlank() }?.let { tag ->
        runCatching { Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH) }
            .getOrNull()?.takeIf { it.isNotBlank() && it != tag } ?: tag
    }
    return if (name.isNullOrBlank()) "Track $displayNumber" else "$name ($displayNumber)"
}

/**
 * Full-screen VLC/LibVLC streaming from the LAN HTTP/WebDAV URL or local file.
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
    // User-requested on-demand conversion: triggers conversion to H.264/AAC copy
    // in the same folder (using server-tools/convert_incompatible_videos.sh)
    var convertRequested by remember(item.id) { mutableStateOf(false) }
    // User-requested VLC fallback playback (in-app LibVLC decoder fallback)
    var vlcActive by remember(item.id) { mutableStateOf(false) }
    // Last error shown in the error panel.
    var playbackError by remember(item.id) { mutableStateOf("") }
    // Whether the audio language dropdown is open.
    var showAudioMenu by remember { mutableStateOf(false) }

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

    // ---- VLC Playback Session ----
    val vlcTextureView = remember { TextureView(context) }
    val vlcSession by remember(item.id) { mutableStateOf<VlcPlaybackSession?>(null) }
    val instanceToken = remember { Any() }

    // Stream URL: offline-first on the phone, falls back to server URL on TVs.
    val streamUrl = remember(item.url, item.fileName) {
        localLibraryFile(item.url, item.fileName)
            ?.let { Uri.fromFile(it).toString() } ?: item.url
    }

    // Create/recreate session when streamUrl changes or first time
    LaunchedEffect(streamUrl, startFromBeginning) {
        // Release any previous session first
        vlcSession?.release()
        ActiveVlcPlayerRegistry.release(vlcSession!!, instanceToken)
        vlcSession = null

        // Create new VLC session with our TextureView
        vlcSession = VlcPlaybackSession(context, vlcTextureView)

        // Set up callbacks
        vlcSession?.setOnPositionChanged { currentMs, durationMs ->
            // Update last known position for resume/seek
            lastPositionMs = currentMs
            healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
            if (healthyTicks >= 5) {
                healthyTicks = 0
                autoRetryCount = 0
            }
        }

        vlcSession?.setOnStateChanged { isPlaying ->
            // State change handling
        }

        vlcSession?.setOnError { errorMsg ->
            playbackError = errorMsg
        }

        vlcSession?.setOnTracksChanged { audioOpts, subOpts ->
            // Track list available for dropdown
        }

        // Prepare and start playback
        vlcSession?.prepare(streamUrl)
        vlcSession?.play()
        ActiveVlcPlayerRegistry.claim(vlcSession!!, instanceToken)
    }

    // When vlcActive becomes true, re-prepare with VLC instead of ExoPlayer
    LaunchedEffect(vlcActive) {
        if (vlcActive) {
            vlcSession?.release()
            ActiveVlcPlayerRegistry.release(vlcSession!!, instanceToken)
            vlcSession = null

            vlcSession = VlcPlaybackSession(context, vlcTextureView)
            vlcSession?.setOnPositionChanged { currentMs, durationMs ->
                lastPositionMs = currentMs
                healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
                if (healthyTicks >= 5) {
                    healthyTicks = 0
                    autoRetryCount = 0
                }
            }
            vlcSession?.setOnStateChanged { isPlaying ->
                // State change
            }
            vlcSession?.setOnError { errorMsg ->
                playbackError = errorMsg
            }
            vlcSession?.setOnTracksChanged { audioOpts, subOpts ->
                // Update track dropdown
            }
            vlcSession?.prepare(streamUrl)
            vlcSession?.play()
            ActiveVlcPlayerRegistry.claim(vlcSession!!, instanceToken)
        }
    }

    // Release VLC session when vlcActive becomes false or screen is disposed
    DisposableEffect(vlcActive) {
        onDispose {
            vlcSession?.release()
            vlcSession = null
        }
    }

    // Sample the playhead every 2s so auto-recovery resumes from the
    // exact spot playback died at; ~10s of healthy playback resets the
    // auto-retry budget for the next hiccup.
    LaunchedEffect(vlcSession) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            if (vlcSession?.isPlaying() == true && vlcSession?.getCurrentPosition() > 0) {
                lastPositionMs = vlcSession.getCurrentPosition()
                if (++healthyTicks >= 5) {
                    healthyTicks = 0
                    autoRetryCount = 0
                }
            }
        }
    } catch (_: CancellationException) {
        // effect cancelled, ignore
    }

    // Auto-save progress every 10 seconds while playing.
    LaunchedEffect(vlcSession) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            if (vlcSession?.isPlaying() == true && vlcSession?.getDuration() > 0) {
                viewModel.saveProgress(item.id, vlcSession?.getCurrentPosition(), vlcSession?.getDuration())
            }
        }
    } catch (_: CancellationException) {
        // effect cancelled, ignore
    }

    // Show the Up Next card as the closing credits start (last ~2 min),
    // instead of waiting for playback to fully end.
    LaunchedEffect(vlcSession) {
        while (true) {
            kotlinx.coroutines.delay(5_000)
            if (nextEpisode != null && vlcSession?.getDuration() > 0 && !showNext) {
                val dur = vlcSession.getDuration()
                val remaining = dur - vlcSession.getCurrentPosition()
                if (remaining in 0..CREDITS_WINDOW_MS) showNext = true
            }
        }
    } catch (_: CancellationException) {
        // effect cancelled, ignore
    }

    // When the error panel appears, move remote focus onto its buttons.
    LaunchedEffect(playbackError) {
        if (playbackError.isNotBlank()) {
            runCatching { retryFocus.requestFocus() }
        }
    }

    // Audio-language dropdown: options rebuilt from onTracksChanged.
    var audioOptions by remember(item.id) { mutableStateOf<List<AudioTrackOption>>(emptyList()) }

    // Container focus for initial focus
    val containerFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val convertFocus = remember { FocusRequester() }
    val externalFocus = remember { FocusRequester() }

    // Key event handling for D-pad/remote navigation
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(containerFocus)
            .onKeyEvent { event ->
                // While the error panel is up, let key events go to
                // focused button instead of seeking underneath.
                if (playbackError.isNotBlank()) {
                    false
                } else when (event.key) {
                    Key.DirectionLeft -> {
                        // Seek back 10s via VLC
                        val currentPos = vlcSession?.getCurrentPosition() ?: 0L
                        vlcSession?.seekTo((currentPos - 10_000).coerceAtLeast(0))
                        hint = "-10s"; true
                    }
                    Key.DirectionRight -> {
                        // Seek forward 10s via VLC
                        val currentPos = vlcSession?.getCurrentPosition() ?: 0L
                        vlcSession?.seekTo(currentPos + 10_000)
                        hint = "+10s"; true
                    }
                    Key.DirectionUp -> {
                        // Audio language dropdown
                        if (audioOptions.size > 1) {
                            showAudioMenu = true
                        } else {
                            hint = "Only one audio track"
                        }
                        true
                    }
                    Key.DirectionDown -> {
                        // Subtitle track cycling not yet wired for VLC primary
                        hint = "Subtitle tracks: use VLC to cycle"; true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (vlcSession?.isPlaying() == true) vlcSession.pause() else vlcSession.play()
                        true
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
        // Video surface: VLC TextureView managed by VlcPlaybackSession
        AndroidView(
            factory = { ctx -> vlcTextureView },
            modifier = Modifier.fillMaxSize()
        )

        // VLC fallback overlay (shown when vlcActive and session not ready yet)
        if (vlcActive && vlcSession?.isPlaying() != true) {
            AndroidView(
                factory = { ctx -> vlcTextureView },
                modifier = Modifier.fillMaxSize()
            )
        }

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
                                vlcSession?.setAudioTrack(option.index)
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
                    "Tap Retry to resume from where it stopped. If it still fails, you can convert to H.264/AAC or open in an external player.",
                    color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(top = 12.dp)
                ) {
                    // ▶︎ Retry direct
                    Button(
                        onClick = {
                            playbackError = ""
                            autoRetryCount = 0
                            lastPositionMs = lastPositionMs
                            runCatching {
                                vlcSession?.seekTo(lastPositionMs)
                                vlcSession?.play()
                            }
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
                        modifier = Modifier.focusRequester(retryFocus).tvActivate {
                            playbackError = ""
                            autoRetryCount = 0
                            lastPositionMs = lastPositionMs
                            runCatching {
                                vlcSession?.seekTo(lastPositionMs)
                                vlcSession?.play()
                            }
                        }
                    ) { Text("↺  Retry", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

                    // 🔧 Convert & play compatible copy
                    Button(
                        onClick = {
                            playbackError = ""
                            convertRequested = true
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2196F3), contentColor = Color.White),
                        modifier = Modifier.focusFocuser(convertFocus).tvActivate {
                            playbackError = ""
                            convertRequested = true
                        }
                    ) { Text("🔧  Convert & play H.264", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

                    // ▶︎ Play with VLC (in-app LibVLC decoder fallback)
                    Button(
                        onClick = {
                            playbackError = ""
                            vlcActive = true
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6200EE), contentColor = Color.White),
                        modifier = Modifier.focusRequester(externalFocus).tvActivate {
                            playbackError = ""
                            vlcActive = true
                        }
                    ) { Text("📟  Play with VLC", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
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
                        viewModel.saveProgress(item.id, lastPositionMs, vlcSession?.getDuration() ?: 0)
                        onPlayNext(nextEpisode.id)
                    },
                    shape = RoundedCornerShape(8),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
                    modifier = Modifier.focusRequester(nextFocus).padding(top = 14.dp)
                        .tvActivate {
                            viewModel.saveProgress(item.id, lastPositionMs, vlcSession?.getDuration() ?: 0)
                            onPlayNext(nextEpisode.id)
                        }
                ) { Text("▶  Next Episode", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                Text("Press Back to return to details", color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp))
            }
        }
    }
}

/** Select flattened audio track [flatIndex] (dropdown choice). */
private fun selectAudioTrack(flatIndex: Int, announce: Boolean = true) {
    // Audio track selection handled via VlcPlaybackSession.setAudioTrack()
    // when VLC is primary. This is kept for backward compatibility.
    vlcSession?.setAudioTrack(flatIndex)
}