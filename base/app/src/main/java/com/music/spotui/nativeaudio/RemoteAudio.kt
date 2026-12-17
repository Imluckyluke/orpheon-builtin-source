package com.music.spotui.nativeaudio

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.TrackInfo
import app.myspoti.host.android.Logbook
import com.music.spotui.video.YouTubeSource
import okhttp3.Request
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The last full-song fallback: our own small relay. When YouTube refuses this phone's IP and no
 * public source has the track, the relay's yt-dlp resolves it from a clean server IP and streams
 * the audio bytes through itself (googlevideo binds a URL to the extracting IP, so the phone
 * cannot use the server's URL directly). Token-protected; only the audio of a matched song.
 */
object RemoteAudio {
    private const val BASE = "http://109.125.177.141:2526/orpheon"
    private const val TOKEN = "263ed87e8849a92effc06458eff86c37"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private class Meta(val id: String, val mime: String, val codec: String?, val durationMs: Long)

    fun resolve(track: TrackInfo, quality: String = "auto"): AudioStream? {
        val meta = search(track, quality) ?: return null
        Logbook.log("audio builtin: relay ${meta.id} for ${track.title} ($quality)")
        val duration = meta.durationMs.takeIf { it > 0 } ?: track.durationMs.takeIf { it > 0 }
        return AudioStream(
            url = "$BASE/stream?id=${meta.id}&quality=$quality&token=$TOKEN",
            headers = emptyMap(),
            mimeType = meta.mime,
            durationMs = duration,
            providerId = null,
            manifest = null,
            expiresInMs = null,
            bitDepth = null,
            sampleRate = null,
            codec = meta.codec,
            source = if (meta.codec == "flac") "Orpheon server · FLAC" else "Orpheon server · YouTube",
        )
    }

    private fun search(track: TrackInfo, quality: String): Meta? = runCatching {
        val direct = track.id.takeIf { it.startsWith("yt_") }?.removePrefix("yt_")?.takeIf { it.isNotBlank() }
        val q = "title=" + java.net.URLEncoder.encode(track.title, "UTF-8") +
            "&artist=" + java.net.URLEncoder.encode(track.artist, "UTF-8") +
            "&duration=" + track.durationMs +
            "&quality=" + java.net.URLEncoder.encode(quality, "UTF-8") +
            (direct?.let { "&id=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "") +
            "&token=$TOKEN"
        val req = Request.Builder().url("$BASE/resolve?$q").header("User-Agent", "Orpheon").build()
        com.music.spotui.data.offline.InterruptibleHttp.read(YouTubeSource.http.newCall(req)) {
            if (!it.isSuccessful) null else {
                val root = json.parseToJsonElement(it.body?.string().orEmpty()) as? JsonObject
                val id = (root?.get("id") as? JsonPrimitive)?.content?.takeIf { v -> v.isNotBlank() } ?: return@read null
                val mime = (root?.get("mime") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: "audio/mp4"
                val codec = (root?.get("codec") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                val duration = (root?.get("durationMs") as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                Meta(id, mime, codec, duration)
            }
        }
    }.getOrNull()
}
