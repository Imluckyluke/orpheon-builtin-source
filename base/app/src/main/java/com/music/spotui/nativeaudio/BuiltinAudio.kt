package com.music.spotui.nativeaudio

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.DownloadFile
import app.myspoti.extensions.TrackInfo
import app.myspoti.host.android.Logbook
import com.music.spotui.data.entity.SongsModel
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

    /** The last address given for a song, so a refused one is not handed out again on retry. */
    private class Last(val url: String, val mime: String?)
    private val lastPicked = java.util.concurrent.ConcurrentHashMap<String, Last>()

    /** Set to false once YouTube answers with no usable audio at all, to tell a refusal from a miss. */
    @Volatile private var lastError: String? = null

    @Volatile private var loaded = false

    /** YouTube's "sign in to confirm you're not a bot" refuses every client for a while; stop hammering it. */
    @Volatile private var botBlockedUntil = 0L

    /** The built-in source is always available (its resolver says when it has nothing). */
    fun available(): Boolean = true

    private fun key(t: TrackInfo) = "${t.id}\u0000${t.title}\u0000${t.artist}\u0000${t.durationMs}"

    /** The YouTube video id of a song that came from the built-in source's own search ("yt_<id>"). */
    private fun directVideoId(track: TrackInfo): String? =
        track.id.takeIf { it.startsWith("yt_") }?.removePrefix("yt_")?.takeIf { it.isNotBlank() }

    /**
     * Search results for the app's search screen, from YouTube Music's songs and then videos:
     * each plays through the built-in source by its own video id (no Spotify match needed).
     */
    suspend fun searchSongs(query: String, limit: Int = 20): List<SongsModel> = runInterruptible(Dispatchers.IO) {
        if (query.isBlank()) return@runInterruptible emptyList()
        val hits = runCatching { YouTubeSource.searchSongs(query, limit) }.getOrElse {
            Logbook.log("audio builtin: search \"$query\" failed: ${it.javaClass.simpleName}: ${it.message}")
            return@runInterruptible emptyList()
        }
        hits.mapNotNull { h ->
            val vid = YouTubeSource.videoId(h.url) ?: return@mapNotNull null
            // The art-track channel's name is the artist's own ("Kanye West - Topic"); keep the
            // artist for the row and for the lyrics lookup. Common upload suffixes leave the title.
            val singer = h.uploader.removeSuffix(" - Topic").trim().ifBlank { "YouTube" }
            val title = h.name.replace(Regex("""(?i)\s*[\[(]\s*(official\s+)?(audio|music video|video|visualizer|lyrics? video|hd|hq|4k)\s*[\])]\s*$"""), "").trim().ifBlank { h.name }
            SongsModel(
                id = ("yt_$vid").hashCode(),
                title = title,
                album = "YouTube",
                singer = singer,
                coverUri = "https://i.ytimg.com/vi/$vid/hqdefault.jpg",
                url = "spotify:track:yt_$vid",
                spotifyTrackId = "yt_$vid",
                explicit = false,
                durationMs = (h.durationSec.coerceAtLeast(0) * 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                albumId = "",
                addedAt = "",
                playable = true,
                artistIds = emptyList(),
            )
        }
    }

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

    /** The session changed (a sign-in): answers from the anonymous session (previews) are dropped, YouTube tried again. */
    fun onSessionChanged() {
        cache.clear()
        lastPicked.clear()
        botBlockedUntil = 0
        Logbook.log("audio builtin: session changed, resolved answers dropped")
    }

    /**
     * The audio of [track], or null when YouTube has no usable match. Blocks on a worker thread.
     * [fresh]: the kept address was refused (expired, gone, 403): resolve again, avoiding the
     * address and, when it was M4A, preferring another container/client.
     */
    suspend fun resolve(track: TrackInfo, fresh: Boolean = false): AudioStream? = runInterruptible(Dispatchers.IO) {
        if (track.title.isBlank()) return@runInterruptible null
        val k = key(track)
        if (fresh) cache.remove(k) else cache[k]?.takeIf { it.fresh }?.let { return@runInterruptible it.stream }
        loadSaved()
        if (!fresh) cache[k]?.takeIf { it.fresh }?.let {
            Logbook.log("audio builtin: ${track.title}: kept answer from earlier still good")
            return@runInterruptible it.stream
        }
        val now = System.currentTimeMillis()
        if (now < botBlockedUntil) {
            // YouTube is bot-checked for now: the third-party fallbacks are asked instead.
            val fallback = runCatching { SolidAudio.resolve(track) }.getOrNull()?.also { cache[k] = Hit(it) }
            if (fallback == null) Logbook.log("audio builtin: ${track.title}: YouTube bot-check cooldown, ${(botBlockedUntil - now) / 1000}s left, no fallback")
            return@runInterruptible fallback
        }
        val avoid = if (fresh) lastPicked[k] else null
        val t0 = now
        // The server relay / public sources go first: they answer in about a second even when
        // YouTube refuses this phone's IP, so a tap and a skip start at once. The on-device
        // YouTube clients are the fallback now, not the first thing tried.
        var s2: AudioStream? = null
        if (track.title.isNotBlank() && track.artist.isNotBlank()) {
            s2 = try {
                SolidAudio.resolve(track)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Logbook.log("audio builtin: sources ${track.title}: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
        }
        if (s2 == null) {
            s2 = try {
                lookup(track, fresh = fresh, avoid = avoid)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                Logbook.log("audio builtin: ${track.title}: FAILED ${t.javaClass.simpleName}: ${t.message}")
                null
            }
        }
        val ms = System.currentTimeMillis() - t0
        if (s2 != null) {
            cache[k] = Hit(s2)
            lastPicked[k] = Last(s2.url, s2.mimeType)
            evict()
            lastError = null
            s2.expiresInMs?.let { left -> if (left > EXPIRE_MARGIN_MS) save(k, s2, System.currentTimeMillis() + left) }
            Logbook.log("audio builtin: ${track.title}: ${s2.source}${if (fresh) " (fresh)" else ""} ($ms ms)")
        } else {
            Logbook.log("audio builtin: ${track.title}: nothing playable ($ms ms${lastError?.let { ", $it" } ?: ""})")
        }
        s2
    }

    /** The best file for a download of [track] (an M4A stream: the app checks its length, then keeps it). */
    suspend fun downloadFile(track: TrackInfo): DownloadFile? {
        val s = resolve(track) ?: return null
        if (s.url.isBlank()) return null
        // SoundCloud's fallback is an HLS playlist: the downloader reads one file, not a playlist.
        if (s.mimeType == "application/x-mpegURL" || com.music.spotui.nativeaudio.HlsCache.isHls(s.url)) return null
        // A 30-second preview is not the song: never saved as a download.
        if ((s.source?.contains("preview", ignoreCase = true) == true)) return null
        val format = when (s.codec?.lowercase()) {
            "flac" -> "flac"
            "mp3" -> "mp3"
            else -> "m4a"
        }
        return DownloadFile(
            url = s.url, manifest = null, headers = s.headers, format = format,
            bitDepth = null, sampleRate = null, sizeHint = null, provider = s.source ?: "YouTube", isrcMatched = false,
        )
    }

    /**
     * The visionOS / iOS clients' addresses, checked before being handed to the player (these
     * clients need no PoToken). Also used when the ordinary extraction is refused by YouTube's
     * "sign in to confirm you're not a bot", which does not touch these clients in the same way.
     */
    private fun clientPick(hitUrl: String, avoid: Last?, label: String, how: String, startedAt: Long, ti: Long, firstOnly: Boolean = false): AudioStream? {
        val vid = YouTubeSource.videoId(hitUrl) ?: return null
        val alt = runCatching { YouTubeSource.clientAudioStreams(vid, firstOnly) }.getOrElse { t ->
            Logbook.log("audio builtin: client fallback $vid: ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        for (pick in alt.asSequence().filter { it.stream.url != avoid?.url }.take(8)) {
            val code = opens(pick.stream.url, pick.stream.headers)
            if (code in 200..299) {
                val now = System.currentTimeMillis()
                val expireAt = urlExpireAt(pick.stream.url)
                val expiresInMs = expireAt.takeIf { it > now + EXPIRE_MARGIN_MS }?.let { (it - now).coerceAtMost(KEEP_MS) }
                val s = pick.stream.copy(expiresInMs = expiresInMs)
                Logbook.log("audio builtin: streams=${alt.size} picked=${pick.format}/${pick.kbps}/${pick.itag} client=${pick.client} code=$code info=${now - ti} ms total=${now - startedAt} ms ($how, $label)")
                return s
            }
            Logbook.log("audio builtin: client ${pick.client}/${pick.itag} refused ($code) for ${label.take(60)}")
        }
        return null
    }

    /** Opens a stream address for a 1 KB range read: the HTTP code, or a negative value when it could not be reached. */
    private fun opens(url: String, headers: Map<String, String>): Int = runCatching {
        com.music.spotui.extensions.MediaHttp
            .open(url, headers = headers, fixed = mapOf("Range" to "bytes=0-1023"), timeoutMs = 8_000)
            .use { it.response.code }
    }.getOrElse { -1 }

    /**
     * Resolves one YouTube watch URL to the best playable audio stream: fetches its info (retried
     * once on a transient failure), picks M4A / AAC first and then any other audio stream.
     */
    private fun streamFor(hitUrl: String, how: String, label: String, startedAt: Long, fresh: Boolean, avoid: Last?): Pair<AudioStream?, String?> {
        val ti = System.currentTimeMillis()
        // A kept address was refused: try another YouTube client's streams first (visionOS / iOS
        // need no PoToken), then NewPipeExtractor's usual streams. Only reached on a refusal.
        // The visionOS / iOS clients' player responses are asked first: they need no PoToken
        // and are not refused by the Android client's bot check, so many songs resolve here
        // even when NewPipeExtractor's ordinary path is blocked.
        clientPick(hitUrl, avoid, label, how, startedAt, ti, firstOnly = true)?.let { return it to null }
        var info: org.schabi.newpipe.extractor.stream.StreamInfo? = null
        var infoErr: Throwable? = null
        for (attempt in 0 until 2) {
            if (attempt > 0) Thread.sleep(400)
            try {
                info = YouTubeSource.info(hitUrl, fresh = fresh)
                infoErr = null
                break
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                infoErr = t
            }
        }
        if (info == null) {
            val failure = "info ${infoErr?.javaClass?.simpleName}: ${infoErr?.message}"
            Logbook.log("audio builtin: info failed for $hitUrl ($how, ${System.currentTimeMillis() - ti} ms): $failure")
            // YouTube's bot check refuses the ordinary clients for some videos; the visionOS /
            // iOS clients may still answer. Checked before the song is given up on.
            clientPick(hitUrl, avoid, label, how, startedAt, ti)?.let { return it to null }
            if (failure.contains("SignInConfirmNotBot", ignoreCase = true)) {
                botBlockedUntil = System.currentTimeMillis() + 60_000
                Logbook.log("audio builtin: YouTube bot check; no more tries for 60 s")
            }
            return null to failure
        }
        // A refused address is skipped; a fresh retry prefers another container (WebM/Opus) over
        // more M4A addresses from the same refused family.
        val allStreams = info.audioStreams.orEmpty().filter { !it.content.isNullOrBlank() }
        val streams = allStreams.filter { avoid == null || it.content != avoid.url }.ifEmpty { allStreams }
        if (streams.isEmpty()) {
            val failure = "no audio stream in $hitUrl (videoStreams=${info.videoStreams.orEmpty().size})"
            Logbook.log("audio builtin: $failure ($how, ${System.currentTimeMillis() - ti} ms)")
            return null to failure
        }
        // M4A (AAC) first: it plays everywhere; any other audio stream (Opus/WebM) second.
        val m4a = streams.filter { it.format == MediaFormat.M4A }
            .sortedByDescending { it.averageBitrate.takeIf { b -> b in 1..320 } ?: 0 }
        val other = streams.filter { it.format != MediaFormat.M4A }.sortedByDescending { it.averageBitrate }
        // On a fresh retry the refused family is left for the end, and every address is checked
        // before one is handed to the player, so a still-refused address is never retried.
        val ordered = if (fresh && avoid?.mime == "audio/mp4") other + m4a else m4a + other
        val pick = if (fresh) {
            var chosen: org.schabi.newpipe.extractor.stream.AudioStream? = null
            for (c in ordered.take(6)) {
                val code = opens(c.content, MusicVideoController.streamHeaders(c.content))
                if (code in 200..299) { chosen = c; break }
                Logbook.log("audio builtin: itag ${c.itag} refused ($code) for ${label.take(60)}")
            }
            chosen
        } else ordered.firstOrNull()
        if (pick == null) {
            val failure = "every stream refused in $hitUrl"
            Logbook.log("audio builtin: $failure ($how, ${System.currentTimeMillis() - ti} ms)")
            return null to failure
        }
        val headers = MusicVideoController.streamHeaders(pick.content)
        val kbps = pick.averageBitrate.takeIf { it > 0 }
        val isM4a = pick.format == MediaFormat.M4A
        val expireAt = urlExpireAt(pick.content)
        val now = System.currentTimeMillis()
        val expiresInMs = expireAt.takeIf { it > now + EXPIRE_MARGIN_MS }?.let { (it - now).coerceAtMost(KEEP_MS) }
        Logbook.log("audio builtin: streams=${streams.size} picked=${pick.format}/$kbps/${pick.itag} header=${headers.keys} info=${now - ti} ms total=${now - startedAt} ms ($label)")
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
        ) to null
    }

    private fun lookup(track: TrackInfo, fresh: Boolean, avoid: Last?): AudioStream? {
        val t0 = System.currentTimeMillis()
        val label = "${track.title} — ${track.artist} (${track.durationMs} ms)"
        val direct = directVideoId(track)
        if (direct != null) {
            val url = "https://www.youtube.com/watch?v=$direct"
            Logbook.log("audio builtin: direct YouTube $direct for $label")
            val (stream, failure) = streamFor(url, "direct", label, t0, fresh, avoid)
            if (stream == null) lastError = failure
            return stream
        }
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
        if (candidates.isEmpty() || fresh) {
            // On a retry the first video's addresses were all refused: other uploads of the same
            // recording (a label's, the artist's own) may still play.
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
        var extraAdded = false
        var i = 0
        while (i < candidates.size && i < 6) {
            val (hit, how) = candidates[i++]
            val (stream, failure) = streamFor(hit.url, how, label, t0, fresh, avoid)
            if (stream != null) return stream
            lastFailure = failure
            // This upload is refused by YouTube's bot check: try the song's other uploads too.
            if (!extraAdded && failure?.contains("SignInConfirmNotBot", true) == true) {
                extraAdded = true
                runCatching { YouTubeSource.audioCandidates(track.title, track.artist, track.durationMs) }
                    .getOrNull().orEmpty().forEach { add(it, "retry") }
            }
        }
        lastFailure?.let { Logbook.log("audio builtin: every candidate failed for $label: $it") }
        return null
    }
}
