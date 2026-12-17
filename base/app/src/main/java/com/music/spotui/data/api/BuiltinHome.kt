package com.music.spotui.data.api

import com.music.spotui.data.entity.HomeFeedModel
import com.music.spotui.data.entity.HomeItem
import com.music.spotui.data.entity.HomeSection
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.offline.OfflineStore
import com.music.spotui.data.offline.OfflineTrack
import com.music.spotui.data.preferences.LocalLikes
import com.music.spotui.data.preferences.getRecentItems
import com.music.spotui.data.preferences.toSong
import com.music.spotui.di.Graph

/**
 * Home without a music account: nothing is fetched from Spotify, YouTube Music or anywhere else
 * (an account with nothing in it only gives empty shelves). Every card comes from this phone — the
 * songs liked here, the songs opened lately and the downloads. The screen keeps Home's own look;
 * a shelf with too few songs is left out, and no shelf at all leaves Home's empty state.
 */
object BuiltinHome {
    private const val FRESH_MS = 10 * 60_000L
    private const val MIN_ROW = 6

    @Volatile private var cached: HomeFeedModel? = null
    @Volatile private var cachedAt = 0L

    @Volatile private var version = 0

    /** Called when the local songs changed (a like, a play, a download), so the rows are made again. */
    fun invalidate() {
        version++
        cached = null
    }

    suspend fun feed(): HomeFeedModel? {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - cachedAt < FRESH_MS }?.let { return it }

        val sections = ArrayList<HomeSection>()
        liked()?.let { sections += it }
        recent()?.let { sections += it }
        downloaded()?.let { sections += it }
        if (sections.isEmpty()) return null
        val model = HomeFeedModel(greeting = "", sections = sections, accountless = true)
        cached = model
        cachedAt = now
        return model
    }

    private fun liked(): HomeSection? {
        val songs = runCatching { LocalLikes.all() }.getOrDefault(emptyList())
        return row("Liked songs", songs)
    }

    private fun recent(): HomeSection? {
        val songs = runCatching { getRecentItems(Graph.app).mapNotNull { it.toSong() } }.getOrDefault(emptyList())
        return row("Recently played", songs)
    }

    private fun downloaded(): HomeSection? {
        val songs = runCatching {
            OfflineStore.tracks.values
                .filter { it.kind == OfflineTrack.KIND_MUSIC }
                .sortedByDescending { it.addedAt }
                .map { t ->
                    SongsModel(
                        id = t.trackId.hashCode(), title = t.title, album = t.album, singer = t.artist,
                        coverUri = t.coverUrl, url = "spotify:track:${t.trackId}", spotifyTrackId = t.trackId,
                        durationMs = t.durationMs.toInt(),
                    )
                }
        }.getOrDefault(emptyList())
        return row("Downloaded", songs)
    }

    private fun row(title: String, songs: List<SongsModel>): HomeSection? {
        val seen = HashSet<String>()
        val items = songs.asSequence()
            .filter { it.title.isNotBlank() && (it.url.isNotBlank() || it.spotifyTrackId.isNotBlank()) }
            .filter { seen.add(it.spotifyTrackId.ifBlank { it.url }) }
            .take(20)
            .map { s ->
                HomeItem.Track(
                    name = s.title,
                    imageUrl = s.coverUri,
                    subtitle = s.singer,
                    url = s.url,
                    trackId = s.spotifyTrackId,
                    album = s.album,
                    durationMs = s.durationMs,
                    explicit = s.explicit,
                )
            }.toList()
        return if (items.size >= MIN_ROW) HomeSection(title, items) else null
    }
}
