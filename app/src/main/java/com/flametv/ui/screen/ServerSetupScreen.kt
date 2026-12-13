package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.data.repository.ServerSettings
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.isCompactWidth
import com.flametv.ui.pagePadding
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.TextSecondary

/**
 * Virtual Folder / Server Setup - D-pad accessible.
 * Focus fields with the remote; the TV on-screen keyboard appears for typing.
 * The free LAN server (Termux/Linux) is started outside the app - see README.
 */
@Composable
fun ServerSetupScreen(viewModel: LibraryViewModel) {
    val saved by viewModel.settings.collectAsState()
    val status by viewModel.syncStatus.collectAsState()
    val syncing by viewModel.isSyncing.collectAsState()

    var serverUrl by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var tmdbKey by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }

    LaunchedEffect(saved) {
        if (!loaded) {
            serverUrl = saved.serverUrl
            username = saved.username
            password = saved.password
            tmdbKey = saved.tmdbApiKey
            loaded = true
        }
    }

    fun current() = ServerSettings(serverUrl, username, password, tmdbKey)

    val pagePad = pagePadding()
    val endPad = if (isCompactWidth()) pagePad else 220.dp

    Column(
        Modifier.fillMaxSize().background(BackgroundBlack)
            .verticalScroll(rememberScrollState())
            .padding(start = pagePad, end = endPad, top = 36.dp, bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Virtual Folder / Server Setup", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(
            "Point FlameTV at your free Termux/Linux media server (HTTP/WebDAV on your Wi-Fi). " +
                "Videos stream directly - nothing is downloaded to this box.",
            color = TextSecondary, fontSize = 15.sp, lineHeight = 22.sp
        )

        ServerField(
            label = "Server URL",
            value = serverUrl,
            onChange = { serverUrl = it },
            placeholder = "http://192.168.1.20:8000"
        )
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
            ServerField(
                label = "Username (optional)", value = username,
                onChange = { username = it }, placeholder = "Optional", modifier = Modifier.weight(1f)
            )
            ServerField(
                label = "Password (optional)", value = password,
                onChange = { password = it }, placeholder = "Optional", password = true,
                modifier = Modifier.weight(1f)
            )
        }
        ServerField(
            label = "TMDB API Key (free, themoviedb.org)",
            value = tmdbKey,
            onChange = { tmdbKey = it },
            placeholder = "Paste your free TMDB API key for posters/episode art"
        )

        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(
                onClick = { viewModel.saveSettings(current()) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(50.dp)
            ) { Text("Save Settings", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

            Button(
                onClick = { viewModel.syncVirtualFolder(current()) },
                enabled = !syncing,
                colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                modifier = Modifier.height(50.dp)
            ) {
                Text(if (syncing) "Syncing…" else "Sync Virtual Folder", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }

        Text(status, color = Color(0xFF8BC34A), fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))

        Text(
            "Start the free server on Termux/Linux:\n" +
                "mkdir -p ~/torrents && cd ~/torrents\n" +
                "python3 -m http.server 8000   (or: rclone serve webdav ~/torrents --addr :8080)\n" +
                "Drop .mkv/.mp4 files into ~/torrents, keep phones on the same Wi-Fi, then Sync.",
            color = TextSecondary, fontSize = 13.sp, lineHeight = 20.sp,
            modifier = Modifier.padding(top = 16.dp)
        )
    }
}

@Composable
private fun ServerField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    password: Boolean = false,
    modifier: Modifier = Modifier
) {
    Column(modifier) {
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 6.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            placeholder = { Text(placeholder, color = TextSecondary) },
            singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = Color.White, unfocusedBorderColor = Color(0xFF555555),
                focusedContainerColor = Color(0xFF1C1C22), unfocusedContainerColor = Color(0xFF1C1C22),
                cursorColor = Color.White
            ),
            modifier = Modifier.fillMaxWidth()
        )
    }
}
