package music.tune.android

import java.util.Locale

private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")

internal fun normalizeSearchText(text: String): String =
    text.lowercase(Locale.ROOT).replace('ё', 'е').replace(NON_ALNUM, " ").trim()

/** Searches downloaded tracks locally by title, artist, and album name. */
internal fun searchDownloadedTracks(
    query: String,
    downloaded: List<Track>,
    filterType: String = "all",
): SearchResults {
    val cleanQuery = normalizeSearchText(query)
    val tokens = cleanQuery.split(' ').filter(String::isNotBlank)
    if (tokens.isEmpty() || downloaded.isEmpty()) {
        return SearchResults(emptyList(), emptyList(), hasMore = false)
    }

    val matched = downloaded.mapNotNull { track ->
        val titleNorm = normalizeSearchText(track.title)
        val artistNorm = normalizeSearchText(track.artistText)
        val albumNorm = normalizeSearchText(track.album?.title.orEmpty())
        val haystack = "$titleNorm $artistNorm $albumNorm"
        if (!tokens.all { it in haystack }) return@mapNotNull null

        var score = 0
        if (titleNorm == cleanQuery || artistNorm == cleanQuery) score += 100
        if (titleNorm.startsWith(cleanQuery) || artistNorm.startsWith(cleanQuery)) score += 40
        if (cleanQuery in titleNorm) score += 25
        if (cleanQuery in artistNorm) score += 20
        score += tokens.count { it in titleNorm } * 5
        track to score
    }.sortedByDescending { it.second }.map { it.first }

    val matchingArtists = matched.flatMap { it.artists }
        .filter { it.title.isNotBlank() }
        .distinctBy { it.id.ifBlank { it.title.lowercase(Locale.ROOT) } }
        .filter { artist ->
            val norm = normalizeSearchText(artist.title)
            tokens.all { it in norm }
        }

    val matchingAlbums = matched.mapNotNull { it.album }
        .filter { it.title.isNotBlank() }
        .distinctBy { it.key }
        .filter { album ->
            val norm = normalizeSearchText("${album.title} ${album.subtitle}")
            tokens.all { it in norm }
        }

    return when (filterType) {
        "downloaded", "track" -> SearchResults(matched, emptyList(), hasMore = false)
        "artist" -> SearchResults(emptyList(), matchingArtists, hasMore = false)
        "album" -> SearchResults(emptyList(), matchingAlbums, hasMore = false)
        "podcast" -> SearchResults(
            matched.filter { it.isPodcastEpisode },
            matchingAlbums.filter { it.isPodcast },
            hasMore = false,
        )
        "playlist" -> SearchResults(emptyList(), emptyList(), hasMore = false)
        else -> SearchResults(matched, matchingArtists + matchingAlbums, hasMore = false)
    }
}
