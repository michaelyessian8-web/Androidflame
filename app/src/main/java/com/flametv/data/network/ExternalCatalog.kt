package com.flametv.data.network

import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Keyless catalogue providers that sit ALONGSIDE TMDB in Discover.
 *
 * TMDB stays the primary full database; these add their own rails so more
 * titles are browsable/streamable even when TMDB results are exhausted:
 *  - YTS (movies-api.accel.li) popular movies, sorted by download count.
 *  - TVmaze shows (no key, no account).
 *
 * Provider ids are namespaced into the Int id space (YTS &gt;= 1.4e9,
 * TVmaze &gt;= 1.5e9) so they can never collide with a TMDB id. Playback
 * only needs title + year (the host resolver searches by those), so
 * streaming works exactly like a TMDB title.
 */
object ExternalCatalog {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .proxySelector(AppNet.proxySelector)
        .build()

    private fun getJson(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) FlameTV/1.4.9")
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Provider ${response.code}")
            }
            return body
        }
    }

    /** Most-downloaded YTS movies. [page] is 1-based. */
    fun ytsMovies(page: Int = 1, limit: Int = 50): List<TmdbItem> {
        val url = "https://movies-api.accel.li/api/v2/list_movies.json" +
            "?sort_by=download_count&order_by=desc&limit=$limit&page=$page"
        val root = JSONObject(getJson(url))
        val data = root.optJSONObject("data") ?: return emptyList()
        val movies: JSONArray = data.optJSONArray("movies") ?: return emptyList()
        val items = ArrayList<TmdbItem>()
        for (i in 0 until movies.length()) {
            val movie = movies.optJSONObject(i) ?: continue
            val ytsId = movie.optInt("id", 0)
            if (ytsId <= 0) continue
            val title = movie.optString("title_english").ifBlank {
                movie.optString("title")
            }
            if (title.isBlank()) continue
            val year = movie.optInt("year", 0)
            items.add(
                TmdbItem(
                    id = 1_400_000_000 + (ytsId % 100_000_000),
                    mediaType = "movie",
                    title = title,
                    overview = movie.optString("synopsis"),
                    posterPath = movie.optString("large_cover_image").ifBlank {
                        movie.optString("medium_cover_image")
                    },
                    voteAverage = movie.optDouble("rating", 0.0).toFloat(),
                    releaseDate = if (year > 0) "$year-01-01" else null
                )
            )
        }
        return items
    }

    /** TVmaze show catalogue page (250 shows/page, ascending id). */
    fun tvMazeShows(page: Int = 1): List<TmdbItem> {
        val shows = JSONArray(getJson("https://api.tvmaze.com/shows?page=$page"))
        val items = ArrayList<TmdbItem>()
        for (i in 0 until shows.length()) {
            val show = shows.optJSONObject(i) ?: continue
            val tvMazeId = show.optInt("id", 0)
            val name = show.optString("name")
            if (tvMazeId <= 0 || name.isBlank()) continue
            val image = show.optJSONObject("image")
            val summary = show.optString("summary")
                .replace(Regex("<[^>]+>"), "")
                .replace("&nbsp;", " ")
                .trim()
            items.add(
                TmdbItem(
                    id = 1_500_000_000 + (tvMazeId % 100_000_000),
                    mediaType = "tv",
                    name = name,
                    overview = summary,
                    posterPath = image?.optString("original")
                        ?.ifBlank { image.optString("medium") },
                    voteAverage = show.optJSONObject("rating")
                        ?.optDouble("average", 0.0)?.toFloat() ?: 0f,
                    firstAirDate = show.optString("premiered").ifBlank { null }
                )
            )
        }
        return items
    }
}
