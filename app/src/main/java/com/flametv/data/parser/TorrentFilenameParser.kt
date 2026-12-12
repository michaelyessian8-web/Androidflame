package com.flametv.data.parser

/**
 * Cleans torrent / scene filenames and extracts:
 *  "Severance.S02E01.1080p.WEB-DL.x265.mkv" -> (Severance, null, 2, 1)
 *  "The.Matrix.1999.2160p.BluRay.x265.mkv"  -> (The Matrix, 1999, null, null)
 */
data class ParsedFileName(
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val isTv: Boolean = false
)

object TorrentFilenameParser {

    private val videoExtensions = listOf(".mkv", ".mp4", ".avi", ".mov", ".webm", ".m4v", ".ts", ".m2ts")
    fun isVideoFile(name: String): Boolean =
        videoExtensions.any { name.lowercase().endsWith(it) }

    fun isSubtitleFile(name: String): Boolean =
        listOf(".srt", ".vtt", ".ass", ".ssa").any { name.lowercase().endsWith(it) }

    // S02E01, S2E1, Season 2 Episode 1, 2x01, S02E01E02 (first ep)
    private val sxxExx = Regex("""(?i)\bS(\d{1,2})E(\d{1,3})(?:E\d{1,3})?""")
    private val seasonEpisodeWords = Regex("""(?i)\bSeason[._ ](\d{1,2})[._ ]Episode[._ ](\d{1,3})""")
    private val nxnn = Regex("""(?i)\b(\d{1,2})x(\d{1,3})\b""")
    private val seasonOnly = Regex("""(?i)\bSeason[._ ](\d{1,2})\b""")
    private val yearRegex = Regex("""(?<!\d)(18[0-9]{2}|19[0-9]{2}|20[0-2][0-9])(?!\d)""")

    private val junkTokens = listOf(
        "2160p", "1080p", "720p", "480p", "4k", "uhd", "hdr", "hdr10", "hdr10+", "dolby vision", "dv",
        "web-dl", "webdl", "web", "webr", "webrip", "bluray", "blu-ray", "brrip", "bdrip", "bd25", "bd50",
        "x264", "h.264", "h264", "x265", "h.265", "h265", "hevc", "avc", "xvid", "divx",
        "aac", "ac3", "eac3", "dts", "dd5", "ddp5", "truehd", "atmos", "flac", "mp3",
        "proper", "repack", "internal", "limited", "extended", "remux", "amzn", "nf", "hulu", "dsnp",
        "ita", "eng", "multi", "subbed", "dubbed", "req", "rare", "rargb", "yify", "yts", "rarbg",
        "ettv", "killers", "galaxyrg", "amzn", "webrip", "hdrip", "dvdrip", "hdtv", "pdtv", "scr",
        "retail", "ppv", "vc-1", "10bit", "60fps", "imax", "theatrical", "directors cut", "unrated"
    )
    private val junkRegex = junkTokens
        .sortedByDescending { it.length }
        .joinToString("|") { Regex.escape(it).replace("\\ ", "[._ \\-]") }
        .let { Regex("(?i)(?<![A-Za-z0-9])($it)(?![A-Za-z0-9])") }

    fun parse(rawFileName: String): ParsedFileName {
        var name = rawFileName.substringAfterLast('/').substringAfterLast('\\')
        // Strip extension
        val dot = name.lastIndexOf('.')
        if (dot > 0) name = name.substring(0, dot)

        var season: Int? = null
        var episode: Int? = null
        var cutIndex = name.length

        fun takeMatch(m: MatchResult?) {
            if (m != null) {
                season = m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
                cutIndex = m.range.first
            }
        }
        takeMatch(sxxExx.find(name))
        if (season == null) takeMatch(seasonEpisodeWords.find(name))
        if (season == null) {
            // Guard nxnn against resolutions like 1920x1080
            val candidate = nxnn.findAll(name).firstOrNull {
                val s = it.groupValues[1].toInt(); val e = it.groupValues[2].toInt()
                s in 0..30 && e in 0..999 && name.getOrNull(it.range.first - 1)?.isDigit() != true
            }
            if (candidate != null) takeMatch(candidate)
        }
        if (season == null) {
            seasonOnly.find(name)?.let {
                season = it.groupValues[1].toIntOrNull(); episode = 1; cutIndex = it.range.first
            }
        }

        val head = if (cutIndex < name.length) name.substring(0, cutIndex) else name
        // Year is usually in the head (before SxxExx) or just after the title for movies.
        val searchArea = if (season != null) head else name
        val yearMatch = yearRegex.find(searchArea.substringAfterLast(" - ")) ?: yearRegex.find(head)
        val year = yearMatch?.groupValues?.get(1)?.toIntOrNull()

        var title = head
        if (season == null && yearMatch != null) {
            // Movie: cut at the year so "Inception 2010 1080p..." -> "Inception"
            val rel = title.indexOf(yearMatch.value)
            if (rel > 0) title = title.substring(0, rel)
        }
        title = junkRegex.replace(title, " ")
        title = title.replace(Regex("(?i)(?<![A-Za-z0-9])(?:19[0-9]{2}|20[0-2][0-9])(?![A-Za-z0-9])"), " ")
        title = title.replace('_', ' ').replace('.', ' ').replace('-', ' ')
        title = title.replace(Regex("""[\[\](){}]+"""), " ")
        title = title.replace(Regex("""\s+"""), " ").trim().trim('-', '.', ' ')
        if (title.isBlank()) title = rawFileName.substringBeforeLast('.')

        return ParsedFileName(
            title = title,
            year = year,
            season = season,
            episode = episode,
            isTv = season != null
        )
    }
}
