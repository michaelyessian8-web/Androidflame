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
import com.flametv.server.ServiceDiscovery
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

    fun saveSettings(settings: ServerSettings) {
        viewModelScope.launch { preferences.save(settings) }
    }

    fun syncVirtualFolder(settings: ServerSettings) {
        if (_isSyncing.value) return
        viewModelScope.launch {
            _isSyncing.value = true
            try {
                preferences.save(settings)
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
            if (saved.serverUrl.isBlank()) {
                val found = ServiceDiscovery.discover(getApplication())
                val url = found ?: "http://127.0.0.1:${MediaServerService.PORT}"
                _syncStatus.value = "Auto-discovered FlameTV server at $url"
                val withUrl = saved.copy(serverUrl = url)
                preferences.save(withUrl)
                syncVirtualFolder(withUrl)
            } else {
                syncVirtualFolder(saved)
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
