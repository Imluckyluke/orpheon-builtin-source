package com.music.spotui.data.api

import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.ListenHistory
import com.music.spotui.data.preferences.LocalLikes
import com.music.spotui.nativeaudio.BuiltinAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.Locale

/**
 * Taste from what this phone actually played and liked. Spotify's recommendations need an
 * account; this keeps a small local profile instead (top artists, then the songs the built-in
 * source finds for them) so Home and the song radio still go on like Spotify's do.
 *
 * Nothing leaves the phone except the same YouTube searches the player already makes.
 */
object LocalTaste {
    private const val WINDOW_MS = 90L * 24 * 3_600_000
    private const val CACHE_MS = 10 * 60_000L

    @Volatile private var cachedAt = 0L
    @Volatile private var cachedArtists: List<String> = emptyList()

    /** The artists played (or liked) most in the last 90 days, best first. */
    fun topArtists(limit: Int = 5): List<String> {
        val now = System.currentTimeMillis()
        if (now - cachedAt < CACHE_MS && cachedArtists.isNotEmpty()) return cachedArtists.take(limit)
        val score = HashMap<String, Double>()
        for (l in ListenHistory.all().filter { now - it.atMs <= WINDOW_MS }) {
            for (a in l.artists) {
                val name = a.trim()
                if (name.isNotEmpty()) score[name] = (score[name] ?: 0.0) + 1.0
            }
        }
        // A like is a stronger vote than a listen.
        for (s in LocalLikes.all()) {
            for (a in s.singer.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
                score[a] = (score[a] ?: 0.0) + 5.0
            }
        }
        val out = score.entries
            .filter { (name, _) -> name.isNotBlank() && !name.equals("YouTube", true) }
            .sortedByDescending { it.value }
            .map { it.key }
        cachedArtists = out
        cachedAt = now
        return out.take(limit)
    }

    /** Artists to seed a radio for [seedArtist], the song's own artist first. */
    fun seedArtists(seedArtist: String): List<String> {
        val own = seedArtist.split(",").firstOrNull()?.trim().orEmpty()
        return (listOf(own) + topArtists(6)).map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
    }

    /**
     * Songs to go on with after [excludeId]: the same artist first, then the artists heard most
     * lately, found through the built-in source so every one of them plays. Empty when nothing
     * new is found (the caller then stops, as before).
     */
    suspend fun radio(
        seedTitle: String,
        seedArtist: String,
        excludeId: String,
        limit: Int = 20,
    ): List<SongsModel> {
        val artists = seedArtists(seedArtist)
        if (artists.isEmpty()) return emptyList()
        val found = coroutineScope {
            artists.take(4).map { artist ->
                async(Dispatchers.IO) {
                    runCatching { BuiltinAudio.searchSongs(artist, 10) }.getOrDefault(emptyList())
                }
            }.map { it.await() }
        }
        val seen = HashSet<String>()
        val seedKey = norm(seedTitle) + "|" + norm(seedArtist)
        val out = ArrayList<SongsModel>()
        for (list in found) {
            for (s in list) {
                if (s.spotifyTrackId.isBlank() || s.spotifyTrackId == excludeId) continue
                if (s.coverUri.isBlank() || s.url.isBlank()) continue
                if (norm(s.title) + "|" + norm(s.singer) == seedKey) continue
                if (s.durationMs !in 30_000..900_000) continue
                if (!seen.add(s.spotifyTrackId)) continue
                out += s
                if (out.size >= limit) return@radio out
            }
        }
        return out
    }

    private fun norm(s: String) = java.text.Normalizer
        .normalize(s.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "")
        .replace(Regex("""[^\p{L}\p{N}]+"""), "")
}
