package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.data.network.PrivateHosts
import com.flametv.server.AppNet
import com.flametv.server.DirectLink
import com.flametv.server.FlameServer
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.TextSecondary
import com.flametv.ui.tvActivate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Dedicated page for the TV's internet-over-the-direct-link setup:
 * live status (direct link + proxy path), an internet self-test, the
 * phone-side SOCKS5 proxy log (tail of direct_proxy.log via
 * GET /proxy-log on the phone server, with a clear button), and this
 * device's own routing decisions (the AppNet event ring).
 * Auto-refreshes the phone log every 5 s while the page is open.
 */
@Composable
fun InternetScreen(viewModel: LibraryViewModel) {
    val settings by viewModel.settings.collectAsState()
    val direct by DirectLink.state.collectAsState()
    val eventVersion by AppNet.eventVersion.collectAsState()
    val scope = rememberCoroutineScope()

    var logText by remember { mutableStateOf("Loading phone proxy log…") }
    var serverNote by remember { mutableStateOf("") }
    var testNote by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val logScroll = rememberScrollState()

    val client = remember {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .proxySelector(AppNet.proxySelector)
            .build()
    }

    suspend fun refreshLog() {
        val base = FlameServer.normalize(settings.serverUrl)
        if (base.isBlank()) {
            logText = "No phone server configured yet - connect once (Server Setup / Sync) and this log will load."
            serverNote = ""
            return
        }
        try {
            val url = "$base/proxy-log".toHttpUrlOrNull() ?: error("bad server URL: $base")
            val builder = Request.Builder().url(url)
            if (settings.username.isNotBlank() && PrivateHosts.credentialsAllowed(url)) {
                builder.header(
                    "Authorization",
                    Credentials.basic(settings.username, settings.password)
                )
            }
            val text = withContext(Dispatchers.IO) {
                client.newCall(builder.build()).execute().use { resp ->
                    check(resp.isSuccessful) { "HTTP ${resp.code}" }
                    resp.body?.string().orEmpty()
                }
            }
            val stickToBottom = !logScroll.canScrollForward
            logText = text.ifBlank { "(proxy log is empty)" }
            serverNote = "✓ phone server reachable at $base"
            if (stickToBottom) logScroll.scrollTo(logScroll.maxValue)
        } catch (e: Exception) {
            serverNote = "✗ phone server at $base unreachable: ${e.message}"
            if (logText.startsWith("Loading")) {
                logText = "(could not load the phone proxy log yet - see the status line above)"
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            refreshLog()
            delay(5_000)
        }
    }

    val proxyHost = direct.ownerAddress?.takeIf { it.isNotBlank() } ?: FlameServer.DIRECT_HOST
    val proxying = direct.groupFormed && !direct.isGroupOwner

    val onRefresh: () -> Unit = {
        scope.launch {
            busy = true
            try {
                refreshLog()
            } finally {
                busy = false
            }
        }
    }
    val onTest: () -> Unit = {
        scope.launch {
            busy = true
            testNote = "Testing internet (TMDB)…"
            try {
                val code = withContext(Dispatchers.IO) {
                    client.newCall(
                        Request.Builder().url("https://api.themoviedb.org/3/").build()
                    ).execute().use { it.code }
                }
                testNote = when {
                    proxying -> "✓ internet works - TMDB answered HTTP $code through the phone proxy"
                    direct.isGroupOwner -> "✓ internet works - TMDB answered HTTP $code (this phone's own connection)"
                    else -> "✓ internet works - TMDB answered HTTP $code via this device's network"
                }
            } catch (e: Exception) {
                testNote = "✗ internet test failed: ${e.message}" +
                    if (proxying) " - is the phone proxy running? (check the log below)" else ""
            }
            busy = false
        }
    }
    val onClear: () -> Unit = {
        scope.launch {
            busy = true
            try {
                val base = FlameServer.normalize(settings.serverUrl)
                val url = "$base/proxy-log/clear".toHttpUrlOrNull()
                if (url != null) {
                    val builder = Request.Builder().url(url)
                        .post(ByteArray(0).toRequestBody())
                    if (settings.username.isNotBlank() && PrivateHosts.credentialsAllowed(url)) {
                        builder.header(
                            "Authorization",
                            Credentials.basic(settings.username, settings.password)
                        )
                    }
                    withContext(Dispatchers.IO) {
                        client.newCall(builder.build()).execute().use { resp ->
                            check(resp.isSuccessful) { "HTTP ${resp.code}" }
                        }
                    }
                }
                testNote = "Phone proxy log cleared"
                refreshLog()
            } catch (e: Exception) {
                testNote = "✗ could not clear the phone proxy log: ${e.message}"
            }
            busy = false
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(BackgroundBlack)
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Text(
            "Internet (via phone proxy)",
            color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold
        )
        Text(
            "Direct link: " + when {
                direct.isGroupOwner -> "broadcasting ${DirectLink.GROUP_NAME} - TVs join at ${FlameServer.baseForHost(proxyHost)}"
                direct.groupFormed -> "connected to the phone at $proxyHost"
                direct.broadcasting -> "starting…"
                direct.searching -> "searching for the phone… (open the phone app / Server Setup)"
                else -> "off"
            },
            color = Color.White, fontSize = 16.sp,
            modifier = Modifier.padding(top = 14.dp)
        )
        Text(
            "Internet path: " + when {
                proxying -> "through the phone's SOCKS5 proxy at $proxyHost:${FlameServer.DIRECT_PROXY_PORT} (library traffic to the phone bypasses it)"
                direct.isGroupOwner -> "this phone serves the proxy - TVs on the direct link get internet through it"
                else -> "this device's own network (connect the direct link to ride the phone's proxy)"
            },
            color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp,
            modifier = Modifier.padding(top = 6.dp)
        )
        if (serverNote.isNotBlank()) {
            Text(
                serverNote,
                color = if (serverNote.startsWith("✓")) Color(0xFF8BC34A) else FlameRed,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        if (testNote.isNotBlank()) {
            Text(
                testNote,
                color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(top = 16.dp)
        ) {
            Button(
                onClick = onRefresh,
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = FlameRed, contentColor = Color.White
                ),
                modifier = Modifier.height(48.dp).tvActivate(onRefresh)
            ) { Text("Refresh log", fontSize = 15.sp, fontWeight = FontWeight.Bold) }
            Button(
                onClick = onTest,
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF2A2A32), contentColor = Color.White
                ),
                modifier = Modifier.height(48.dp).tvActivate(onTest)
            ) { Text("Test internet", fontSize = 15.sp, fontWeight = FontWeight.Bold) }
            Button(
                onClick = onClear,
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF2A2A32), contentColor = Color.White
                ),
                modifier = Modifier.height(48.dp).tvActivate(onClear)
            ) { Text("Clear phone log", fontSize = 15.sp, fontWeight = FontWeight.Bold) }
        }

        Text(
            "Phone proxy log",
            color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 24.dp, bottom = 8.dp)
        )
        Text(
            "Live tail of direct_proxy.log on the phone (one line per proxied connection). Auto-refreshes every 5 s.",
            color = TextSecondary, fontSize = 13.sp,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 420.dp)
                .background(Color(0xFF101018), RoundedCornerShape(8.dp))
                .border(1.dp, Color(0xFF3A3A44), RoundedCornerShape(8.dp))
                .padding(12.dp)
        ) {
            Column(Modifier.verticalScroll(logScroll)) {
                Text(
                    logText,
                    color = Color(0xFFB9E7B9),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp, lineHeight = 17.sp
                )
            }
        }

        Text(
            "This device (routing decisions)",
            color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 24.dp, bottom = 8.dp)
        )
        val events = remember(eventVersion) { AppNet.eventsSnapshot() }
        Box(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF101018), RoundedCornerShape(8.dp))
                .border(1.dp, Color(0xFF3A3A44), RoundedCornerShape(8.dp))
                .padding(12.dp)
        ) {
            Text(
                events.takeLast(40).joinToString("\n")
                    .ifBlank { "(no routing decisions yet - play something or open Discover)" },
                color = Color(0xFFB9D7F0),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp, lineHeight = 17.sp
            )
        }
    }
}
