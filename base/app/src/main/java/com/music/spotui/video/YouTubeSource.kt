package com.music.spotui.video

import com.music.spotui.data.offline.InterruptibleHttp
import app.myspoti.host.android.Logbook

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.Locale
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import app.myspoti.extensions.AudioStream

/**
 * YouTube side of music videos, through NewPipeExtractor (as Spotui / NewPipe do):
 * find the track's YouTube Music "song" (same master as Spotify) and its official
 * music video, and resolve their streams.
 */
object YouTubeSource {
    private const val TAG = "MusicVideo"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    val http: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(com.music.spotui.data.DataSaver.interceptor)
        // A VPN's fake DNS answering youtube.com with a local, closed address is bypassed here.
        .dns(YouTubeDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** The YouTube Music session's cookies, when the user signed in: requests then belong to the account. */
    @Volatile private var cookieHeader: String? = null

    fun setCookie(header: String?) {
        cookieHeader = header?.takeIf { it.isNotBlank() }
    }

    /** Reads the YouTube Music session's cookies (needs the app's WebView profile) and keeps them. */
    suspend fun refreshCookies() {
        if (!com.music.spotui.di.YtmRuntime.chosen || !com.music.spotui.di.YtmRuntime.signedIn) {
            cookieHeader = null
            return
        }
        val c = try {
            com.music.spotui.di.YtmRuntime.host.header("https://www.youtube.com/")
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
        }
        cookieHeader = c?.takeIf { it.isNotBlank() }
    }

    private fun withCookies(b: okhttp3.Request.Builder, url: String) {
        val c = cookieHeader ?: return
        val host = url.substringAfter("://", "").substringBefore('/').lowercase()
        if (!(host.endsWith("youtube.com") || host.endsWith("google.com") || host.endsWith("googleapis.com"))) return
        b.header("Cookie", c)
        // Google's own authentication header, derived from the SAPISID cookie: cookies alone are
        // not enough for the InnerTube player endpoints of a signed-in session.
        val sapisid = cookieValue(c, "SAPISID") ?: cookieValue(c, "__Secure-3PAPISID") ?: return
        val timestamp = System.currentTimeMillis() / 1000
        val origin = if (host.contains("music.youtube.com")) "https://music.youtube.com" else "https://www.youtube.com"
        val digest = java.security.MessageDigest.getInstance("SHA-1")
            .digest("$timestamp $sapisid $origin".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        b.header("Authorization", "SAPISIDHASH ${timestamp}_$digest")
        b.header("X-Goog-AuthUser", "0")
    }

    private fun cookieValue(header: String, name: String): String? = header.split(';')
        .map { it.trim() }
        .firstOrNull { it.substringBefore('=').trim() == name }
        ?.substringAfter('=', "")
        ?.takeIf { it.isNotBlank() }

    /** Whether a signed-in YouTube Music session's cookies are in use (for diagnostics). */
    fun hasSessionCookies(): Boolean = !cookieHeader.isNullOrBlank()

    @Volatile private var ready = false
    @Volatile private var extractorLocale = ""
    private val infoCache = SingleFlightCache<String, StreamInfo>(24, 30 * 60_000L)
    private val typeCache = SingleFlightCache<String, String>(128, 6 * 3_600_000L)
    private val staticCache = SingleFlightCache<String, Boolean>(64, 6 * 3_600_000L)
    private val searchCache = SingleFlightCache<String, List<Hit>>(24, 2 * 60_000L)
    private class Undecidable : IOException("Video classification unavailable")

    private fun <T> optionalExtraction(name: String, block: () -> T): T? = try {
        checkInterrupted()
        block()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        if (t is InterruptedException || Thread.currentThread().isInterrupted) {
            Thread.currentThread().interrupt()
            if (t is InterruptedException) throw t
            throw InterruptedException("Video metadata extraction interrupted").apply { initCause(t) }
        }
        Log.w(TAG, "$name failed: ${t.javaClass.simpleName}")
        null
    }

    private fun init() {
        if (ready) return
        synchronized(this) {
            if (ready) return
            val loc = Locale.getDefault()
            extractorLocale = loc.toLanguageTag()
            NewPipe.init(OkDownloader, Localization(loc.language, loc.country.ifBlank { null }), ContentCountry(loc.country.ifBlank { "US" }))
            // On-device BotGuard poTokens (the same machinery yt-dlp's bgutil supplies): YouTube's
            // "sign in to confirm you're not a bot" answers the ordinary clients without them.
            runCatching {
                org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
                    .setPoTokenProvider(com.music.spotui.nativeaudio.potoken.NewPipePoTokenGenerator())
            }.onFailure { Log.w(TAG, "poToken provider not set: ${it.javaClass.simpleName}") }
            ready = true
            app.myspoti.host.android.MyspotiRuntime.scope.launch { runCatching { refreshCookies() } }
        }
    }

    private object OkDownloader : Downloader() {
        override fun execute(request: Request): Response {
            val body = request.dataToSend()?.toRequestBody()
            val b = okhttp3.Request.Builder()
                .url(request.url())
                .method(request.httpMethod(), body)
                .header("User-Agent", UA)
            request.headers().forEach { (k, values) ->
                b.removeHeader(k)
                values.forEach { b.addHeader(k, it) }
            }
            withCookies(b, request.url())
            return InterruptibleHttp.read(http.newCall(b.build())) { r ->
                Response(
                    r.code, r.message, r.headers.toMultimap(),
                    r.body?.string(), r.request.url.toString(),
                )
            }
        }
    }

    data class Hit(val url: String, val name: String, val uploader: String, val durationSec: Long)

    // "$" read as "s" in names: "Bu$hi" is the channel "BUSHI", "A$AP" is "ASAP".
    private fun folded(s: String) = java.text.Normalizer.normalize(s.replace('$', 's'), java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "").lowercase(Locale.ROOT)

    private fun norm(s: String) = folded(s)
        .replace(Regex("""\(.*?\)|\[.*?]"""), " ")
        .replace(Regex("""\b(?:feat|ft)\.?(?=\s|$)|\b(?:official|music|video|audio|clip|lyrics?)\b"""), " ")
        .filter { it.isLetterOrDigit() }

    private fun search(query: String, filter: String): List<Hit> {
        checkInterrupted()
        init()
        val key = "$filter\u0000$query\u0000$extractorLocale"
        return searchCache.get(key) {
            // Extractors are mutable and never shared; only a completed list of immutable Hits is cached.
            val ext = ServiceList.YouTube.getSearchExtractor(query, listOf(filter), "")
            ext.fetchPage()
            checkInterrupted()
            ext.initialPage.items.filterIsInstance<StreamInfoItem>().map {
                Hit(it.url.replace("://music.youtube.com/", "://www.youtube.com/"), it.name, it.uploaderName.orEmpty(), it.duration)
            }
        }
    }

    private fun elided(s: String) = s.replace(Regex("""(?<=\p{L})['’](?=\p{L})"""), "")

    /** The YouTube Music "song" of the track (Topic / art track), duration within 3 s. */
    fun findSong(title: String, artist: String, durationMs: Long): Hit? {
        val main = artist.substringBefore(",").trim()
        val hits = search("$title $main", YoutubeSearchQueryHandlerFactory.MUSIC_SONGS)
        return hits.firstOrNull { h ->
            val nameOk = titleMatches(h.name, title)
            val durOk = durationMs <= 0 || kotlin.math.abs(h.durationSec * 1000 - durationMs) <= 3000
            nameOk && durOk && sameArtist(h, main)
        }
    }

    private val excluded = Regex("""(?i)\b(lyrics?|paroles|cover|remix(?:ed)?|reaction|karaok[eé]|slowed|sped ?up|nightcore|8d|instrumentale?|extended|tutorial|piano|guitar|mashup|medley|tribute|fanmade)\b""")

    /** Title words that must appear in a candidate's name (most of them). */
    private fun titleMatches(candidate: String, title: String): Boolean {
        // An elided word stays one word ("J'SAVAIS" is "jsavais", not "savais", which
        // "Si tu savais" also holds).
        val words = elided(folded(title)).replace(Regex("""\(.*?\)|\[.*?]|\b(?:feat|ft)\.?\s+.*"""), " ")
            .split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length > 1 }
        if (words.isEmpty()) return norm(candidate).contains(norm(title))
        val candidateWords = elided(folded(candidate)).split(Regex("""[^\p{L}\p{N}]+""")).toSet()
        // 80% of the title's words: "Alan Ke Nistam" is not "Alan Ke Aslan", "Funk Triste" is
        // not "Funk Triste (Ao Vivo)" (the version word is in brackets and ignored).
        return words.count { it in candidateWords } >= (words.size * 0.8)
    }

    /**
     * Possible music videos for the track, best first: YouTube Music's videos, then a
     * plain YouTube search (clips posted by a label, a radio, a collective…). The
     * channel is not trusted; [MusicVideoController] keeps the one whose soundtrack
     * really aligns with the song.
     */
    suspend fun videoCandidates(title: String, artist: String, durationMs: Long): List<Hit> = coroutineScope {
        val main = artist.substringBefore(",").trim()
        val music = async(Dispatchers.IO) { runInterruptible { search("$title $main", YoutubeSearchQueryHandlerFactory.MUSIC_VIDEOS) } }
        val plain = async(Dispatchers.IO) { runInterruptible { search("$title $main clip officiel official video", YoutubeSearchQueryHandlerFactory.VIDEOS) } }
        val pool = (music.await().take(6) + plain.await().take(8)).distinctBy { it.url }
        // Artist, title, no other version, length near the track's; the official clips first (MusicVideoMatch).
        MusicVideoMatch.rank(title, artist, durationMs, pool.map { MusicVideoMatch.Entry(it.name, it.uploader, it.durationSec) })
            .map { pool[it] }
    }

    /** A YouTube upload of the plain song (official audio) when YouTube Music has none. */
    fun findAudio(title: String, artist: String, durationMs: Long): Hit? {
        val main = artist.substringBefore(",").trim()
        val hits = search("$title $main audio", YoutubeSearchQueryHandlerFactory.VIDEOS)
        return hits.firstOrNull { h ->
            titleMatches(h.name, title) && !excluded.containsMatchIn(h.name) &&
                (sameArtist(h, main) || officialChannel(h) || artistInTitle(h, main)) &&
                durationMs > 0 && kotlin.math.abs(h.durationSec * 1000 - durationMs) <= 2500
        }
    }

    /**
     * Relaxed candidates for the built-in audio source when the strict song / audio match found
     * nothing: the title's words, no lyric / cover / remix upload, length near the track's
     * (8 s at most when known), closest length first, the artist's own channel first. When the
     * artist does not help (wrong catalog metadata) the title alone is searched, with a wider
     * length tolerance.
     */
    fun audioCandidates(title: String, artist: String, durationMs: Long): List<Hit> {
        val main = artist.substringBefore(",").trim()
        fun rank(hits: List<Hit>, windowMs: Long, officialOnly: Boolean): List<Hit> = hits
            .filter { it.durationSec > 0 && it.name.isNotBlank() && titleMatches(it.name, title) && !excluded.containsMatchIn(it.name) }
            .filter { h -> !officialOnly || sameArtist(h, main) || officialChannel(h) || artistInTitle(h, main) }
            .filter { durationMs <= 0 || kotlin.math.abs(it.durationSec * 1000 - durationMs) <= windowMs }
            .sortedBy { h ->
                val d = if (durationMs > 0) kotlin.math.abs(h.durationSec * 1000 - durationMs) else 0L
                d - (if (sameArtist(h, main)) 1_500 else 0) - (if (officialChannel(h)) 1_000 else 0)
            }
            .distinctBy { it.url }

        val music = runCatching { search("$title $main", YoutubeSearchQueryHandlerFactory.MUSIC_SONGS) }.getOrElse { emptyList() }
        val plain = runCatching { search("$title $main audio", YoutubeSearchQueryHandlerFactory.VIDEOS) }.getOrElse { emptyList() }
        val strict = rank(music + plain, 8_000, officialOnly = true)
        if (strict.isNotEmpty()) return strict.take(4)

        // The artist metadata may be wrong: title alone, but only a tight length match from an
        // official channel (or the same artist) is accepted. Otherwise nothing, rather than a
        // different song that happens to share a word ("Funk Triste" by another artist).
        val byTitleMusic = runCatching { search(title, YoutubeSearchQueryHandlerFactory.MUSIC_SONGS) }.getOrElse { emptyList() }
        val byTitleVideo = runCatching { search("$title audio", YoutubeSearchQueryHandlerFactory.VIDEOS) }.getOrElse { emptyList() }
        return rank(byTitleMusic + byTitleVideo, 5_000, officialOnly = true).take(2)
    }

    /**
     * Search results from YouTube for the built-in source's own search: YouTube Music's songs
     * first, then other videos, playable ones only (a known length, not a multi-hour mix).
     *
     * Originals come first: an upload from the artist's own auto-generated channel ("Artist -
     * Topic", the art track) or a "VEVO" channel, then official audio/video uploads. Covers,
     * remixes, lyric videos, karaoke, reactions and slowed/nightcore versions are left out
     * unless the query itself asks for that kind (searching "song cover" still shows covers).
     */
    fun searchSongs(query: String, limit: Int = 20): List<Hit> {
        checkInterrupted()
        val music = runCatching { search(query, YoutubeSearchQueryHandlerFactory.MUSIC_SONGS) }.getOrElse { emptyList() }
        val videos = if (music.size >= limit) emptyList() else runCatching { search(query, YoutubeSearchQueryHandlerFactory.VIDEOS) }.getOrElse { emptyList() }
        val fromMusic = music.mapNotNull { videoId(it.url) }.toHashSet()
        val asked = folded(query)

        fun keep(h: Hit): Boolean {
            if (h.durationSec !in 1..7200 || h.name.isBlank() || videoId(h.url) == null) return false
            val title = folded(h.name)
            // What the upload says between brackets, where a version is named ("(Cover)",
            // "(Live at …)", "(Remix)"); a song actually called "Live Forever" is not dropped.
            val brackets = Regex("""[\[(]([^)\]]*)[)\]]""").findAll(title)
                .joinToString(" ") { it.groupValues[1] }
            // Keep a kind when the user asked for it; drop the version otherwise.
            if ("cover" !in asked && (Regex("""\bcover\b""").containsMatchIn(brackets) || title.contains("cover by") || title.contains("cover version"))) return false
            if ("live" !in asked && (Regex("""\blive\b""").containsMatchIn(brackets) || Regex("""\blive (at|from|performance|version)\b""").containsMatchIn(title))) return false
            if ("remix" !in asked && Regex("""\bremix\b""").containsMatchIn(brackets)) return false
            if ("parody" !in asked && Regex("""\bparody\b""").containsMatchIn(brackets)) return false
            if ("lyric" !in asked && Regex("""\blyric""").containsMatchIn(title)) return false
            if (Regex("""\b(karaoke|instrumental|slowed|sped ?up|nightcore|extended)\b""").containsMatchIn(brackets)) return false
            if (Regex("""\b8d audio\b|\breaction video\b|\bpiano cover\b|\bguitar cover\b|\btutorial\b|\bparoles\b|\bletra\b""").containsMatchIn(title)) return false
            return true
        }

        fun score(h: Hit): Int {
            val title = folded(h.name)
            val up = folded(h.uploader)
            var s = 0
            // The artist's own auto-generated art track: the original recording.
            if (up.endsWith("- topic")) s += 6
            if (up.contains("vevo")) s += 4
            if (Regex("""\bofficial (audio|music video|video|visualizer)\b""").containsMatchIn(title)) s += 3
            if (Regex("""\baudio\b""").containsMatchIn(title)) s += 1
            if (h.durationSec in 45..900) s += 1
            if (videoId(h.url)?.let { it in fromMusic } == true) s += 2
            if (Regex("""\b(hd|hq|4k|remaster(ed)?)\b""").containsMatchIn(title)) s -= 1
            return s
        }

        // A stable sort keeps YouTube's own relevance order within equal scores (music before videos).
        return (music + videos)
            .distinctBy { videoId(it.url) }
            .filter(::keep)
            .sortedWith(compareByDescending(::score))
            .take(limit)
    }

    /** Completed metadata is shared read-only; never mutate its streams or the returned StreamInfo. */
    fun info(url: String, fresh: Boolean = false): StreamInfo {
        checkInterrupted()
        init()
        val canonical = YouTubeUrlKey.canonicalUrl(url)
        return infoCache.get(YouTubeUrlKey.cacheKey(url, extractorLocale), fresh) {
            StreamInfo.getInfo(ServiceList.YouTube, canonical)
        }
    }

    /** An audio stream from a specific YouTube client (used when the ordinary one was refused). */
    class ClientAudio(val client: String, val itag: Int, val format: String, val kbps: Int?, val stream: AudioStream)

    /**
     * Audio streams from YouTube's ANDROID_VR player response (the Oculus client), asked straight
     * from InnerTube. It often answers where the Android / visionOS clients are refused by
     * YouTube's "sign in to confirm you're not a bot" check, and its addresses are plain (no
     * signature to deobfuscate). Used first by the built-in source.
     */
    private fun clientOrder(): Comparator<ClientAudio> = compareBy<ClientAudio> {
        if (it.format == "M4A") {
            if (it.kbps != null && it.kbps in 1..320) 0 else 1
        } else 2
    }.thenByDescending { it.kbps ?: 0 }

    private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"

    /**
     * The WEB client's streams, with the player and streaming poTokens minted on the device by
     * the BotGuard WebView (see potoken/). This is the same pair the YouTube website sends; it is
     * how a request answers when the ordinary clients are refused with "sign in to confirm you're
     * not a bot".
     */
    private fun webStreams(videoId: String): List<ClientAudio> {
        init()
        checkInterrupted()
        val tokens = runCatching {
            com.music.spotui.nativeaudio.potoken.NewPipePoTokenGenerator().getWebClientPoToken(videoId)
        }.getOrElse {
            Logbook.log("audio builtin: client web_pot token failed: ${it.javaClass.simpleName}: ${it.message}")
            null
        } ?: return emptyList()
        val loc = Locale.getDefault()
        val sigTs = runCatching {
            org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)
        }.getOrNull() ?: 0
        val body = buildJsonObject {
            put("context", buildJsonObject {
                put("client", buildJsonObject {
                    put("clientName", JsonPrimitive("WEB"))
                    put("clientVersion", JsonPrimitive(org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getClientVersion()))
                    put("hl", JsonPrimitive(loc.language.ifBlank { "en" }))
                    put("gl", JsonPrimitive(loc.country.ifBlank { "US" }))
                    put("visitorData", JsonPrimitive(tokens.visitorData))
                })
            })
            put("videoId", JsonPrimitive(videoId))
            put("contentCheckOk", JsonPrimitive(true))
            put("racyCheckOk", JsonPrimitive(true))
            put("serviceIntegrityDimensions", buildJsonObject { put("poToken", JsonPrimitive(tokens.playerRequestPoToken)) })
            put("playbackContext", buildJsonObject {
                put("contentPlaybackContext", buildJsonObject { put("signatureTimestamp", JsonPrimitive(sigTs)) })
            })
        }
        val req = okhttp3.Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false")
            .post(body.toString().toRequestBody())
            .header("Content-Type", "application/json")
            .header("User-Agent", WEB_UA)
            .also { withCookies(it, "https://www.youtube.com/youtubei/v1/player") }
            .build()
        val text = InterruptibleHttp.read(http.newCall(req)) {
            if (!it.isSuccessful) throw IOException("WEB player HTTP ${it.code}")
            it.body?.string().orEmpty()
        }
        val root = Json { ignoreUnknownKeys = true; isLenient = true }.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        val status = ((root["playabilityStatus"] as? JsonObject)?.get("status") as? JsonPrimitive)?.content
        if (status != "OK") {
            Logbook.log("audio builtin: client web_pot $videoId: ${status ?: "no status"}")
            return emptyList()
        }
        val formats = ((root["streamingData"] as? JsonObject)?.get("adaptiveFormats") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        val player = Class.forName("org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager")
        val out = ArrayList<ClientAudio>()
        for (f in formats) {
            fun str(k: String) = (f[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val mime = str("mimeType").orEmpty()
            if (!mime.startsWith("audio/")) continue
            var u = str("url")
            if (u == null) {
                val cipher = str("signatureCipher") ?: str("cipher") ?: continue
                val params = cipher.split("&").mapNotNull { kv ->
                    val kvp = kv.split("=", limit = 2)
                    if (kvp.size == 2) kvp[0] to java.net.URLDecoder.decode(kvp[1], "UTF-8") else null
                }.toMap()
                val rawUrl = params["url"] ?: continue
                val sig = params["s"]?.takeIf { it.isNotEmpty() }?.let { value ->
                    runCatching {
                        player.getMethod("deobfuscateSignature", String::class.java, String::class.java)
                            .invoke(null, videoId, value) as? String
                    }.getOrNull()
                }
                u = if (sig != null) rawUrl + "&" + (params["sp"] ?: "signature") + "=" + sig else rawUrl
            }
            val deob = runCatching {
                player.getMethod("getUrlWithThrottlingParameterDeobfuscated", String::class.java, String::class.java)
                    .invoke(null, videoId, u) as? String
            }.getOrNull() ?: continue
            var url = deob
            if (!url.contains("&pot=") && !tokens.streamingDataPoToken.isNullOrBlank()) url += "&pot=" + tokens.streamingDataPoToken
            val itag = (f["itag"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
            val bitrate = (f["bitrate"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val kbps = bitrate.takeIf { it > 0 }?.div(1000)
            val mimeType = when {
                mime.startsWith("audio/mp4") -> "audio/mp4"
                mime.startsWith("audio/webm") -> "audio/webm"
                else -> mime.substringBefore(';')
            }
            val codec = when {
                mime.contains("mp4a") -> "aac"
                mime.contains("opus") -> "opus"
                else -> null
            }
            out += ClientAudio(
                "web_pot", itag, if (mimeType == "audio/mp4") "M4A" else "WebM", kbps,
                AudioStream(
                    url = url, headers = mapOf("User-Agent" to WEB_UA), mimeType = mimeType,
                    durationMs = (f["approxDurationMs"] as? JsonPrimitive)?.content?.toLongOrNull(),
                    providerId = null, manifest = null, expiresInMs = null, bitDepth = null, sampleRate = null,
                    codec = codec, source = if (kbps != null) "YouTube · $kbps kbps" else "YouTube",
                ),
            )
        }
        return out
    }

    /**
     * The signed-in YouTube Music web client (WEB_REMIX), with the on-device BotGuard poToken and
     * the session's cookies. It is the client that keeps answering on networks YouTube flags for
     * the anonymous clients (the same path InnerTubeX/LastWave use); slower, so it is asked last.
     */
    private fun webRemixStreams(videoId: String): List<ClientAudio> {
        init()
        checkInterrupted()
        val tokens = runCatching {
            com.music.spotui.nativeaudio.potoken.NewPipePoTokenGenerator().getWebClientPoToken(videoId)
        }.getOrElse {
            Logbook.log("audio builtin: client web_remix token failed: ${it.javaClass.simpleName}")
            null
        } ?: return emptyList()
        val loc = Locale.getDefault()
        val sigTs = runCatching {
            org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)
        }.getOrNull() ?: 0
        val body = buildJsonObject {
            put("context", buildJsonObject {
                put("client", buildJsonObject {
                    put("clientName", JsonPrimitive("WEB_REMIX"))
                    put("clientVersion", JsonPrimitive("1.20250929.01.00"))
                    put("hl", JsonPrimitive(loc.language.ifBlank { "en" }))
                    put("gl", JsonPrimitive(loc.country.ifBlank { "US" }))
                    put("visitorData", JsonPrimitive(tokens.visitorData))
                })
            })
            put("videoId", JsonPrimitive(videoId))
            put("contentCheckOk", JsonPrimitive(true))
            put("racyCheckOk", JsonPrimitive(true))
            put("serviceIntegrityDimensions", buildJsonObject { put("poToken", JsonPrimitive(tokens.playerRequestPoToken)) })
            put("playbackContext", buildJsonObject {
                put("contentPlaybackContext", buildJsonObject { put("signatureTimestamp", JsonPrimitive(sigTs)) })
            })
        }
        val req = okhttp3.Request.Builder()
            .url("https://music.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false")
            .post(body.toString().toRequestBody())
            .header("Content-Type", "application/json")
            .header("User-Agent", WEB_UA)
            .header("Origin", "https://music.youtube.com")
            .also { withCookies(it, "https://music.youtube.com/youtubei/v1/player") }
            .build()
        val root = runCatching {
            val text = InterruptibleHttp.read(http.newCall(req)) {
                if (!it.isSuccessful) throw IOException("WEB_REMIX player HTTP ${it.code}")
                it.body?.string().orEmpty()
            }
            Json { ignoreUnknownKeys = true; isLenient = true }.parseToJsonElement(text) as? JsonObject
        }.getOrElse { t ->
            Logbook.log("audio builtin: client web_remix failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } ?: return emptyList()
        val status = ((root["playabilityStatus"] as? JsonObject)?.get("status") as? JsonPrimitive)?.content
        if (status != "OK") {
            Logbook.log("audio builtin: client web_remix $videoId: ${status ?: "no status"}")
            return emptyList()
        }
        val formats = ((root["streamingData"] as? JsonObject)?.get("adaptiveFormats") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        val player = Class.forName("org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager")
        val out = ArrayList<ClientAudio>()
        for (f in formats) {
            fun str(k: String) = (f[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val mime = str("mimeType").orEmpty()
            if (!mime.startsWith("audio/")) continue
            var u = str("url")
            if (u == null) {
                val cipher = str("signatureCipher") ?: str("cipher") ?: continue
                val params = cipher.split("&").mapNotNull { kv ->
                    val p = kv.split("=", limit = 2)
                    if (p.size == 2) p[0] to java.net.URLDecoder.decode(p[1], "UTF-8") else null
                }.toMap()
                val raw = params["url"] ?: continue
                val sig = params["s"]?.takeIf { it.isNotEmpty() }?.let { value ->
                    runCatching { player.getMethod("deobfuscateSignature", String::class.java, String::class.java).invoke(null, videoId, value) as? String }.getOrNull()
                }
                u = if (sig != null) raw + "&" + (params["sp"] ?: "signature") + "=" + sig else raw
            }
            val deob = runCatching {
                player.getMethod("getUrlWithThrottlingParameterDeobfuscated", String::class.java, String::class.java)
                    .invoke(null, videoId, u) as? String
            }.getOrNull() ?: continue
            var url = deob
            if (!url.contains("&pot=") && !tokens.streamingDataPoToken.isNullOrBlank()) url += "&pot=" + tokens.streamingDataPoToken
            val itag = (f["itag"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
            val bitrate = (f["bitrate"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val kbps = bitrate.takeIf { it > 0 }?.div(1000)
            val mimeType = when {
                mime.startsWith("audio/mp4") -> "audio/mp4"
                mime.startsWith("audio/webm") -> "audio/webm"
                else -> mime.substringBefore(';')
            }
            val codec = when {
                mime.contains("mp4a") -> "aac"
                mime.contains("opus") -> "opus"
                else -> null
            }
            out += ClientAudio(
                "web_remix", itag, if (mimeType == "audio/mp4") "M4A" else "WebM", kbps,
                AudioStream(
                    url = url, headers = mapOf("User-Agent" to WEB_UA), mimeType = mimeType,
                    durationMs = (f["approxDurationMs"] as? JsonPrimitive)?.content?.toLongOrNull(),
                    providerId = null, manifest = null, expiresInMs = null, bitDepth = null, sampleRate = null,
                    codec = codec, source = if (kbps != null) "YouTube · $kbps kbps" else "YouTube",
                ),
            )
        }
        return out
    }

    private fun androidVrStreams(videoId: String): List<ClientAudio> {
        init()
        checkInterrupted()
        val loc = Locale.getDefault()
        val localization = Localization(loc.language, loc.country.ifBlank { null })
        val ua = org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getAndroidUserAgent(localization)
        val client = buildJsonObject {
            put("clientName", JsonPrimitive("ANDROID_VR"))
            put("clientVersion", JsonPrimitive("1.60.19"))
            put("androidSdkVersion", JsonPrimitive(32))
            put("osName", JsonPrimitive("Android"))
            put("osVersion", JsonPrimitive("12"))
            put("hl", JsonPrimitive(loc.language.ifBlank { "en" }))
            put("gl", JsonPrimitive(loc.country.ifBlank { "US" }))
        }
        val body = buildJsonObject {
            put("context", buildJsonObject { put("client", client) })
            put("videoId", JsonPrimitive(videoId))
            put("contentCheckOk", JsonPrimitive(true))
            put("racyCheckOk", JsonPrimitive(true))
        }
        val req = okhttp3.Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false")
            .post(body.toString().toRequestBody())
            .header("Content-Type", "application/json")
            .header("User-Agent", ua)
            .also { withCookies(it, "https://www.youtube.com/youtubei/v1/player") }
            .build()
        val text = InterruptibleHttp.read(http.newCall(req)) {
            if (!it.isSuccessful) throw IOException("ANDROID_VR player HTTP ${it.code}")
            it.body?.string().orEmpty()
        }
        val root = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
            .parseToJsonElement(text) as? JsonObject ?: return emptyList()
        val status = ((root["playabilityStatus"] as? JsonObject)?.get("status") as? JsonPrimitive)?.content
        if (status != "OK") {
            if (status != null) Logbook.log("audio builtin: client android_vr $videoId: $status")
            return emptyList()
        }
        val formats = ((root["streamingData"] as? JsonObject)?.get("adaptiveFormats") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        val out = ArrayList<ClientAudio>()
        for (f in formats) {
            fun str(k: String) = (f[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val mime = str("mimeType").orEmpty()
            if (!mime.startsWith("audio/")) continue
            val u = str("url") ?: continue
            val itag = (f["itag"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
            val bitrate = (f["bitrate"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val kbps = bitrate.takeIf { it > 0 }?.div(1000)
            val mimeType = when {
                mime.startsWith("audio/mp4") -> "audio/mp4"
                mime.startsWith("audio/webm") -> "audio/webm"
                else -> mime.substringBefore(';')
            }
            val codec = when {
                mime.contains("mp4a") -> "aac"
                mime.contains("opus") -> "opus"
                else -> null
            }
            out += ClientAudio(
                "android_vr", itag, if (mimeType == "audio/mp4") "M4A" else "WebM", kbps,
                AudioStream(
                    url = u, headers = MusicVideoController.streamHeaders(u), mimeType = mimeType,
                    durationMs = str("approxDurationMs")?.toLongOrNull(), providerId = null, manifest = null,
                    expiresInMs = null, bitDepth = null, sampleRate = null, codec = codec,
                    source = if (kbps != null) "YouTube · $kbps kbps" else "YouTube",
                ),
            )
        }
        return out
    }

    /**
     * Audio streams straight from YouTube's visionOS and iOS player responses (the clients
     * NewPipeExtractor uses without a PoToken). Used as a second opinion when the ordinary
     * resolution's address is refused (HTTP 403), typically a video whose ANDROID client
     * address needs a token; a fresh client address then plays. Best (M4A 128) first.
     */
    fun clientAudioStreams(videoId: String, firstOnly: Boolean = false): List<ClientAudio> {
        if (videoId.isBlank()) return emptyList()
        init()
        checkInterrupted()
        val loc = Locale.getDefault()
        val localization = Localization(loc.language, loc.country.ifBlank { null })
        val country = ContentCountry(loc.country.ifBlank { "US" })
        val helper = Class.forName("org.schabi.newpipe.extractor.services.youtube.YoutubeStreamHelper")
        val parsing = Class.forName("org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper")
        val player = Class.forName("org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager")
        val jsonWriter = Class.forName("com.grack.nanojson.JsonWriter")
        val cpn = parsing.getMethod("generateContentPlaybackNonce").invoke(null) as String
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        val poTokenClass = runCatching { Class.forName("org.schabi.newpipe.extractor.services.youtube.PoTokenResult") }.getOrNull()

        fun decodeUrl(id: String, f: JsonObject): String? {
            fun str(k: String) = (f[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            var u = str("url")
            if (u == null) {
                val cipherStr = str("signatureCipher") ?: str("cipher") ?: return null
                val params = cipherStr.split("&").mapNotNull { kv ->
                    val p = kv.split("=", limit = 2)
                    if (p.size == 2) p[0] to java.net.URLDecoder.decode(p[1], "UTF-8") else null
                }.toMap()
                val rawUrl = params["url"] ?: return null
                val sig = params["s"]?.takeIf { it.isNotEmpty() }?.let { s ->
                    player.getMethod("deobfuscateSignature", String::class.java, String::class.java)
                        .invoke(null, id, s) as? String
                }
                u = if (sig != null) rawUrl + "&" + (params["sp"] ?: "signature") + "=" + sig else rawUrl
            }
            val deob = runCatching {
                player.getMethod("getUrlWithThrottlingParameterDeobfuscated", String::class.java, String::class.java)
                    .invoke(null, id, u) as? String
            }.getOrNull()
            if (deob == null) return null
            return if (deob.contains("&cpn=")) deob else deob + "&cpn=" + cpn
        }

        val allOut = ArrayList<ClientAudio>()
        // The Oculus client first: it answers where the others are bot-checked, with plain URLs.
        val vr = runCatching { androidVrStreams(videoId) }.getOrElse { t ->
            Logbook.log("audio builtin: client android_vr failed: ${t.javaClass.simpleName}: ${t.message}"); emptyList()
        }
        Logbook.log("audio builtin: client android_vr $videoId: ${vr.size} stream(s)")
        if (vr.isNotEmpty()) allOut += vr
        // The web client with an on-device BotGuard poToken: what YouTube's own site uses.
        // Only when the Oculus client had nothing, so a working path does not mint tokens.
        if (allOut.isEmpty()) {
            val web = runCatching { webStreams(videoId) }.getOrElse { t ->
                Logbook.log("audio builtin: client web_pot failed: ${t.javaClass.simpleName}: ${t.message}"); emptyList()
            }
            Logbook.log("audio builtin: client web_pot $videoId: ${web.size} stream(s)")
            if (web.isNotEmpty()) allOut += web
        }
        if (firstOnly && allOut.isNotEmpty()) {
            return allOut.distinctBy { it.stream.url }.sortedWith(clientOrder())
        }
        for (client in listOf("visionos", "ios")) {
            val raw = try {
                val response = when (client) {
                    "visionos" -> helper.getMethod(
                        "getVisionOsPlayerResponse", ContentCountry::class.java, Localization::class.java,
                        String::class.java, String::class.java,
                    ).invoke(null, country, localization, videoId, cpn)
                    else -> {
                        if (poTokenClass == null) null else helper.getMethod(
                            "getIosPlayerResponse", ContentCountry::class.java, Localization::class.java,
                            String::class.java, String::class.java, poTokenClass,
                        ).invoke(null, country, localization, videoId, cpn, null)
                    }
                } ?: continue
                jsonWriter.getMethod("string", Any::class.java).invoke(null, response) as String
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                Log.w(TAG, "client $client $videoId failed: ${cause.javaClass.simpleName}: ${cause.message}")
                continue
            }
            val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: continue
            val status = ((root["playabilityStatus"] as? JsonObject)?.get("status") as? JsonPrimitive)?.content
            if (status != "OK") {
                Log.w(TAG, "client $client $videoId: $status")
                continue
            }
            val formats = ((root["streamingData"] as? JsonObject)?.get("adaptiveFormats") as? JsonArray)
                ?.mapNotNull { it as? JsonObject }.orEmpty()
            val out = ArrayList<ClientAudio>()
            for (f in formats) {
                fun str(k: String) = (f[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val mime = str("mimeType").orEmpty()
                if (!mime.startsWith("audio/")) continue
                val u = decodeUrl(videoId, f) ?: continue
                val itag = (f["itag"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
                val bitrate = (f["bitrate"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                val kbps = bitrate.takeIf { it > 0 }?.div(1000)
                val mimeType = when {
                    mime.startsWith("audio/mp4") -> "audio/mp4"
                    mime.startsWith("audio/webm") -> "audio/webm"
                    else -> mime.substringBefore(';')
                }
                val codec = when {
                    mime.contains("mp4a") -> "aac"
                    mime.contains("opus") -> "opus"
                    else -> null
                }
                val approx = str("approxDurationMs")?.toLongOrNull()
                val s = AudioStream(
                    url = u, headers = MusicVideoController.streamHeaders(u), mimeType = mimeType,
                    durationMs = approx, providerId = null, manifest = null, expiresInMs = null,
                    bitDepth = null, sampleRate = null, codec = codec,
                    source = if (kbps != null) "YouTube · $kbps kbps" else "YouTube",
                )
                out += ClientAudio(client, itag, if (mimeType == "audio/mp4") "M4A" else "WebM", kbps, s)
            }
            allOut += out
            // The caller only needs one working client: stop at the first that answered.
            if (firstOnly && out.isNotEmpty()) break
        }
        // The signed-in WEB_REMIX client last: the one that answers flagged networks.
        runCatching { webRemixStreams(videoId) }.getOrElse { t ->
            Logbook.log("audio builtin: client web_remix failed: ${t.javaClass.simpleName}: ${t.message}"); emptyList()
        }.takeIf { it.isNotEmpty() }?.let { remix ->
            Logbook.log("audio builtin: client web_remix $videoId: ${remix.size} stream(s)")
            allOut += remix
        }
        // Every client's streams, best first, so a refused client's address does not hide the
        // next client's (the caller checks them until one opens).
        return allOut
            .distinctBy { it.stream.url }
            .sortedWith(clientOrder())
    }

    fun videoId(url: String): String? = YouTubeUrlKey.videoId(url)

    /**
     * YouTube Music's own classification of a video: MUSIC_VIDEO_TYPE_OMV (official
     * music video), _ATV (the song with its cover: no clip), _UGC (any other upload)…
     */
    fun musicVideoType(url: String): String? = optionalExtraction("video type") {
        val id = videoId(url) ?: throw Undecidable()
        val loc = Locale.getDefault()
        typeCache.get(YouTubeUrlKey.cacheKey(url, loc.toLanguageTag())) {
            val body = JSONObject().put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB_REMIX").put("clientVersion", "1.20250929.01.00")
                .put("hl", loc.language).put("gl", loc.country.ifBlank { "US" })))
                .put("videoId", id).toString()
            val req = okhttp3.Request.Builder().url("https://music.youtube.com/youtubei/v1/next?prettyPrint=false")
                .post(body.toRequestBody())
                .header("Content-Type", "application/json").header("User-Agent", UA)
                .header("Origin", "https://music.youtube.com").build()
            val text = InterruptibleHttp.read(http.newCall(req)) {
                if (!it.isSuccessful) throw IOException("Video type HTTP ${it.code}")
                it.body?.string().orEmpty()
            }
            val i = text.indexOf("\"videoId\":\"$id\"")
            if (i < 0) throw Undecidable()
            // Preserve the existing OMV/ATV/UGC classification; unknown responses are never cached.
            Regex("""\"musicVideoType\":\"(MUSIC_VIDEO_TYPE_\w+)\"""")
                .find(text.substring(i, minOf(text.length, i + 3000)))?.groupValues?.get(1) ?: throw Undecidable()
        }
    }

    /**
     * True when the video is a still image (the song over its cover): the storyboard
     * thumbnails YouTube makes for the seek bar barely change from frame to frame.
     */
    fun isStatic(info: StreamInfo): Boolean? = optionalExtraction("storyboard") {
        staticCache.get(YouTubeUrlKey.cacheKey(info.url, extractorLocale)) {
            val fs = info.previewFrames.minByOrNull { it.frameWidth } ?: throw Undecidable()
            val urls = fs.urls
            if (urls.isEmpty()) throw Undecidable()
            // A full sheet from the middle (intros are often a title card; the last sheet
            // can hold just a few frames of a single shot).
            val perPageAll = fs.framesPerPageX * fs.framesPerPageY
            val fullSheets = maxOf(1, fs.totalCount / maxOf(1, perPageAll))
            val sheet = minOf(urls.size / 2, fullSheets - 1).coerceIn(0, urls.size - 1)
            val sheetUrl = urls[sheet]
            val perPage = fs.framesPerPageX * fs.framesPerPageY
            // The last sheet is only partly filled: empty (black) cells are not frames.
            val inSheet = minOf(perPage, fs.totalCount - sheet * perPage)
            val bytes = InterruptibleHttp.read(http.newCall(okhttp3.Request.Builder().url(sheetUrl).header("User-Agent", UA).build())) {
                if (!it.isSuccessful) throw IOException("Storyboard HTTP ${it.code}")
                it.body?.bytes()
            } ?: throw Undecidable()
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw Undecidable()
            try {
                val w = fs.frameWidth; val h = fs.frameHeight
                val frames = ArrayList<IntArray>()
                for (y in 0 until fs.framesPerPageY) for (x in 0 until fs.framesPerPageX) {
                    checkInterrupted()
                    if (y * fs.framesPerPageX + x >= inSheet) continue
                    if ((x + 1) * w > bmp.width || (y + 1) * h > bmp.height) continue
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, x * w, y * h, w, h)
                    frames.add(px)
                }
                if (frames.size < 12) throw Undecidable()
                // Share of pixels that clearly change between neighbouring thumbnails. A still
                // cover only shows JPEG noise (max ~0.3 %); real clips, even dark ones, change
                // far more (measured: 19–77 % at their cuts).
                var maxChanged = 0.0
                for (f in 1 until frames.size) {
                    checkInterrupted()
                    val a = frames[f - 1]; val b = frames[f]
                    var changed = 0
                    for (p in a.indices) {
                        val la = (a[p] shr 16 and 255) + (a[p] shr 8 and 255) + (a[p] and 255)
                        val lb = (b[p] shr 16 and 255) + (b[p] shr 8 and 255) + (b[p] and 255)
                        if (kotlin.math.abs(la - lb) > 90) changed++
                    }
                    maxChanged = maxOf(maxChanged, changed.toDouble() / a.size)
                }
                Log.i(TAG, "storyboard ${info.name}: ${frames.size} frames ${w}x$h (sheet ${bmp.width}x${bmp.height}), max changed ${"%.1f".format(maxChanged * 100)} %")
                maxChanged < 0.02
            } finally { bmp.recycle() }
        }
    }

    /** Uploads that are not a clip even when YouTube Music files them as one. */
    private val notAClip = Regex("""(?i)\b(audio officiel|official audio|lyric video|paroles\s*/\s*lyrics|letra|testo|sped up|reverb)\b""")

    /**
     * Whether the real YouTube upload behind a candidate can be the artist's clip.
     * YouTube Music rewrites a matched upload's channel to the artist and its title to the
     * song's (a fan's "melodrama (Paroles/Lyrics)" shows as "melodrama" by "disiz et
     * Theodora", typed OMV), so [info] (read from youtube.com) is the one to check: the real
     * title must not be a lyric / audio / edited upload, and the real channel must be one of
     * the artists' own (or their VEVO / Topic), or a verified channel (label, radio)
     * whose title says it is a clip.
     */
    fun isTrustedClip(info: StreamInfo, artist: String, spotifyHasVideo: Boolean = false): Boolean {
        val name = info.name.orEmpty()
        if (excluded.containsMatchIn(name) || notAClip.containsMatchIn(name)) return false
        // Spotify itself has the clip: a label's channel (unverified, its upload filed as an
        // ordinary video) can be the one; the soundtrack check still decides.
        if (spotifyHasVideo) return true
        val hit = Hit(info.url, name, info.uploaderName.orEmpty(), info.duration)
        val own = artist.split(",").map { it.trim() }.filter { it.isNotEmpty() }.any { sameArtist(hit, it) }
        return own || (info.isUploaderVerified && looksLikeClip(name))
    }

    /** A title that says it is a clip (official / music video / clip officiel…). */
    fun looksLikeClip(name: String): Boolean =
        Regex("""(?i)\b(clip|official (music )?video|music video|vid[eé]o officielle|vid[eé]oclip|videoclip|official visualizer)\b""").containsMatchIn(name)

    /** The uploader is the artist's own auto-generated art-track channel or a VEVO channel. */
    private fun officialChannel(h: Hit): Boolean {
        val u = folded(h.uploader)
        return u.endsWith("- topic") || u.contains("vevo")
    }

    /** The artist's name is written in the upload's title ("JAY-Z & Kanye West - …"). */
    private fun artistInTitle(h: Hit, artist: String): Boolean {
        val a = norm(artist)
        return a.isNotBlank() && norm(h.name).contains(a)
    }

    fun sameArtist(h: Hit, artist: String): Boolean {
        val a = norm(artist.substringBefore(",").trim())
        val channel = folded(h.uploader).replace(Regex("""\s*-\s*topic$|(?<=.)vevo$"""), "")
        val u = norm(channel)
        return a.isNotEmpty() && u == a
    }
}
