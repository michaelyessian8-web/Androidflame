package com.flametv

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.flametv.data.database.MediaItemEntity
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.screen.DetailsScreen
import com.flametv.ui.screen.HomeScreen
import com.flametv.ui.screen.LibraryScreen
import com.flametv.ui.screen.PlayerScreen
import com.flametv.ui.screen.SearchScreen
import com.flametv.ui.screen.ServerSetupScreen
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.FlameTVTheme
import com.flametv.ui.theme.SurfaceDark
import com.flametv.server.MediaServerService
import com.flametv.ui.theme.TextSecondary

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            FlameTVTheme {
                FlameTvApp()
            }
        }
    }
}

private data class RailDestination(val route: String, val label: String, val glyph: String)

private val railDestinations = listOf(
    RailDestination("search", "Search", "⌕"),
    RailDestination("home", "Home", "⌂"),
    RailDestination("movies", "Movies", "▦"),
    RailDestination("tv", "TV Shows", "▤"),
    RailDestination("settings", "Server Setup", "⚙")
)

@Composable
private fun FlameTvApp() {
    val navController = rememberNavController()
    val viewModel: LibraryViewModel = viewModel()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: "home"
    val isPlayer = currentRoute.startsWith("player")
    val isDetails = currentRoute.startsWith("details")

    val latestRelease by viewModel.latestRelease.collectAsState()
    val updateProgress by viewModel.updateProgress.collectAsState()
    var dismissedUpdateTag by remember { mutableStateOf<String?>(null) }

    // Start this device's built-in media server (best-effort on TVs, where it
    // serves an empty folder and does not advertise) and run zero-setup
    // auto-discovery + index sync so a fresh install works immediately.
    val serverContext = LocalContext.current
    LaunchedEffect(Unit) {
        MediaServerService.start(serverContext)
        viewModel.autoSetupAndSync()
        // Library auto-refresh: newly finished downloads appear within a
        // minute without reopening the app or visiting Server Setup.
        while (true) {
            kotlinx.coroutines.delay(60_000)
            viewModel.autoSetupAndSync()
        }
    }

    fun openDetails(item: MediaItemEntity) {
        navController.navigate("details/${item.id}") { launchSingleTop = true }
    }
    fun play(item: MediaItemEntity) {
        navController.navigate("player/${item.id}") { launchSingleTop = true }
    }

    // Adaptive chrome: side rail on TV / large / landscape windows, bottom bar on
    // compact phone windows. Recomposes automatically when a phone rotates
    // (orientation is unrestricted in the manifest; configChanges are handled).
    val configuration = LocalConfiguration.current
    val isTv = (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val largeScreen = isTv || configuration.screenWidthDp >= 600
    val onSelectDest: (String) -> Unit = { dest ->
        navController.navigate(dest) {
            popUpTo("home") { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            if (!isPlayer && largeScreen) {
                NavigationRail(currentRoute = currentRoute, onSelect = onSelectDest)
            }
            NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.weight(1f).fillMaxSize()
        ) {
            composable("home") {
                HomeScreen(viewModel = viewModel, onOpenDetails = ::openDetails, onPlay = { play(it) })
            }
            composable("search") {
                SearchScreen(viewModel = viewModel, onOpenDetails = ::openDetails)
            }
            composable("movies") {
                val movies by viewModel.movies.collectAsState()
                LibraryScreen("Movies", movies, isShows = false, onOpenDetails = ::openDetails)
            }
            composable("tv") {
                val episodes by viewModel.episodes.collectAsState()
                LibraryScreen("TV Shows", episodes, isShows = true, onOpenDetails = ::openDetails)
            }
            composable("settings") {
                ServerSetupScreen(viewModel = viewModel)
            }
            composable(
                route = "details/{itemId}",
                arguments = listOf(navArgument("itemId") { type = NavType.IntType })
            ) { entry ->
                val id = entry.arguments?.getInt("itemId") ?: 0
                DetailsScreen(viewModel = viewModel, startItemId = id, onPlay = { play(it) })
            }
            composable(
                route = "player/{itemId}",
                arguments = listOf(navArgument("itemId") { type = NavType.IntType })
            ) { entry ->
                val id = entry.arguments?.getInt("itemId") ?: 0
                PlayerScreen(
                    viewModel = viewModel,
                    itemId = id,
                    onExit = { navController.popBackStack() },
                    onPlayNext = { nextId ->
                        navController.navigate("player/$nextId") {
                            launchSingleTop = true
                            popUpTo("player/$id") { inclusive = true }
                        }
                    }
                )
            }
        }
        }
        if (!isPlayer && !largeScreen) {
            BottomNavBar(currentRoute = currentRoute, onSelect = onSelectDest)
        }
    }

    // Automatic app update: downloaded in the background from GitHub
    // Releases; only the final system Install confirmation needs a tap.
    latestRelease
        ?.takeIf { !isPlayer && dismissedUpdateTag != it.tagName }
        ?.let { release ->
            AlertDialog(
                onDismissRequest = { dismissedUpdateTag = release.tagName },
                title = { Text("FlameTV ${release.tagName} is available") },
                text = {
                    Column {
                        Text("A newer version was downloaded from the internet. Install it now? Your library settings and watch progress are kept.")
                        updateProgress?.let { p ->
                            Spacer(Modifier.height(16.dp))
                            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                            Text("Downloading update… ${(p * 100).toInt()}%")
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.downloadAndInstallUpdate(release) },
                        enabled = updateProgress == null
                    ) { Text(if (updateProgress != null) "Updating…" else "Update now") }
                },
                dismissButton = {
                    TextButton(onClick = { dismissedUpdateTag = release.tagName }) { Text("Later") }
                }
            )
        }
}

@Composable
private fun NavigationRail(currentRoute: String, onSelect: (String) -> Unit) {
    Column(
        Modifier.width(104.dp).fillMaxSize().background(Color(0xFF0E0E12))
            .padding(top = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top
    ) {
        Text("FLAME", color = FlameRed, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text("TV", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 26.dp))
        railDestinations.forEach { dest ->
            RailItem(
                glyph = dest.glyph,
                label = dest.label,
                selected = currentRoute == dest.route || (dest.route == "tv" && currentRoute.startsWith("details")),
                onClick = { onSelect(dest.route) }
            )
        }
    }
}

/** Phone portrait navigation: bottom bar (same destinations as the TV rail). */
@Composable
private fun BottomNavBar(currentRoute: String, onSelect: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF0E0E12)).padding(vertical = 6.dp)
    ) {
        railDestinations.forEach { dest ->
            val selected = currentRoute == dest.route ||
                (dest.route == "tv" && currentRoute.startsWith("details"))
            Column(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) SurfaceDark else Color.Transparent)
                    .focusable().clickable { onSelect(dest.route) }
                    .onKeyEvent { event ->
                        if (event.key == Key.DirectionCenter ||
                            event.key == Key.Enter ||
                            event.key == Key.NumPadEnter
                        ) {
                            onSelect(dest.route); true
                        } else false
                    }
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(dest.glyph, color = if (selected) Color.White else TextSecondary, fontSize = 20.sp)
                Text(
                    dest.label, color = if (selected) Color.White else TextSecondary,
                    fontSize = 10.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun RailItem(glyph: String, label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(
        Modifier.padding(vertical = 6.dp).width(92.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) SurfaceDark else Color.Transparent)
            .border(2.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(10.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable().clickable { onClick() }
            // TV remotes send Center as DirectionCenter, which plain
            // clickable does not reliably activate - handle it explicitly
            // (focus moves fine, but without this the screen never changes).
            .onKeyEvent { event ->
                if (event.key == Key.DirectionCenter ||
                    event.key == Key.Enter ||
                    event.key == Key.NumPadEnter
                ) {
                    onClick(); true
                } else false
            }
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(glyph, color = if (selected || focused) Color.White else TextSecondary, fontSize = 24.sp)
        Text(
            label,
            color = if (selected || focused) Color.White else TextSecondary,
            fontSize = 12.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 4.dp, end = 4.dp)
        )
    }
}
