/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.models.WatchEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Generates song recommendations for playlist enhancement.
 *
 * Uses YouTube Music related content to find similar songs.
 */
object PlaylistEnhancer {

    private const val TAG = "PlaylistEnhancer"
    private const val DEFAULT_RECOMMENDATION_COUNT = 30
    // Estimated unique recommendations yielded per seed song
    private const val SONGS_PER_SEED = 20
    // YouTube video IDs are 11-char base64url. Local/uploaded/Spotify tracks have
    // different ID formats and can't be used as seeds for the next() endpoint.
    private val YOUTUBE_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

    /**
     * Computes the number of seed songs to use based on the number of
     * recommendations requested.
     *
     * Uses a simple formula `ceil(requestedLimit / SONGS_PER_SEED)` to
     * scale linearly with demand: requesting more recommendations uses
     * more seeds. Has no upper cap (beyond the songs available).
     *
     * @param requestedLimit The number of recommendations requested.
     * @return The number of seeds to sample, minimum 2.
     */
    private fun computeSeedCount(requestedLimit: Int): Int {
        // Always use at least 2 seeds so even small playlists (or a limit of 0)
        // still produce recommendations. The limit only scales the seed count up.
        return kotlin.math.ceil(requestedLimit.toDouble() / SONGS_PER_SEED)
            .toInt()
            .coerceAtLeast(2)
    }

    /**
     * Get recommendations for a YouTube-based playlist using the YouTube Music API.
     *
     * The number of seed songs used scales with the requested limit
     * (see [computeSeedCount]) to ensure diverse recommendations without
     * excessive API calls.
     *
     * @param songs The songs in the playlist to generate recommendations from.
     * @param existingIds Set of song IDs already in the playlist to exclude.
     * @param limit Maximum number of recommendations to return.
     * @return List of recommended [SongItem]s.
     */
    suspend fun getYouTubeRecommendations(
        songs: List<SongItem>,
        existingIds: Set<String> = emptySet(),
        limit: Int = DEFAULT_RECOMMENDATION_COUNT,
    ): List<SongItem> = withContext(Dispatchers.IO) {
        if (songs.isEmpty()) return@withContext emptyList()

        val seedCount = computeSeedCount(limit)
        // Prefer seeds with valid YouTube video IDs. Local/uploaded/Spotify tracks
        // can't be used directly with the next() endpoint, but if the playlist is
        // entirely non-YouTube we still try them and rely on the search fallback.
        val validSeeds = songs.filter { it.id.matches(YOUTUBE_VIDEO_ID_REGEX) }
        val seeds = (validSeeds.ifEmpty { songs }).shuffled().take(seedCount)
        val seenIds = mutableSetOf<String>()
        seenIds.addAll(existingIds)
        val recommendations = mutableListOf<SongItem>()

        coroutineScope {
            seeds.map { seed ->
                async {
                    try {
                        // Primary source: the "Up next" queue returned by next().
                        // These are algorithmically personalized tracks for this seed.
                        val nextTracks = YouTube.next(WatchEndpoint(videoId = seed.id))
                            .getOrNull()?.items.orEmpty()
                        if (nextTracks.isNotEmpty()) {
                            synchronized(recommendations) {
                                for (song in nextTracks) {
                                    if (song.id.isNotEmpty() && song.id != seed.id && seenIds.add(song.id)) {
                                        recommendations.add(song)
                                    }
                                }
                            }
                            return@async
                        }

                        // Fallback: search for the song and use the results directly.
                        // Handles local/uploaded tracks whose IDs aren't valid YouTube
                        // IDs, or cases where next() returned no queue.
                        val searchQuery = buildString {
                            append(seed.title)
                            seed.artists.firstOrNull()?.name?.let { append(" $it") }
                        }
                        val songResults = YouTube.search(searchQuery, YouTube.SearchFilter.FILTER_SONG)
                            .getOrNull()?.items?.filterIsInstance<SongItem>().orEmpty()
                        if (songResults.isNotEmpty()) {
                            synchronized(recommendations) {
                                for (song in songResults) {
                                    if (song.id.isNotEmpty() && seenIds.add(song.id)) {
                                        recommendations.add(song)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed to get recommendations for seed '${seed.title}'")
                    }
                }
            }.awaitAll()
        }

        Timber.d(
            "$TAG: YouTube recommendations: ${recommendations.size} from ${seeds.size} seeds " +
                "(validSeeds=${validSeeds.size}, totalSongs=${songs.size})"
        )

        recommendations.take(limit)
    }

    /**
     * Strips structural descriptors from a title: parenthesized `(...)`, bracketed `[...]`,
     * and trailing ` - descriptor` sections. Returns the normalized lowercase form.
     */
    private fun stripTitle(title: String): String {
        return title
            .replace(Regex("""\(.*?\)"""), "")      // Remove (parenthesized descriptors)
            .replace(Regex("""\[.*?]"""), "")       // Remove [bracketed descriptors]
            .replace(Regex("""\s*-\s*.*$"""), "")   // Remove trailing " - descriptor"
            .trim()
            .lowercase()
    }

    /**
     * Deduplicate items by their title after stripping structural descriptors.
     *
     * Removes variants of the same song by disregarding parenthesized descriptors
     * like "(Sped Up)", bracketed descriptors like "[Acoustic]", and trailing
     * hyphen-separated descriptors like " - Instrumental". Keeps only the first
     * occurrence of each normalized title.
     *
     * Also accepts existing song keys (title, artist) pairs from the playlist to
     * prevent same-song-different-album duplicates from appearing as recommendations.
     * Only blocks exact (title, artist) matches — remixes with different titles
     * like "Song (Sped Up)" still get through.
     *
     * Trade-off: two different songs with the same stripped title will be merged,
     * but this prevents remix variants from flooding the recommendations.
     *
     * @param items The items to deduplicate.
     * @param titleExtractor A function that extracts the title from an item.
     * @param artistExtractor A function that extracts the primary artist name from an item.
     * @param existingSongKeys Set of (title, artist) pairs already in the playlist to exclude.
     * @return A new list with duplicate-stripped-title items removed (first occurrence kept).
     */
    fun <T> deduplicateByStrippedTitle(
        items: List<T>,
        titleExtractor: (T) -> String,
        artistExtractor: (T) -> String = { "" },
        existingSongKeys: Set<Pair<String, String>> = emptySet(),
    ): List<T> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<T>()

        for (item in items) {
            val title = stripTitle(titleExtractor(item))
            val rawTitle = titleExtractor(item).trim().lowercase()
            val artist = artistExtractor(item).trim().lowercase()

            // Skip if this exact (title, artist) is already in the playlist
            val songKey = rawTitle to artist
            if (songKey in existingSongKeys) continue

            // Skip if we've already seen this stripped title
            if (title.isEmpty() || !seen.add(title)) continue

            result.add(item)
        }

        return result
    }

    /**
     * Limit the number of songs per artist in a recommendation list.
     *
     * Uses a logarithmic formula to determine the cap:
     * `maxPerArtist = (ln(targetCount) * 1.5).roundToInt().coerceAtMost(8)`
     *
     * This scales naturally: small playlists get a lower cap, large playlists
     * get a higher cap (up to 8). Keeps recommendations diverse.
     *
     * @param items The items to filter.
     * @param targetCount The target number of recommendations (used to compute the cap).
     * @param keyExtractor A function that extracts the artist name from an item.
     * @return A new list with at most `maxPerArtist` items per artist.
     */
    fun <T> limitByArtist(
        items: List<T>,
        targetCount: Int,
        keyExtractor: (T) -> String,
    ): List<T> {
        if (items.isEmpty()) return items

        val maxPerArtist = kotlin.math.ln(targetCount.toDouble())
            .let { (it * 1.5).toInt() }
            .coerceAtMost(8)
            .coerceAtLeast(1)

        val counts = mutableMapOf<String, Int>()
        val result = mutableListOf<T>()

        for (item in items) {
            val artist = keyExtractor(item)
            val currentCount = counts[artist] ?: 0
            if (currentCount < maxPerArtist) {
                counts[artist] = currentCount + 1
                result.add(item)
            }
        }

        return result
    }

    /**
     * Scatter recommendations by artist so that songs from the same artist
     * are pushed as far apart as possible.
     *
     * Uses an ideal-spacing placement algorithm:
     * 1. Groups items by the provided key extractor (typically artist name).
     * 2. Sorts groups by size descending (largest group placed first).
     * 3. For each group, calculates ideal spacing = totalSize / groupSize.
     * 4. Places each item at the nearest unoccupied position to its ideal position.
     *
     * @param items The items to scatter.
     * @param keyExtractor A function that extracts the grouping key (e.g. artist name) from an item.
     * @return A new list with items reordered to maximize spacing between same-key items.
     */
    fun <T> scatterByArtist(
        items: List<T>,
        keyExtractor: (T) -> String,
    ): List<T> {
        if (items.size <= 2) return items

        // Group items by key
        val groups = items.groupBy { keyExtractor(it) }
            .mapValues { it.value.toMutableList() }

        // Sort groups by size descending
        val sortedGroups = groups.entries
            .sortedByDescending { it.value.size }

        val totalSize = items.size
        val result = MutableList<T?>(totalSize) { null }
        val occupied = BooleanArray(totalSize)

        for ((_, groupItems) in sortedGroups) {
            val groupSize = groupItems.size
            val idealSpacing = totalSize.toDouble() / groupSize

            for (i in 0 until groupSize) {
                val idealPos = (i * idealSpacing).toInt()
                // Find the nearest unoccupied position
                var bestPos = -1
                var bestDist = Int.MAX_VALUE

                for (pos in 0 until totalSize) {
                    if (!occupied[pos]) {
                        val dist = kotlin.math.abs(pos - idealPos)
                        if (dist < bestDist) {
                            bestDist = dist
                            bestPos = pos
                        }
                    }
                }

                result[bestPos] = groupItems[i]
                occupied[bestPos] = true
            }
        }

        return result.filterNotNull()
    }
}
