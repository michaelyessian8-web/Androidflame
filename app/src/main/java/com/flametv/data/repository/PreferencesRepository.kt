package com.flametv.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "flametv_prefs")

data class ServerSettings(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val tmdbApiKey: String = ""
)

/** Persists server URL/credentials + TMDB key in DataStore Preferences (tiny, no video data). */
class PreferencesRepository(context: Context) {
    private val store = context.applicationContext.dataStore

    companion object {
        private val SERVER_URL = stringPreferencesKey("server_url")
        private val USERNAME = stringPreferencesKey("username")
        private val PASSWORD = stringPreferencesKey("password")
        private val TMDB_KEY = stringPreferencesKey("tmdb_api_key")
    }

    val settings: Flow<ServerSettings> = store.data.map { p ->
        ServerSettings(
            serverUrl = p[SERVER_URL] ?: "",
            username = p[USERNAME] ?: "",
            password = p[PASSWORD] ?: "",
            tmdbApiKey = p[TMDB_KEY] ?: ""
        )
    }

    suspend fun save(settings: ServerSettings) {
        store.edit { p ->
            p[SERVER_URL] = settings.serverUrl.trim()
            p[USERNAME] = settings.username.trim()
            p[PASSWORD] = settings.password
            p[TMDB_KEY] = settings.tmdbApiKey.trim()
        }
    }
}
