package com.music.spotui.data.preferences

import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.Graph
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Liked songs kept on this phone, for songs no music account can save: the built-in
 * source's own results (`yt_<videoId>`) and catalog tracks (`deezer.<id>`, …). Spotify's
 * library cannot take them, so the like is kept here instead of failing and being undone.
 *
 * A Spotify id (22 letters/digits) still goes to Spotify as before. The whole song is kept,
 * not only its id, so Liked Songs can show it after a restart without asking the network.
 */
object LocalLikes {
    private const val PREF = "local_likes"
    private const val KEY = "songs"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val map = LinkedHashMap<String, SongsModel>()
    @Volatile private var loaded = false

    /** Whether a track id is one Spotify cannot save for us. */
    fun handles(trackId: String): Boolean =
        trackId.startsWith("yt_") || trackId.contains('.')

    private fun load() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching {
                val raw = Graph.app.getSharedPreferences(PREF, 0).getString(KEY, null) ?: return@synchronized
                val list = json.decodeFromString<List<SongsModel>>(raw)
                for (s in list) map[s.spotifyTrackId] = s
            }
            loaded = true
        }
    }

    private fun save() {
        runCatching {
            Graph.app.getSharedPreferences(PREF, 0).edit()
                .putString(KEY, json.encodeToString(map.values.toList())).apply()
        }
    }

    /** Liked songs, newest first. */
    @Synchronized fun all(): List<SongsModel> {
        load()
        return map.values.toList().asReversed()
    }

    @Synchronized fun snapshot(trackId: String): SongsModel? {
        load()
        return map[trackId]
    }

    @Synchronized fun isLiked(trackId: String): Boolean {
        load()
        return map.containsKey(trackId)
    }

    /** Save or remove [trackId]; [song] is what the list shows (kept as it was when liked). */
    @Synchronized fun set(trackId: String, on: Boolean, song: SongsModel? = null) {
        if (trackId.isBlank()) return
        load()
        map.remove(trackId)
        if (on) {
            val s = song ?: return
            map[trackId] = s.copy(addedAt = java.time.Instant.now().toString())
        }
        save()
    }

    /** The song saved for [trackId], by id or by its url, when the caller did not pass it. */
    @Synchronized fun find(trackId: String, title: String = ""): SongsModel? {
        load()
        map[trackId]?.let { return it }
        if (title.isNotBlank()) {
            val key = title.lowercase(Locale.ROOT)
            return map.values.firstOrNull { it.title.lowercase(Locale.ROOT) == key }
        }
        return null
    }
}
