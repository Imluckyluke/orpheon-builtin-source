package com.music.spotui.data.local

import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.offline.OfflineStore
import com.music.spotui.data.preferences.AccountProviderPref
import com.music.spotui.data.preferences.LocalLikes
import com.music.spotui.data.preferences.getRecentItems
import com.music.spotui.data.preferences.toSong
import com.music.spotui.di.Graph
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Playlists kept on this phone, for an install with no music account: Spotify's playlist API is
 * not there, so creating, adding and opening a playlist happens here. A whole playlist is a
 * small JSON list of its songs; nothing leaves the device.
 */
object LocalPlaylists {
    private const val PREF = "local_playlists"
    private const val KEY = "playlists"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @kotlinx.serialization.Serializable
    data class Playlist(val id: String, val name: String, val songs: List<SongsModel> = emptyList(), val at: Long = 0L)

    private val map = LinkedHashMap<String, Playlist>()
    @Volatile private var loaded = false

    /** No music account: the local store is the library's playlists. */
    fun localMode(): Boolean = AccountProviderPref.id != "spotify"

    @Synchronized private fun load() {
        if (loaded) return
        runCatching {
            val raw = Graph.app.getSharedPreferences(PREF, 0).getString(KEY, null) ?: return@runCatching
            json.decodeFromString<List<Playlist>>(raw).forEach { map[it.id] = it }
        }
        loaded = true
    }

    @Synchronized private fun save() {
        runCatching {
            Graph.app.getSharedPreferences(PREF, 0).edit().putString(KEY, json.encodeToString(map.values.toList())).apply()
        }
    }

    @Synchronized fun all(): List<Playlist> { load(); return map.values.toList().asReversed() }

    @Synchronized fun find(id: String): Playlist? { load(); return map[id] }

    @Synchronized fun create(name: String): Playlist {
        load()
        val id = "local:" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val pl = Playlist(id, name.trim().ifBlank { "Playlist" }, emptyList(), System.currentTimeMillis())
        map[id] = pl
        save()
        return pl
    }

    @Synchronized fun add(id: String, song: SongsModel) {
        load()
        val pl = map[id] ?: return
        val key = song.spotifyTrackId.ifBlank { song.url }
        if (pl.songs.any { it.spotifyTrackId.ifBlank { it.url } == key }) return
        map[id] = pl.copy(songs = pl.songs + song)
        save()
    }

    @Synchronized fun remove(id: String, key: String) {
        load()
        val pl = map[id] ?: return
        map[id] = pl.copy(songs = pl.songs.filterNot { it.spotifyTrackId.ifBlank { it.url } == key })
        save()
    }

    @Synchronized fun rename(id: String, name: String) {
        load()
        val pl = map[id] ?: return
        map[id] = pl.copy(name = name.trim().ifBlank { pl.name })
        save()
    }

    @Synchronized fun delete(id: String) { load(); map.remove(id); save() }

    /** The song a track id stands for, from what the phone knows. */
    fun songFor(trackId: String): SongsModel? {
        LocalLikes.snapshot(trackId)?.let { return it }
        getRecentItems(Graph.app).firstOrNull { it.spotifyTrackId == trackId }?.toSong()?.let { return it }
        Graph.currentSongState.queue.value.firstOrNull { it.spotifyTrackId == trackId || it.url.endsWith(":$trackId") }?.let { return it }
        OfflineStore.tracks[trackId]?.let { t ->
            return SongsModel(
                id = t.trackId.hashCode(), title = t.title, album = t.album, singer = t.artist,
                coverUri = t.coverUrl, url = "spotify:track:${t.trackId}", spotifyTrackId = t.trackId,
                durationMs = t.durationMs.toInt(),
            )
        }
        return null
    }
}
