package com.flametv.ui.screen

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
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
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.okhttp.OkHttpDataSource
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
import kotlin.math.roundToInt
import java.util.concurrent.TimeUnit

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
    startFromBeginning: Boolean = false
) {
    val context = LocalContext.current
    val all by viewModel.allItems.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val item = remember(all, itemId) { all.firstOrNull { it.id == itemId } }

    if (item == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("Loading…", color = Color.White, fontSize = 18.sp)
        }
        return
    }

    val nextEpisode = remember(all, item) { nextEpisodeAfter(all, item) }
    var showNext by remember(item.id) { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    var playbackError by remember(item.id, startFromBeginning) { mutableStateOf("") }
    // Last known position to resume from, captured once for this playback
    // session. Finished items report 0 (see MediaItemEntity.resumePositionMs),
    // as does an explicit Restart. Later progress saves must not move it.
    val initialResumeMs = remember(item.id, item.url, startFromBeginning) {
        if (startFromBeginning) 0L else item.resumePositionMs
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

    val player = remember(item.id, item.url, settings.username, startFromBeginning) {
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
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
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
            .apply {
                val mediaBuilder = MediaItem.Builder().setUri(item.url)
                // Explicit container MIME type: Media3 then demuxes correctly
                // even when a server sends application/octet-stream, so MP4,
                // MKV, MOV, WebM, AVI, TS/M2TS, MPG, WMV, FLV, 3GP, OGV,
                // VOB and RMVB all play the same way.
                com.flametv.data.parser.TorrentFilenameParser
                    .mimeTypeForFile(item.fileName.ifBlank { item.url })
                    ?.let { mediaBuilder.setMimeType(it) }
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

    DisposableEffect(player, initialResumeMs) {
        var resumeSeekDone = false
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    playbackError = ""
                    if (!resumeSeekDone && initialResumeMs > 0) {
                        resumeSeekDone = true
                        // Guard against a stale saved position past the
                        // (possibly re-downloaded) file's real duration.
                        if (player.duration <= 0 || initialResumeMs < player.duration) {
                            player.seekTo(initialResumeMs)
                        }
                    }
                }
                if (state == Player.STATE_ENDED && nextEpisode != null) showNext = true
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                playbackError = error.message ?: "Playback error (code ${error.errorCode})"
            }
        }
        player.addListener(listener)
        onDispose {
            runCatching {
                if (player.duration > 0) {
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
            if (player.isPlaying && player.duration > 0) {
                viewModel.saveProgress(item.id, player.currentPosition, player.duration)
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
