package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.flametv.automation.DeviceRole
import com.flametv.automation.DownloadRequest
import com.flametv.automation.DownloadRequests
import com.flametv.data.network.TmdbItem
import com.flametv.ui.DiscoverRow
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.SectionTitle
import com.flametv.ui.component.TvFocusCard
import com.flametv.ui.isCompactWidth
import com.flametv.ui.normalizedTitle
import com.flametv.ui.pagePadding
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.SurfaceLight
import com.flametv.ui.theme.TextSecondary

/**
 * TMDB Discover + download-request queue.
 *
 * Phone/tablet only for actions: a TV running the same APK can browse but
 * never writes a request, so it can never start a download. The phone app
 * appends to a JSONL queue in the virtual folder; the Termux helper
 * (server-tools/download_requests.py) resolves it from user-configured RSS
 * feeds or a pasted magnet and asks Transmission to download directly into
 * the virtual folder - no second copy, nothing cached on the TV.
 */
@Composable
fun DiscoverScreen(
    viewModel: LibraryViewModel,
    onOpenStream: () -> Unit = {}
) {
    val context = LocalContext.current
    val canRequest = remember(context) { DeviceRole.canManageDownloads(context) }

    val rows by viewModel.discoverRows.collectAsState()
    val searchHits by viewModel.discoverSearchResults.collectAsState()
    val status by viewModel.discoverStatus.collectAsState()
    val loading by viewModel.discoverLoading.collectAsState()
    val requested by viewModel.requestedKeys.collectAsState()
    val requestStates by viewModel.requestStates.collectAsState()
    val message by viewModel.requestMessage.collectAsState()
    val library by viewModel.allItems.collectAsState()
    val moreAvailable by viewModel.discoverMoreAvailable.collectAsState()
    val stream by viewModel.streamStatus.collectAsState()
    val streamMessage by viewModel.streamMessage.collectAsState()

    var query by remember { mutableStateOf("") }
    var magnetTitle by remember { mutableStateOf("") }
    var magnetLink by remember { mutableStateOf("") }
    var queuePath by remember { mutableStateOf("FlameTV/.requests") }

    LaunchedEffect(Unit) {
        queuePath = runCatching {
            DownloadRequests.queueDir(context).absolutePath
        }.getOrDefault("FlameTV/.requests")
        viewModel.refreshRequestQueue()
        viewModel.loadDiscover()
        // The helper updates status.json as it matches/downloads; refresh the
        // badges while Discover stays open so progress is visible.
        while (true) {
            kotlinx.coroutines.delay(10_000)
            viewModel.refreshRequestQueue()
        }
    }

    // As soon as the host reports the stream ready, open the player. The
    // player talks to the same host, so this works identically on phone/TV.
    LaunchedEffect(stream?.ready, stream?.id, stream?.path) {
        val ready = stream
        if (ready?.ready == true && !ready.path.isNullOrBlank()) {
            onOpenStream()
        }
    }

    val libraryIds = remember(library) {
        library.mapNotNull { it.tmdbId }.toSet()
    }
    val libraryTitles = remember(library) {
        library.map { normalizedTitle(it.title) }.toSet()
    }

    val pagePad = pagePadding()
    val cardWidth = if (isCompactWidth()) 132.dp else 148.dp

    LazyColumn(
        Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(bottom = 44.dp)
    ) {
        item {
            Column(Modifier.padding(start = pagePad, end = pagePad, top = 32.dp)) {
                Text(
                    "Discover", color = Color.White, fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    if (canRequest) {
                        "Browse the full TMDB catalogue. Tap “⚡ Stream now” to watch a magnet " +
                            "stream instantly - nothing is saved on this device or the TV, " +
                            "the temporary copy deletes itself afterwards. Tap a poster " +
                            "to queue a permanent download instead."
                    } else {
                        "Browse the full TMDB catalogue and tap “⚡ Stream now” (magnet) to " +
                            "stream through the phone. Nothing is stored on this device. " +
                            "Permanent downloads are queued from the phone app."
                    },
                    color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }

        // Phone-side automation panel --------------------------------------
        if (canRequest) {
            item {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(start = pagePad, end = pagePad, top = 18.dp)
                        .background(SurfaceDark, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Download queue (phone automation)",
                        color = Color.White, fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "${requested.size} request(s) · $queuePath",
                        color = Color(0xFF8BC34A), fontSize = 13.sp
                    )
                    if (queuePath.contains("/Android/data/")) {
                        Text(
                            "Grant “all files access” in Server Setup so the Termux " +
                                "helper can read this queue. Without it the queue stays " +
                                "private to the app and nothing can download.",
                            color = Color(0xFFFFB74D), fontSize = 13.sp, lineHeight = 19.sp
                        )
                    }
                    Text(
                        "The Termux helper (server-tools/download_requests.py) " +
                            "matches a request against the RSS feeds you configure, " +
                            "or uses a link pasted below, and downloads straight " +
                            "into the virtual folder so no duplicate copy fills " +
                            "the device. Full-disk-storage setups can point " +
                            "FLAMETV_MEDIA_DIR at an SD card or network mount.",
                        color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
                    )
                    if (message.isNotBlank()) {
                        Text(message, color = Color.White, fontSize = 13.sp)
                    }
                    OutlinedTextField(
                        value = magnetTitle,
                        onValueChange = { magnetTitle = it },
                        placeholder = { Text("Title (optional)", color = TextSecondary) },
                        singleLine = true,
                        colors = discoverFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = magnetLink,
                        onValueChange = { magnetLink = it },
                        placeholder = { Text("magnet:?… or https://…/file.torrent", color = TextSecondary) },
                        singleLine = true,
                        colors = discoverFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { viewModel.requestMagnet(magnetTitle, magnetLink) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FlameRed, contentColor = Color.White
                        ),
                        modifier = Modifier.height(46.dp)
                            .tvActivate { viewModel.requestMagnet(magnetTitle, magnetLink) }
                    ) {
                        Text(
                            "Add magnet / torrent link",
                            fontSize = 14.sp, fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // TMDB search --------------------------------------------------------
        item {
            Column(
                Modifier.padding(start = pagePad, end = pagePad, top = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Search TMDB…", color = TextSecondary) },
                        singleLine = true,
                        colors = discoverFieldColors(),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { viewModel.searchTmdb(query) },
                        enabled = !loading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A32), contentColor = Color.White
                        ),
                        modifier = Modifier.height(52.dp)
                            .tvActivate { if (!loading) viewModel.searchTmdb(query) }
                    ) { Text("Search", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (status.isNotBlank()) {
                    Text(status, color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
        }

        // Play-now buffering state. The host is downloading sequentially; this
        // panel shows how close the first playable buffer is and can cancel.
        val activeStream = stream
        if (activeStream != null && !activeStream.ready &&
            activeStream.state != "stopped" && !activeStream.failed
        ) {
            item {
                Column(
                    Modifier.padding(start = pagePad, end = pagePad, top = 14.dp)
                        .fillMaxWidth()
                        .background(Color(0xFF1C1C22), RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Preparing “${activeStream.title}”…",
                        color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                    )
                    val fraction = activeStream.progress.coerceIn(0f, 1f)
                    if (activeStream.progress > 0f) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    Text(
                        activeStream.detail.ifBlank { "Buffering…" },
                        color = TextSecondary, fontSize = 12.sp, lineHeight = 18.sp
                    )
                    Text(
                        activeStream.label.ifBlank {
                            if (activeStream.kind == "library") {
                                "Library file · saved on phone"
                            } else {
                                "Magnet stream · temporary — nothing saved"
                            }
                        },
                        color = Color(0xFFFFCC80), fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (activeStream.freeBytes > 0 && activeStream.budgetBytes > 0) {
                        Text(
                            "Phone storage: %.1f GiB free \u00b7 a new stream may use up to %.1f GiB".format(
                                activeStream.freeBytes / 1073741824.0,
                                activeStream.budgetBytes / 1073741824.0
                            ),
                            color = TextSecondary, fontSize = 12.sp, lineHeight = 18.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { viewModel.cancelStream() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF3A3A44), contentColor = Color.White
                            ),
                            modifier = Modifier.tvActivate { viewModel.cancelStream() }
                        ) { Text("Cancel", fontSize = 12.sp) }
                    }
                }
            }
        }
        if (streamMessage.isNotBlank()) {
            item {
                Text(
                    streamMessage,
                    color = Color(0xFFFF8A80), fontSize = 13.sp, lineHeight = 19.sp,
                    modifier = Modifier.padding(start = pagePad, end = pagePad, top = 12.dp)
                )
            }
        }

        if (searchHits.isNotEmpty()) {
            item { SectionTitle("TMDB Search Results") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(searchHits, key = { "search-${it.id}" }) { item ->
                        val mediaType = item.mediaType.ifBlank {
                            if (item.name != null && item.title == null) "tv" else "movie"
                        }
                        val key = DownloadRequest.keyFor(mediaType, item.id)
                        // A TV title that is already on disk must not show
                        // IN LIBRARY just because the first episode matches
                        // its show title; only the tmdbId ever gates movies.
                        val inLibrary = when (mediaType) {
                            "tv" -> item.id in libraryIds
                            else -> item.id in libraryIds ||
                                normalizedTitle(item.displayTitle) in libraryTitles
                        }
                        TmdbRequestCard(
                            item = item,
                            width = cardWidth,
                            inLibrary = inLibrary,
                            requestState = if (key in requested) {
                                requestStates[key] ?: "queued"
                            } else null,
                            canRequest = canRequest,
                            onRequest = { viewModel.requestTitle(item, mediaType) },
                            onPlay = { viewModel.playNow(item, mediaType) }
                        )
                    }
                }
            }
        }

        rows.forEach { row ->
            item { SectionTitle(row.title) }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(row.items, key = { "${row.title}-${it.id}" }) { item ->
                        val key = DownloadRequest.keyFor(row.mediaType, item.id)
                        TmdbRequestCard(
                            item = item,
                            width = cardWidth,
                            inLibrary = item.id in libraryIds ||
                                normalizedTitle(item.displayTitle) in libraryTitles,
                            requestState = if (key in requested) {
                                requestStates[key] ?: "queued"
                            } else null,
                            canRequest = canRequest,
                            onRequest = { viewModel.requestTitle(item, row.mediaType) },
                            onPlay = { viewModel.playNow(item, row.mediaType) }
                        )
                    }
                }
            }
        }

        // Load the next page of the full TMDB catalogue so every title is
        // browsable (and streamable) on both phone and TV.
        if (moreAvailable) {
            item {
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = pagePad, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Button(
                        onClick = { viewModel.loadMoreDiscover() },
                        enabled = !loading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A32), contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate {
                            if (!loading) viewModel.loadMoreDiscover()
                        }
                    ) { Text("Load more titles", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }

        if (rows.isEmpty() && searchHits.isEmpty() && !loading) {
            item {
                Box(
                    Modifier.fillMaxWidth().height(220.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Nothing loaded yet. Add a TMDB key in Server Setup, " +
                            "then reopen Discover.",
                        color = TextSecondary, fontSize = 15.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun TmdbRequestCard(
    item: TmdbItem,
    width: androidx.compose.ui.unit.Dp,
    inLibrary: Boolean,
    requestState: String?,
    canRequest: Boolean,
    onRequest: () -> Unit,
    onPlay: () -> Unit
) {
    // Poster tap queues a permanent download on the phone, but on a TV (which
    // cannot manage downloads) the same tap means "play now".
    val actionable = canRequest && !inLibrary && requestState == null
    Column(Modifier.width(width)) {
        TvFocusCard(
            modifier = Modifier.height(width * 1.5f).fillMaxWidth(),
            onClick = { if (canRequest) { if (actionable) onRequest() } else onPlay() }
        ) { _ ->
            Box(Modifier.fillMaxSize()) {
                val image = item.posterUrl()
                if (image.isNotBlank()) {
                    AsyncImage(
                        model = image,
                        contentDescription = item.displayTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))
                        )
                    )
                    Text(
                        item.displayTitle.take(2).uppercase(),
                        color = FlameRed, fontSize = 34.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                val badge = when {
                    inLibrary -> "IN LIBRARY"
                    requestState != null -> requestStateLabel(requestState).uppercase()
                    else -> null
                }
                if (badge != null) {
                    Text(
                        badge,
                        color = Color.White, fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(
                                if (inLibrary) Color(0xFF2E7D32) else FlameRed,
                                RoundedCornerShape(4.dp)
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Text(
            item.displayTitle, color = Color.White, fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp)
        )
        Text(
            buildString {
                val year = (item.releaseDate ?: item.firstAirDate)?.take(4)
                if (!year.isNullOrBlank()) append(year)
                if (item.voteAverage > 0f) {
                    if (isNotEmpty()) append("  ")
                    append("★ %.1f".format(item.voteAverage))
                }
            },
            color = TextSecondary, fontSize = 11.sp,
            modifier = Modifier.padding(start = 2.dp)
        )
        val hint = when {
            inLibrary -> "Already in library"
            !canRequest -> "⚡ Stream now (magnet)"
            requestState != null -> requestStateLabel(requestState)
            else -> "＋ Tap to request"
        }
        Text(
            hint,
            color = if (inLibrary) Color(0xFF8BC34A) else TextSecondary,
            fontSize = 11.sp, maxLines = 1,
            modifier = Modifier.padding(start = 2.dp, top = 2.dp)
        )
        // Explicit stream action on every card so it is reachable with a
        // remote: the TV never stores the video, the phone streams it.
        Button(
            onClick = onPlay,
            colors = ButtonDefaults.buttonColors(
                containerColor = FlameRed, contentColor = Color.White
            ),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier
                .padding(top = 6.dp, start = 2.dp)
                .height(32.dp)
                .tvActivate { onPlay() }
        ) {
            Text("⚡ Stream now", fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun discoverFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White, unfocusedTextColor = Color.White,
    focusedBorderColor = Color.White, unfocusedBorderColor = Color(0xFF555555),
    focusedContainerColor = Color(0xFF1C1C22),
    unfocusedContainerColor = Color(0xFF1C1C22),
    cursorColor = Color.White
)

private fun requestStateLabel(state: String): String = when (state) {
    "queued" -> "Queued ✓"
    "matched" -> "Matched ✓"
    "downloading" -> "Downloading…"
    "downloaded" -> "Ready ✓"
    "duplicate" -> "Already queued ✓"
    "no-source" -> "Waiting for source"
    "blocked" -> "Phone only"
    "error" -> "Retry from phone"
    else -> state.replaceFirstChar { it.uppercase() }
}
