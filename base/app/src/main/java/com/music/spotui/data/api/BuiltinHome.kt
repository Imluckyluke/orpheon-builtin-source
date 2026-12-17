package com.music.spotui.data.api

import com.music.spotui.data.entity.HomeFeedModel
import com.music.spotui.data.entity.HomeItem
import com.music.spotui.data.entity.HomeSection
import com.music.spotui.di.Graph
import com.music.spotui.video.YouTubeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request

/**
 * Home without a music account. Spotify's personalized feed needs one; instead of filling the
 * screen with whatever a search happens to return, this uses Deezer's public charts — real
 * albums and artists, the same layout Home already draws. Nothing here changes the look.
 */
object BuiltinHome {
    private const val FRESH_MS = 30 * 60_000L
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile private var cached: HomeFeedModel? = null
    @Volatile private var cachedAt = 0L

    suspend fun feed(): HomeFeedModel? {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - cachedAt < FRESH_MS }?.let { return it }

        val fetched = coroutineScope {
            val albums = async(Dispatchers.IO) { chart("albums", "Top albums") }
            val artists = async(Dispatchers.IO) { chart("artists", "Top artists") }
            val releases = async(Dispatchers.IO) { releases() }
            albums.await() + artists.await() + releases.await()
        }
        val sections = fetched.filter { it.items.size >= 8 }
        if (sections.isEmpty()) return null
        val model = HomeFeedModel(greeting = "", sections = sections, accountless = true)
        cached = model
        cachedAt = now
        return model
    }

    private fun chart(kind: String, title: String): HomeSection? {
        val root = get("https://api.deezer.com/chart/0/$kind?limit=24") as? JsonObject ?: return null
        val rows = root["data"] as? JsonArray ?: return null
        val items = when (kind) {
            "artists" -> rows.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val id = str(o, "id") ?: return@mapNotNull null
                val name = str(o, "name") ?: return@mapNotNull null
                val pic = str(o, "picture_xl") ?: str(o, "picture_big") ?: str(o, "picture_medium") ?: return@mapNotNull null
                HomeItem.Artist(name = name, imageUrl = pic, id = "deezer:artist:$id")
            }
            else -> rows.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val id = str(o, "id") ?: return@mapNotNull null
                val name = str(o, "title") ?: return@mapNotNull null
                val cover = str(o, "cover_xl") ?: str(o, "cover_big") ?: str(o, "cover_medium") ?: return@mapNotNull null
                val artist = (o["artist"] as? JsonObject)?.let { str(it, "name") }.orEmpty()
                HomeItem.Album(id = "deezer:album:$id", name = name, imageUrl = cover, subtitle = artist, artists = artist)
            }
        }
        return if (items.size >= 8) HomeSection(title, items.take(20)) else null
    }

    /** Deezer's editorial releases: real new albums, the same card style. */
    private fun releases(): HomeSection? {
        val root = get("https://api.deezer.com/editorial/0/releases?limit=24") as? JsonObject ?: return null
        val rows = root["data"] as? JsonArray ?: return null
        val items = rows.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = str(o, "id") ?: return@mapNotNull null
            val name = str(o, "title") ?: return@mapNotNull null
            val cover = str(o, "cover_xl") ?: str(o, "cover_big") ?: str(o, "cover_medium") ?: return@mapNotNull null
            val artist = (o["artist"] as? JsonObject)?.let { str(it, "name") }.orEmpty()
            HomeItem.Album(id = "deezer:album:$id", name = name, imageUrl = cover, subtitle = artist, artists = artist)
        }
        return if (items.size >= 8) HomeSection("New releases", items.take(20)) else null
    }

    private fun get(url: String): kotlinx.serialization.json.JsonElement? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "Orpheon").build()
        com.music.spotui.data.offline.InterruptibleHttp.read(YouTubeSource.http.newCall(req)) {
            if (!it.isSuccessful) null else json.parseToJsonElement(it.body?.string().orEmpty())
        }
    }.getOrNull()

    private fun str(o: JsonObject?, k: String): String? = (o?.get(k) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}
