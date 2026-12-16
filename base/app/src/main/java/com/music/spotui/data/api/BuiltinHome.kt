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
 * uses (Deezer, iTunes, MusicBrainz…). Each shelf is a full row of albums (or a row of artists);
 * a shelf with too few real matches is left out rather than shown half-empty.
 *
 * The user's own artists and taste lead, then a mix of Persian and English genres. Nothing is
 * stored on a server.
 */
object BuiltinHome {
    private const val FRESH_MS = 30 * 60_000L
    private const val MIN_ROW = 6

    @Volatile private var cached: HomeFeedModel? = null
    @Volatile private var cachedAt = 0L

    /** The shelves, or null when the catalog itself has nothing to show. */
    suspend fun feed(): HomeFeedModel? {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - cachedAt < FRESH_MS }?.let { return it }

        // What the user opened lately, then what they actually played and liked (local taste).
        val opened = runCatching { getRecentItems(Graph.app) }.getOrDefault(emptyList())
            .filter { it.type == "artist" && it.name.isNotBlank() }
            .map { it.name }
        val taste = (opened + runCatching { LocalTaste.topArtists(4) }.getOrDefault(emptyList()))
            .map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(3)

        // The user's artists first, then a balanced mix of Persian and English discovery. A row
        // is only shown when the search filled it, so the screen never shows one lonely card.
        val queries = ArrayList<Pair<String, String>>()
        taste.forEach { queries += it to "بیشتر از $it" }
        val fa = Locale.getDefault().language == "fa"
        val genresFa = listOf(
            "آهنگ جدید" to "تازه‌ها",
            "پاپ فارسی" to "پاپ فارسی",
            "هیپ هاپ فارسی" to "هیپ‌هاپ فارسی",
            "رپ فارسی" to "رپ فارسی",
            "موسیقی آرام" to "آرام",
        )
        val genresEn = listOf(
            "top hits 2026" to "Popular now",
            "new music 2026" to "New releases",
            "hip hop" to "Hip-hop",
            "pop music" to "Pop",
            "chill music" to "Chill",
        )
        queries += (if (fa) genresFa + genresEn else genresEn + genresFa).take(6)

        val found = coroutineScope {
            val jobs = queries.map { (q, title) -> async(Dispatchers.IO) { title to search(q) } }
            jobs.map { it.await() }
        }

        val usedAlbums = HashSet<String>()
        val usedArtists = HashSet<String>()
        val artistPool = LinkedHashMap<String, HomeItem.Artist>()
        val albumSections = ArrayList<HomeSection>()
        val albumPool = ArrayList<HomeItem.Album>()

        for ((title, result) in found) {
            if (result == null) continue
            val albums = result.albums.asSequence()
                .filter { it.spotifyId.isNotBlank() && it.name.isNotBlank() && it.coverUri.startsWith("http") }
                .filter { usedAlbums.add(it.spotifyId) }
                .map { a ->
                    HomeItem.Album(
                        id = a.spotifyId,
                        name = a.name,
                        imageUrl = a.coverUri,
                        subtitle = a.artists.ifBlank { a.type },
                        artists = a.artists,
                    )
                }.toList()
            albumPool += albums
            if (albums.size >= MIN_ROW) albumSections += HomeSection(title, albums.take(12))
            for (a in result.artists) {
                if (a.id.isBlank() || a.name.isBlank() || !a.coverUri.startsWith("http")) continue
                if (usedArtists.add(a.id)) artistPool[a.id] = HomeItem.Artist(a.name, a.coverUri, a.id)
            }
        }
        // Still nearly empty: the pooled albums, in rows of twelve, keep Home useful.
        if (albumSections.size < 2) {
            val extra = albumPool.distinctBy { it.id }.chunked(12).take(3)
            extra.forEachIndexed { i, row -> if (row.size >= MIN_ROW) albumSections += HomeSection(if (i == 0) "کشف کن" else "برای تو", row) }
        }

        val sections = ArrayList<HomeSection>()
        sections += albumSections.take(6)
        if (artistPool.size >= MIN_ROW) sections += HomeSection("هنرمندان", artistPool.values.take(12))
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
