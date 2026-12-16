package com.music.spotui.nativeaudio

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.DownloadFile
import app.myspoti.extensions.TrackInfo
import app.myspoti.host.android.Logbook
import com.music.spotui.video.MusicVideoController
import com.music.spotui.video.YouTubeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.schabi.newpipe.extractor.MediaFormat

/**
 * Built-in audio source: the song's audio from YouTube, through the NewPipeExtractor the app
 * already uses for music videos (findSong / findAudio / info). It is the fallback of the
 * `audio-source` and `download-source` hooks: when no extension answers, the local player
 * plays the best audio stream found for the track. Needs no account, no extension and no
 * server: the stream comes straight from the streaming host.
 */
object BuiltinAudio {
    private const val KEEP_MS = 20 * 60_000L
    private const val MAX_CACHED = 32

    /** The answer and when it was found. */
    private class Hit(val stream: AudioStream, val at: Long = System.currentTimeMillis())

    private val cache = java.util.concurrent.ConcurrentHashMap<String, Hit>()

    /** Set to false once YouTube answers with no usable audio at all, to tell a refusal from a miss. */
    @Volatile private var lastError: String? = null

    /** The built-in source is always available (its resolver says when it has nothing). */
    fun available(): Boolean = true

    private fun key(t: TrackInfo) = "${t.title}\u0000${t.artist}\u0000${t.durationMs}"

    private fun evict() {
        if (cache.size <= MAX_CACHED) return
        cache.entries.sortedBy { it.value.at }.take(cache.size - MAX_CACHED).forEach { cache.remove(it.key, it.value) }
    }

    /** The audio of [track], or null when YouTube has no usable match. Blocks on a worker thread. */
    suspend fun resolve(track: TrackInfo): AudioStream? = runInterruptible(Dispatchers.IO) {
        if (track.title.isBlank()) return@runInterruptible null
        val k = key(track)
        cache[k]?.takeIf { System.currentTimeMillis() - it.at < KEEP_MS }?.let { return@runInterruptible it.stream }
        val s = try {
            lookup(track)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Logbook.log("audio builtin: ${track.title}: FAILED ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (s != null) {
            cache[k] = Hit(s)
            evict()
            lastError = null
            Logbook.log("audio builtin: ${track.title}: ${s.source}")
        }
        s
    }

    /** The best file for a download of [track] (an M4A stream: the app checks its length, then keeps it). */
    suspend fun downloadFile(track: TrackInfo): DownloadFile? {
        val s = resolve(track) ?: return null
        if (s.url.isBlank()) return null
        return DownloadFile(
            url = s.url, manifest = null, headers = s.headers, format = "m4a",
            bitDepth = null, sampleRate = null, sizeHint = null, provider = "YouTube", isrcMatched = false,
        )
    }

    private fun lookup(track: TrackInfo): AudioStream? {
        val label = "${track.title} — ${track.artist} (${track.durationMs} ms)"
        // The same matching as music videos: YouTube Music's song (duration within 3 s), else an
        // official audio upload whose length is within 2.5 s of the catalog's.
        val song = runCatching { YouTubeSource.findSong(track.title, track.artist, track.durationMs) }
            .onFailure { Logbook.log("audio builtin: findSong $label: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
        val hit = song ?: runCatching { YouTubeSource.findAudio(track.title, track.artist, track.durationMs) }
            .onFailure { Logbook.log("audio builtin: findAudio $label: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
        if (hit == null) {
            Logbook.log("audio builtin: no YouTube match for $label")
            return null
        }
        Logbook.log("audio builtin: matched \"${hit.name}\" by ${hit.uploader} (${hit.durationSec}s) for $label")
        val info = YouTubeSource.info(hit.url)
        val streams = info.audioStreams.orEmpty().filter { !it.content.isNullOrBlank() }
        if (streams.isEmpty()) {
            Logbook.log("audio builtin: no audio stream in ${hit.url} (videoStreams=${info.videoStreams.orEmpty().size}, duration=${info.duration})")
            return null
        }
        // M4A (AAC) first: it plays everywhere; any other audio stream (Opus/WebM) second.
        val m4a = streams.filter { it.format == MediaFormat.M4A }
        val pick = m4a.filter { it.averageBitrate in 1..320 }.maxByOrNull { it.averageBitrate }
            ?: m4a.maxByOrNull { it.averageBitrate }
            ?: streams.maxByOrNull { it.averageBitrate }
            ?: return null
        val headers = MusicVideoController.streamHeaders(pick.content)
        val kbps = pick.averageBitrate.takeIf { it > 0 }
        val isM4a = pick.format == MediaFormat.M4A
        Logbook.log("audio builtin: streams=${streams.size} picked=${pick.format}/$kbps/${pick.itag} header=${headers.keys}")
        return AudioStream(
            url = pick.content,
            headers = headers,
            mimeType = if (isM4a) "audio/mp4" else "audio/webm",
            durationMs = info.duration.coerceAtLeast(0) * 1000,
            providerId = null,
            manifest = null,
            expiresInMs = null,
            bitDepth = null,
            sampleRate = null,
            codec = if (isM4a) "aac" else "opus",
            source = if (kbps != null) "YouTube · $kbps kbps" else "YouTube",
        )
    }
}
