package com.music.spotui.data.api

import com.music.spotui.data.entity.LibraryEntry
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.video.YouTubeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request

/**
 * Playlist search from a public catalog (Deezer): the playlist and its track names come from
 * there, but every song plays through our own sources by its catalog key ("deezer.<id>") — the
 * same matching the rest of the app uses. No account, nothing stored.
 */
object PlaylistSearch {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun search(query: String, limit: Int = 15): List<LibraryEntry> = runInterruptible(Dispatchers.IO) {
        if (query.isBlank()) return@runInterruptible emptyList()
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val root = get("https://api.deezer.com/search/playlist?q=$q&limit=$limit") as? JsonObject ?: return@runInterruptible emptyList()
        val rows = root["data"] as? JsonArray ?: return@runInterruptible emptyList()
        rows.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = str(o, "id") ?: return@mapNotNull null
            val name = str(o, "title") ?: return@mapNotNull null
            val cover = str(o, "picture_xl") ?: str(o, "picture_big") ?: str(o, "picture_medium").orEmpty()
            val owner = (o["user"] as? JsonObject)?.let { str(it, "name") }.orEmpty()
            val count = num(o, "nb_tracks")
            LibraryEntry(
                spotifyId = "deezer:playlist:$id", name = name,
                subtitle = listOf("Playlist", owner).filter { it.isNotBlank() }.joinToString(" • ") +
                    if (count > 0) " • $count songs" else "",
                coverUri = cover, isPlaylist = true, uri = "deezer:playlist:$id",
            )
        }
    }

    /** The songs of one playlist, as catalog tracks (playable through the built-in source). */
    suspend fun tracks(playlistId: String): List<SongsModel> = runInterruptible(Dispatchers.IO) {
        val id = playlistId.substringAfterLast(':')
        val out = ArrayList<SongsModel>()
        var url = "https://api.deezer.com/playlist/$id/tracks?limit=100"
        var pages = 0
        while (url.isNotBlank() && pages < 5) {
            val root = get(url) as? JsonObject ?: break
            val rows = root["data"] as? JsonArray ?: break
            for (e in rows) {
                val o = e as? JsonObject ?: continue
                val tid = str(o, "id") ?: continue
                val title = str(o, "title") ?: continue
                val artist = (o["artist"] as? JsonObject)?.let { str(it, "name") }.orEmpty()
                val album = (o["album"] as? JsonObject)
                val albumName = album?.let { str(it, "title") }.orEmpty()
                val cover = album?.let { str(it, "cover_xl") ?: str(it, "cover_big") ?: str(it, "cover_medium") }.orEmpty()
                out += SongsModel(
                    id = ("deezer:$tid").hashCode(), title = title, album = albumName, singer = artist,
                    coverUri = cover, url = "catalog:deezer:track:$tid", spotifyTrackId = "deezer.$tid",
                    durationMs = (num(o, "duration") * 1000).toInt(),
                )
            }
            url = str(root, "next").orEmpty()
            pages++
        }
        out
    }

    private fun get(url: String): JsonElement? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "Orpheon").build()
        com.music.spotui.data.offline.InterruptibleHttp.read(YouTubeSource.http.newCall(req)) {
            if (!it.isSuccessful) null else json.parseToJsonElement(it.body?.string().orEmpty())
        }
    }.getOrNull()

    private fun str(o: JsonObject?, k: String): String? = (o?.get(k) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    private fun num(o: JsonObject?, k: String): Int = (o?.get(k) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt() ?: 0
}
