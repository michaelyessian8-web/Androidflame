package com.flametv.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.flametv.data.database.FlameDatabase
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.repository.MediaRepository
import com.flametv.data.repository.PreferencesRepository
import com.flametv.data.repository.ServerSettings
import com.flametv.server.MediaServerService
import com.flametv.server.ServerAuth
import com.flametv.server.ServiceDiscovery
import com.flametv.update.ReleaseInfo
import com.flametv.update.UpdateChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class LibraryViewModel(application: Application) : AndroidViewModel(application) {

    private val database = FlameDatabase.get(application)
    private val repository = MediaRepository(database.mediaItemDao())
    private val preferences = PreferencesRepository(application)

    val settings: StateFlow<ServerSettings> = preferences.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ServerSettings())

    val allItems: StateFlow<List<MediaItemEntity>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val continueWatching: StateFlow<List<MediaItemEntity>> = repository.observeContinueWatching()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recentlyAdded: StateFlow<List<MediaItemEntity>> = repository.observeRecentlyAdded()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val movies: StateFlow<List<MediaItemEntity>> = repository.observeMovies()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val episodes: StateFlow<List<MediaItemEntity>> = repository.observeEpisodes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _syncStatus = MutableStateFlow("Not synced yet.")
    val syncStatus: StateFlow<String> = _syncStatus
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing

    private val _latestRelease = MutableStateFlow<ReleaseInfo?>(null)
    val latestRelease: StateFlow<ReleaseInfo?> = _latestRelease

    private val _updateProgress = MutableStateFlow<Float?>(null)
    val updateProgress: StateFlow<Float?> = _updateProgress

    private val _updateStatus = MutableStateFlow("")
    val updateStatus: StateFlow<String> = _updateStatus

    /** True when the downloaded APK cannot install over this build because it
     *  was signed with a different key (the one-time v1.2.x → v1.3.0 move). */
    private val _updateNeedsReinstall = MutableStateFlow(false)
    val updateNeedsReinstall: StateFlow<Boolean> = _updateNeedsReinstall

    @Volatile
    private var lastUpdateCheckAt = 0L

    @Volatile
    private var lastDiscoveryAt = 0L

    fun saveSettings(settings: ServerSettings) {
        viewModelScope.launch {
            preferences.save(settings)
            // Restart the built-in server so a just-changed server
            // password (or clearing it) takes effect immediately,
            // including what its mDNS advertisement exposes.
            val app = getApplication<Application>()
            if (preferences.hostServerEnabled.first()) {
                MediaServerService.stop(app)
                MediaServerService.start(app)
            }
        }
    }

    /** Persists the optional TMDB key as soon as it is edited, so a choice
     *  made in Server Setup survives leaving the screen, app restarts and
     *  in-app updates. Never restarts the built-in server. */
    fun saveTmdbKey(key: String) {
        viewModelScope.launch {
            val current = preferences.settings.first()
            if (current.tmdbApiKey != key.trim()) {
                preferences.save(current.copy(tmdbApiKey = key.trim()), mirrorForHosting = false)
            }
        }
    }

    /** Start/Stop the built-in server and remember the choice permanently. */
    fun setHostServerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setHostServerEnabled(enabled)
            val app = getApplication<Application>()
            if (enabled) MediaServerService.start(app) else MediaServerService.stop(app)
        }
    }

    suspend fun hostServerEnabled(): Boolean = preferences.hostServerEnabled.first()

    /** One sync attempt. Returns the indexed count; throws on failure. */
    private suspend fun performSync(settings: ServerSettings, mirrorForHosting: Boolean): Int {
        preferences.save(settings, mirrorForHosting = mirrorForHosting)
        val count = repository.syncVirtualFolder(
            serverUrl = settings.serverUrl,
            username = settings.username,
            password = settings.password,
            tmdbApiKey = settings.tmdbApiKey,
            onProgress = { _syncStatus.value = it }
        )
        _syncStatus.value = "Done - indexed $count file(s) from ${settings.serverUrl}"
        return count
    }

    fun syncVirtualFolder(settings: ServerSettings, mirrorForHosting: Boolean = true) {
        if (_isSyncing.value) return
        viewModelScope.launch {
            _isSyncing.value = true
            try {
                performSync(settings, mirrorForHosting)
            } catch (e: Exception) {
                _syncStatus.value = "Sync failed: ${e.message}"
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /**
     * Zero-setup sync, called on every app launch (and by the periodic
     * refresh). Self-healing:
     *  - Saved settings sync first. If that fails - or returns no videos
     *    while the library previously had some (stale IP after a DHCP
     *    change, rotated token after a phone-app reinstall) - it falls
     *    back to mDNS discovery instead of failing forever.
     *  - When discovery finds nothing, known LAN fallbacks are probed
     *    directly: the phone's Termux server on port 8000 (both its saved
     *    address and the Wi-Fi Direct/SiFi address 192.168.49.1). A TV on
     *    a SiFi-only link has no mDNS, so this is what keeps it syncing.
     *  - With no saved URL/credentials yet, discovery runs first; with
     *    nothing discovered it falls back to this device's own built-in
     *    server at 127.0.0.1 using its current credentials.
     * Discovery is throttled to once per 5 minutes so a dead server
     * doesn't spam mDNS from the every-minute refresh.
     */
    fun autoSetupAndSync() {
        if (_isSyncing.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isSyncing.value = true
            try {
                val saved = preferences.settings.first()
                checkForUpdates()
                val needsDiscovery = saved.serverUrl.isBlank() || saved.username.isBlank()
                var savedFailure: String? = null
                if (!needsDiscovery) {
                    savedFailure = try {
                        val count = performSync(saved, mirrorForHosting = false)
                        if (count > 0 || allItems.value.isEmpty()) null
                        else "server returned no videos"
                    } catch (e: Exception) {
                        e.message ?: "sync error"
                    }
                    if (savedFailure == null) return@launch
                    _syncStatus.value = "Saved server not responding - rediscovering…"
                }
                val now = System.currentTimeMillis()
                if (now - lastDiscoveryAt >= 5 * 60_000L) {
                    lastDiscoveryAt = now
                    val found = ServiceDiscovery.discover(getApplication())
                    if (found != null) {
                        // Token from mDNS TXT when the host uses one; when
                        // it doesn't (explicit host password) keep whatever
                        // credentials the user saved - they may need to add
                        // the host password in Server Setup > Advanced.
                        val withServer = if (found.password.isNotBlank()) {
                            saved.copy(
                                serverUrl = found.url,
                                username = found.username,
                                password = found.password
                            )
                        } else {
                            saved.copy(serverUrl = found.url)
                        }
                        _syncStatus.value = "Auto-discovered FlameTV server at ${found.url}"
                        val ok = runCatching { performSync(withServer, mirrorForHosting = false) }
                            .onFailure { _syncStatus.value = "Sync failed: ${it.message}" }
                            .isSuccess
                        if (ok) return@launch
                    }
                }
                // Direct fallbacks (no mDNS needed): the Termux server on the
                // phone at :8000 - reachable at the saved host and over the
                // SiFi / Wi-Fi Direct link as 192.168.49.1.
                val savedHost = runCatching { java.net.URI(saved.serverUrl).host }.getOrNull()
                val probes = buildList {
                    add("http://192.168.49.1:8000")
                    if (!savedHost.isNullOrBlank() &&
                        savedHost != "127.0.0.1" && savedHost != "localhost"
                    ) {
                        add("http://$savedHost:8000")
                    }
                }.distinct().filter { it.trimEnd('/') != saved.serverUrl.trimEnd('/') }
                for (probe in probes) {
                    val result = runCatching {
                        performSync(saved.copy(serverUrl = probe), mirrorForHosting = false)
                    }
                    if (result.isSuccess && result.getOrDefault(0) > 0) {
                        _syncStatus.value = "Connected via $probe"
                        return@launch
                    }
                }
                val ownUrl = "http://127.0.0.1:${MediaServerService.PORT}"
                if (saved.serverUrl.isBlank() || saved.serverUrl == ownUrl) {
                    // No other server answered (or we saved our own
                    // loopback but its token rotated): use this device's
                    // built-in server with its CURRENT credentials.
                    val own = ServerAuth.credentials(getApplication())
                    val withOwn = saved.copy(
                        serverUrl = ownUrl,
                        username = own.first,
                        password = own.second
                    )
                    runCatching { performSync(withOwn, mirrorForHosting = false) }
                        .onFailure { _syncStatus.value = "Sync failed: ${it.message}" }
                    return@launch
                }
                if (savedFailure != null) {
                    _syncStatus.value = "Sync failed: $savedFailure " +
                        "(no library server answered - is the phone server running?)"
                    return@launch
                }
                // URL saved, no credentials yet, nothing discovered
                // (e.g. the Termux fallback server on port 8000): sync as saved.
                runCatching { performSync(saved, mirrorForHosting = false) }
                    .onFailure { _syncStatus.value = "Sync failed: ${it.message}" }
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /**
     * Checks GitHub Releases for a newer FlameTV than the installed version.
     * Automatic calls are throttled to once per 6 hours (per process), so the
     * every-minute library refresh never hammers the GitHub API. Manual calls
     * from Server Setup force a fresh check.
     */
    fun checkForUpdates(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUpdateCheckAt < 6 * 60 * 60 * 1000L) return
        lastUpdateCheckAt = now
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val info = UpdateChecker.fetchLatest()
                val app = getApplication<Application>()
                val current = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
                if (info != null && UpdateChecker.isNewer(info.tagName, current)) {
                    _latestRelease.value = info
                    _updateStatus.value = "Update ${info.tagName} is available."
                } else if (force) {
                    _updateStatus.value = "FlameTV is up to date (installed version $current)."
                }
            } catch (e: Exception) {
                if (force) _updateStatus.value = "Update check failed: ${e.message}"
            }
        }
    }

    /** Downloads the update APK in the background, then opens the installer. */
    fun downloadAndInstallUpdate(release: ReleaseInfo) {
        val app = getApplication<Application>()
        if (!UpdateChecker.canInstall(app)) {
            _updateStatus.value = "Allow installs for FlameTV in system Settings, then tap Update again."
            UpdateChecker.openInstallPermissionSettings(app)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _updateProgress.value = 0f
            _updateNeedsReinstall.value = false
            try {
                val apk = UpdateChecker.downloadApk(app, release) { p ->
                    _updateProgress.value = p
                }
                _updateProgress.value = null
                if (!UpdateChecker.hasMatchingSigner(app, apk)) {
                    // Older FlameTV builds were signed with one-off CI keys,
                    // so Android cannot install over them. This is a one-time
                    // step: after the new key is installed, every later
                    // update installs in place automatically. Keep the dialog
                    // open so the explanation is actually read.
                    _updateNeedsReinstall.value = true
                    _updateStatus.value =
                        "One-time step: this update switches FlameTV to its permanent " +
                            "signing key. Uninstall the old FlameTV, then install the new " +
                            "APK from ${app.getString(com.flametv.R.string.app_name)}'s " +
                            "download page (http://<phone-ip>:8000/download) or GitHub " +
                            "Releases. All updates after that install in place."
                    return@launch
                }
                _updateStatus.value = "Downloaded ${release.tagName} - confirm Install to finish updating."
                UpdateChecker.install(app, apk)
            } catch (e: Exception) {
                _updateProgress.value = null
                _updateStatus.value = "Update download failed: ${e.message}"
            }
        }
    }

    fun saveProgress(id: Int, positionMs: Long, durationMs: Long) {
        viewModelScope.launch { repository.saveProgress(id, positionMs, durationMs) }
    }

    suspend fun getById(id: Int): MediaItemEntity? = repository.getById(id)
}

/** Episodes of one show, numerically sorted - the grouping used by TV-detail + Next Episode. */
fun episodesForShow(items: List<MediaItemEntity>, anyEpisode: MediaItemEntity): List<MediaItemEntity> =
    items.filter { it.isTv && it.showKey == anyEpisode.showKey }
        .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

fun nextEpisodeAfter(items: List<MediaItemEntity>, current: MediaItemEntity): MediaItemEntity? {
    val eps = episodesForShow(items, current)
    val idx = eps.indexOfFirst { it.id == current.id }
    return eps.getOrNull(idx + 1)
}

/** Movies + one representative (first episode) per show - for TV Shows rail / search results. */
fun groupedShows(items: List<MediaItemEntity>): List<MediaItemEntity> =
    items.filter { it.isTv }.groupBy { it.showKey }
        .values.map { group -> group.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 })).first() }
        .sortedBy { it.title.lowercase() }
