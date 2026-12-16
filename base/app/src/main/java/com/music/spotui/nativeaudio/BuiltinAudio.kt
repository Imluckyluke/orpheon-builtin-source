package com.music.spotui.nativeaudio

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.DownloadFile
import app.myspoti.extensions.TrackInfo
import app.myspoti.host.android.Logbook
import com.music.spotui.video.MusicVideoController
import com.music.spotui.video.YouTubeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.schabi.newpipe.extractor.MediaFormat

/**
 * Built-in audio source: the song's audio from YouTube, through the NewPipeExtractor the app
 * already uses for music videos (findSong / findAudio / info). It is the fallback of the
 * `audio-source` and `download-source` hooks: when no extension answers, the local player
 * plays the best audio stream found for the track. Needs no account, no extension and no
 * server: the stream comes straight from the streaming host.
 */
object BuiltinAudio {
    /** A resolved stream's address stays good for hours (until its own `expire`): kept that long. */
    private const val KEEP_MS = 4 * 3_600_000L
    private const val MAX_CACHED = 32
    private const val MAX_SAVED = 40
    private const val SAVED_PREFS = "builtin_audio_answers"
    private const val EXPIRE_MARGIN_MS = 60_000L

    /** The answer and when it was found. */
    private class Hit(val stream: AudioStream, val at: Long = System.currentTimeMillis()) {
        val fresh: Boolean get() = System.currentTimeMillis() - at < stream.keepMs(KEEP_MS)
    }

    private val cache = java.util.concurrent.ConcurrentHashMap<String, Hit>()

    /** Set to false once YouTube answers with no usable audio at all, to tell a refusal from a miss. */
    @Volatile private var lastError: String? = null

    @Volatile private var loaded = false

    /** The built-in source is always available (its resolver says when it has nothing). */
    fun available(): Boolean = true

    private fun key(t: TrackInfo) = "${t.title}\u0000${t.artist}\u0000${t.durationMs}"

    private fun prefs() = com.music.spotui.di.Graph.app.getSharedPreferences(SAVED_PREFS, 0)

    private fun hash(k: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(k.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun evict() {
        if (cache.size <= MAX_CACHED) return
        cache.entries.sortedBy { it.value.at }.take(cache.size - MAX_CACHED).forEach { cache.remove(it.key, it.value) }
    }

    /** The `expire` query parameter of a googlevideo address (Unix seconds, ms), or 0. */
    private fun urlExpireAt(url: String): Long {
        val raw = Regex("""[?&]expire=([0-9a-fA-F]+)""").find(url)?.groupValues?.get(1) ?: return 0L
        fun plausible(v: Long?) = v != null && v in 946_684_800L..4_102_444_800L
        val sec = raw.toLongOrNull()?.takeIf { plausible(it) } ?: raw.toLongOrNull(16)?.takeIf { plausible(it) } ?: return 0L
        return sec * 1000L
    }

    /** Puts an answer from a previous launch back, while its address is still good. */
    private fun loadSaved() {
        if (loaded) return
        loaded = true
        runCatching {
            val p = prefs()
            val now = System.currentTimeMillis()
            for (h in p.getString("order", "").orEmpty().split(',').filter { it.isNotBlank() }) {
                val raw = p.getString("a:$h", null) ?: continue
                val o = runCatching { Json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: continue
                fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                fun num(k: String) = (o[k] as? JsonPrimitive)?.content?.toLongOrNull()
                val k = str("key") ?: continue
                val expireAt = num("expireAt") ?: continue
                val left = expireAt - now
                if (left < EXPIRE_MARGIN_MS) continue
                val headers = (o["headers"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.content ?: "" }.orEmpty()
                val s = AudioStream(
                    url = str("url").orEmpty(), headers = headers, mimeType = str("mime"), durationMs = num("duration"),
                    providerId = null, manifest = null, expiresInMs = left, bitDepth = null, sampleRate = null,
                    codec = str("codec"), source = str("source"),
                )
                if (s.url.isNotBlank() && cache[k] == null) cache[k] = Hit(s, num("at") ?: now)
            }
        }
    }

    private fun save(k: String, s: AudioStream, expireAt: Long) {
        runCatching {
            val p = prefs()
            val h = hash(k)
            val json = buildJsonObject {
                put("key", JsonPrimitive(k))
                put("url", JsonPrimitive(s.url))
                put("at", JsonPrimitive(System.currentTimeMillis()))
                put("expireAt", JsonPrimitive(expireAt))
                put("headers", JsonObject(s.headers.mapValues { JsonPrimitive(it.value) }))
                s.mimeType?.let { put("mime", JsonPrimitive(it)) }
                s.durationMs?.let { put("duration", JsonPrimitive(it)) }
                s.codec?.let { put("codec", JsonPrimitive(it)) }
                s.source?.let { put("source", JsonPrimitive(it)) }
            }.toString()
            val order = p.getString("order", "").orEmpty().split(',').filter { it.isNotBlank() && it != h } + h
            val keep = order.takeLast(MAX_SAVED)
            p.edit().apply {
                order.dropLast(MAX_SAVED).forEach { remove("a:$it") }
                putString("a:$h", json)
                putString("order", keep.joinToString(","))
            }.apply()
        }
    }

    /** The audio of [track], or null when YouTube has no usable match. Blocks on a worker thread. */
    suspend fun resolve(track: TrackInfo): AudioStream? = runInterruptible(Dispatchers.IO) {
        if (track.title.isBlank()) return@runInterruptible null
        val k = key(track)
        cache[k]?.takeIf { it.fresh }?.let { return@runInterruptible it.stream }
        loadSaved()
        cache[k]?.takeIf { it.fresh }?.let {
            Logbook.log("audio builtin: ${track.title}: kept answer from earlier still good")
            return@runInterruptible it.stream
        }
        val t0 = System.currentTimeMillis()
        val s = try {
            lookup(track)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Logbook.log("audio builtin: ${track.title}: FAILED ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        val ms = System.currentTimeMillis() - t0
        if (s != null) {
            cache[k] = Hit(s)
            evict()
            lastError = null
            s.expiresInMs?.let { left -> if (left > EXPIRE_MARGIN_MS) save(k, s, System.currentTimeMillis() + left) }
            Logbook.log("audio builtin: ${track.title}: ${s.source} ($ms ms)")
        } else {
            Logbook.log("audio builtin: ${track.title}: nothing playable ($ms ms${lastError?.let { ", $it" } ?: ""})")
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
        val t0 = System.currentTimeMillis()
        val seen = HashSet<String>()
        val candidates = ArrayList<Pair<YouTubeSource.Hit, String>>()
        fun add(h: YouTubeSource.Hit?, how: String) {
            if (h != null && seen.add(h.url)) candidates += h to how
        }
        // The same matching as music videos: YouTube Music's song (duration within 3 s), else an
        // official audio upload whose length is within 2.5 s of the catalog's, else a relaxed search.
        runCatching { YouTubeSource.findSong(track.title, track.artist, track.durationMs) }
            .onFailure { Logbook.log("audio builtin: findSong $label: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()?.let { add(it, "song") }
        val t1 = System.currentTimeMillis()
        if (candidates.isEmpty()) {
            runCatching { YouTubeSource.findAudio(track.title, track.artist, track.durationMs) }
                .onFailure { Logbook.log("audio builtin: findAudio $label: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()?.let { add(it, "audio") }
        }
        val t2 = System.currentTimeMillis()
        if (candidates.isEmpty()) {
            runCatching { YouTubeSource.audioCandidates(track.title, track.artist, track.durationMs) }
                .onFailure { Logbook.log("audio builtin: candidates $label: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull().orEmpty().forEach { add(it, "candidate") }
        }
        if (candidates.isEmpty()) {
            Logbook.log("audio builtin: no YouTube match for $label (search ${t1 - t0} ms)")
            return null
        }
        Logbook.log("audio builtin: ${candidates.size} match(es) for $label (search ${t2 - t0} ms): " +
            candidates.take(4).joinToString(" | ") { "${it.second} \"${it.first.name}\" by ${it.first.uploader} (${it.first.durationSec}s)" })
        var lastFailure: String? = null
        for ((hit, how) in candidates.take(4)) {
            val ti = System.currentTimeMillis()
            var info: org.schabi.newpipe.extractor.stream.StreamInfo? = null
            var infoErr: Throwable? = null
            for (attempt in 0 until 2) {
                if (attempt > 0) Thread.sleep(400)
                try {
                    info = YouTubeSource.info(hit.url)
                    infoErr = null
                    break
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    infoErr = t
                }
            }
            if (info == null) {
                lastFailure = "info ${infoErr?.javaClass?.simpleName}: ${infoErr?.message}"
                Logbook.log("audio builtin: info failed for ${hit.url} ($how, ${System.currentTimeMillis() - ti} ms): $lastFailure")
                continue
            }
            val streams = info.audioStreams.orEmpty().filter { !it.content.isNullOrBlank() }
            if (streams.isEmpty()) {
                lastFailure = "no audio stream in ${hit.url} (videoStreams=${info.videoStreams.orEmpty().size})"
                Logbook.log("audio builtin: $lastFailure ($how, ${System.currentTimeMillis() - ti} ms)")
                continue
            }
            // M4A (AAC) first: it plays everywhere; any other audio stream (Opus/WebM) second.
            val m4a = streams.filter { it.format == MediaFormat.M4A }
            val pick = m4a.filter { it.averageBitrate in 1..320 }.maxByOrNull { it.averageBitrate }
                ?: m4a.maxByOrNull { it.averageBitrate }
                ?: streams.maxByOrNull { it.averageBitrate }
                ?: continue
            val headers = MusicVideoController.streamHeaders(pick.content)
            val kbps = pick.averageBitrate.takeIf { it > 0 }
            val isM4a = pick.format == MediaFormat.M4A
            val expireAt = urlExpireAt(pick.content)
            val now = System.currentTimeMillis()
            val expiresInMs = expireAt.takeIf { it > now + EXPIRE_MARGIN_MS }?.let { (it - now).coerceAtMost(KEEP_MS) }
            Logbook.log("audio builtin: streams=${streams.size} picked=${pick.format}/$kbps/${pick.itag} header=${headers.keys} info=${now - ti} ms total=${now - t0} ms")
            return AudioStream(
                url = pick.content,
                headers = headers,
                mimeType = if (isM4a) "audio/mp4" else "audio/webm",
                durationMs = info.duration.coerceAtLeast(0) * 1000,
                providerId = null,
                manifest = null,
                expiresInMs = expiresInMs,
                bitDepth = null,
                sampleRate = null,
                codec = if (isM4a) "aac" else "opus",
                source = if (kbps != null) "YouTube · $kbps kbps" else "YouTube",
            )
        }
        lastFailure?.let { Logbook.log("audio builtin: every candidate failed for $label: $it") }
        return null
    }
}
