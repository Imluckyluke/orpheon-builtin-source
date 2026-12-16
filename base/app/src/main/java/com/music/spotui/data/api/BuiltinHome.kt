package com.music.spotui.data.api

import com.music.spotui.data.entity.HomeFeedModel
import com.music.spotui.data.entity.HomeItem
import com.music.spotui.data.entity.HomeSection
import com.music.spotui.data.entity.SearchResults
import com.music.spotui.data.preferences.getRecentItems
import com.music.spotui.di.Graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import java.util.Locale

/**
 * Home without a music account: Spotify's personalized feed needs an account, so when there is
 * none (or it cannot answer) the shelves are built from the same accountless catalog the search
 * uses (Deezer, iTunes, MusicBrainz…). The cards are albums and artists of that catalog, so a tap
 * opens their real page and their songs play through the built-in audio source.
 *
 * A few broad searches give the shelves; the artists the user opened from search lately lead,
 * as "More from …". Nothing is stored on a server.
 */
object BuiltinHome {
    private const val FRESH_MS = 30 * 60_000L

    @Volatile private var cached: HomeFeedModel? = null
    @Volatile private var cachedAt = 0L

    /** The shelves, or null when the catalog itself has nothing to show. */
    suspend fun feed(): HomeFeedModel? {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - cachedAt < FRESH_MS }?.let { return it }

        val fa = Locale.getDefault().language == "fa"
        // What the user opened lately, then what they actually played and liked (local taste).
        val opened = runCatching { getRecentItems(Graph.app) }.getOrDefault(emptyList())
            .filter { it.type == "artist" && it.name.isNotBlank() }
            .map { it.name }
        val seedArtists = (opened + runCatching { LocalTaste.topArtists(3) }.getOrDefault(emptyList()))
            .map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(4)

        val queries = if (fa) {
            listOf(
                "آهنگ جدید" to "تازه‌ها",
                "پاپ فارسی" to "پاپ فارسی",
                "هیپ هاپ فارسی" to "هیپ‌هاپ فارسی",
                "موسیقی آرام" to "آرام و بی‌کلام",
            )
        } else {
            listOf(
                "new music 2026" to "Made for you",
                "top hits" to "Popular now",
                "hip hop" to "Hip-hop",
                "chill music" to "Chill & focus",
            )
        }

        // The user's own artists first (no extra search: their name is enough), then the broad
        // searches side by side so the feed is ready in about the time one takes.
        val found = coroutineScope {
            val jobs = seedArtists.map { a ->
                async(Dispatchers.IO) { a to search(a) }
            } + queries.map { (q, title) ->
                async(Dispatchers.IO) { title to search(q) }
            }
            jobs.map { it.await() }
        }

        val usedAlbums = HashSet<String>()
        val usedArtists = HashSet<String>()
        val sections = ArrayList<HomeSection>()
        for ((title, result) in found) {
            if (result == null) continue
            val albums = result.albums.asSequence()
                .filter { it.spotifyId.isNotBlank() && it.name.isNotBlank() }
                .filter { usedAlbums.add(it.spotifyId) }
                .take(8)
                .map { a ->
                    HomeItem.Album(
                        id = a.spotifyId,
                        name = a.name,
                        imageUrl = a.coverUri,
                        subtitle = a.artists.ifBlank { a.type },
                        artists = a.artists,
                    )
                }.toList()
            val artists = if (albums.size < 4) result.artists.asSequence()
                .filter { it.id.isNotBlank() && it.name.isNotBlank() }
                .filter { usedArtists.add(it.id) }
                .take(6)
                .map { HomeItem.Artist(name = it.name, imageUrl = it.coverUri, id = it.id) }
                .toList() else emptyList()
            val items = albums + artists
            if (items.isNotEmpty()) sections += HomeSection(title, items)
            if (sections.size >= 5) break
        }
        if (sections.isEmpty()) return null
        val model = HomeFeedModel(greeting = "", sections = sections, accountless = true)
        cached = model
        cachedAt = now
        return model
    }

    private suspend fun search(query: String): SearchResults? = runCatching {
        Graph.repository.searchEverything(query).first { it !is Response.Loading }
            .let { (it as? Response.Success)?.data }
    }.getOrNull()
}
