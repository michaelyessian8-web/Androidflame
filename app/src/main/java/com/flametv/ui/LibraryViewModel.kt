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

    @Volatile
    private var lastUpdateCheckAt = 0L

    fun saveSettings(settings: ServerSettings) {
        viewModelScope.launch {
            preferences.save(settings)
            // Restart the built-in server so a just-changed server
            // password (or clearing it) takes effect immediately,
            // including what its mDNS advertisement exposes.
            val app = getApplication<Application>()
            MediaServerService.stop(app)
            MediaServerService.start(app)
        }
    }

    fun syncVirtualFolder(settings: ServerSettings, mirrorForHosting: Boolean = true) {
        if (_isSyncing.value) return
        viewModelScope.launch {
            _isSyncing.value = true
            try {
                preferences.save(settings, mirrorForHosting = mirrorForHosting)
                val count = repository.syncVirtualFolder(
                    serverUrl = settings.serverUrl,
                    username = settings.username,
                    password = settings.password,
                    tmdbApiKey = settings.tmdbApiKey,
                    onProgress = { _syncStatus.value = it }
                )
                _syncStatus.value = "Done - indexed $count file(s) from ${settings.serverUrl}"
            } catch (e: Exception) {
                _syncStatus.value = "Sync failed: ${e.message}"
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /**
     * Zero-setup first run, called on every app launch:
     *  - No saved server URL yet -> discover a FlameTV server on the Wi-Fi via
     *    mDNS (the phone hosting the library); fall back to this device's own
     *    built-in server at 127.0.0.1. The found URL is saved permanently.
     *  - Either way the index is auto-synced, so a fresh install is watchable
     *    immediately with no manual Server Setup step.
     */
    fun autoSetupAndSync() {
        if (_isSyncing.value) return
        viewModelScope.launch(Dispatchers.IO) {
            val saved = preferences.settings.first()
            checkForUpdates()
            // Discover when we have no URL yet, or no credentials yet
            // (installs from before server auth existed have a URL but
            // no token - discovery supplies it without user typing).
            val needsDiscovery = saved.serverUrl.isBlank() || saved.username.isBlank()
            if (needsDiscovery) {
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
                    syncVirtualFolder(withServer, mirrorForHosting = false)
                    return@launch
                }
                if (saved.serverUrl.isBlank()) {
                    // No other server answered: use this device's own
                    // built-in server over loopback, with its own
                    // credentials (auto-token or explicit password).
                    val own = ServerAuth.credentials(getApplication())
                    val withOwn = saved.copy(
                        serverUrl = "http://127.0.0.1:${MediaServerService.PORT}",
                        username = own.first,
                        password = own.second
                    )
                    syncVirtualFolder(withOwn, mirrorForHosting = false)
                    return@launch
                }
                // Saved URL but discovery found nothing (e.g. the
                // Termux fallback server on port 8000): sync as saved.
            }
            syncVirtualFolder(saved, mirrorForHosting = false)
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
            try {
                val apk = UpdateChecker.downloadApk(app, release) { p ->
                    _updateProgress.value = p
                }
                _updateProgress.value = null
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
