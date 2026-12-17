package com.music.spotui.nativeaudio

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.TrackInfo
import app.myspoti.host.android.Logbook
import com.music.spotui.video.YouTubeSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Fallback audio sources for the built-in source: when YouTube cannot answer (its bot check,
 * a refused address, a video with no stream), the same third-party sources the "Solid Source"
 * Myspoti extension uses are asked instead — jOOX and NetEase through GD Studio, JioSaavn and
 * Audius. Only public, unauthenticated endpoints are used; a match must agree on the title,
 * the artist and (when known) the length before anything plays.
 *
 * Ported from Solid Source by SolidSnake (MIT), https://gitlab.com/solidsnakeater/solid-source-myspoti.
 */
object SolidAudio {
    private const val GD = "https://music-api.gdstudio.xyz/api.php"
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** The audio of [track] from a fallback source, or null when none has a safe match. Blocks (IO). */
    fun resolve(track: TrackInfo): AudioStream? {
        if (track.title.isBlank() || track.artist.isBlank()) return null
        val quality = runCatching { com.music.spotui.data.preferences.BuiltinQualityPref.value }
            .getOrDefault(com.music.spotui.data.preferences.BuiltinQualityPref.Q.AUTO)
        fun server() = if (com.music.spotui.data.preferences.ServerRelayPref.on)
            source("server", track) { RemoteAudio.resolve(track, quality.name.lowercase()) } else null
        fun jooxS() = source("jOOX", track) { joox(track) }
        fun neteaseS() = source("NetEase", track) { netease(track) }
        fun soundcloudS() = source("SoundCloud", track) { soundcloud(track) }
        fun jiosaavnS() = source("JioSaavn", track) { jiosaavn(track) }
        fun audiusS() = source("Audius", track) { audius(track) }
        fun previewS() = source("preview", track) { preview(track) }
        // Lossless first: the FLAC sources before the YouTube relay. High: the same, still
        // preferring FLAC but falling back to the relay before the lossy-only sources.
        val out = when (quality) {
            com.music.spotui.data.preferences.BuiltinQualityPref.Q.LOSSLESS ->
                jooxS() ?: neteaseS() ?: soundcloudS() ?: server() ?: jiosaavnS() ?: audiusS() ?: previewS()
            com.music.spotui.data.preferences.BuiltinQualityPref.Q.HIGH ->
                jooxS() ?: neteaseS() ?: server() ?: soundcloudS() ?: jiosaavnS() ?: audiusS() ?: previewS()
            else -> server() ?: jooxS() ?: neteaseS() ?: soundcloudS() ?: jiosaavnS() ?: audiusS() ?: previewS()
        }
        out?.also { Logbook.log("audio builtin: ${track.title}: fallback ${it.source}") }
        return out
    }

    /** One fallback source, its result and its time in the log (diagnostics without guessing). */
    private inline fun source(name: String, track: TrackInfo, block: () -> AudioStream?): AudioStream? {
        val t0 = System.currentTimeMillis()
        val out = try {
            block()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Logbook.log("audio builtin: fallback $name ${track.title}: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        Logbook.log("audio builtin: fallback $name ${track.title}: ${out?.source ?: "no match"} (${System.currentTimeMillis() - t0} ms)")
        return out
    }

    // ── jOOX (through GD Studio) ──

    private fun joox(t: TrackInfo): AudioStream? {
        val rows = gdSearch("joox", "${t.title} ${t.artist}")
        val hit = pick(rows, t, { str(it, "name").orEmpty() }, { arr(it, "artist") }, { num(it, "duration") }) ?: return null
        val id = str(hit, "id") ?: return null
        val url = gdUrl("joox", id) ?: return null
        if (!safe(url) || !host(url, "joox.com")) return null
        val head = range(url) ?: return null
        val flac = head.size >= 4 && head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() && head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
        return stream(url, if (flac) "flac" else "mp3", if (flac) "audio/flac" else "audio/mpeg", t, if (flac) "jOOX · FLAC" else "jOOX · MP3")
    }

    // ── NetEase (through GD Studio) ──

    private fun netease(t: TrackInfo): AudioStream? {
        // Direct NetEase search (one request), then GD Studio only for the address.
        val q = java.net.URLEncoder.encode("${t.title} ${t.artist}", "UTF-8")
        val root = json("https://music.163.com/api/cloudsearch/pc?s=$q&type=1&limit=12&offset=0") as? JsonObject ?: return null
        val songs = ((root["result"] as? JsonObject)?.get("songs") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        var hit: JsonObject? = null
        for (o in songs) {
            val artists = (o["ar"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let { a -> str(a, "name") } }.orEmpty()
            if (!titleOk(str(o, "name").orEmpty(), t.title) || !artistOk(artists, t)) continue
            if (!durOk(t.durationMs, num(o, "dt"))) continue
            if (hit != null) return null
            hit = o
        }
        val id = str(hit ?: return null, "id") ?: return null
        val url = gdUrl("netease", id)?.let(::httpsMusic126) ?: return null
        if (!safe(url) || !host(url, "music.126.net")) return null
        val head = range(url) ?: return null
        val flac = head.size >= 4 && head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() && head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
        return stream(url, if (flac) "flac" else "mp3", if (flac) "audio/flac" else "audio/mpeg", t, if (flac) "NetEase · FLAC" else "NetEase · MP3")
    }

    // ── Previews (always something plays) ──

    private fun preview(t: TrackInfo): AudioStream? = deezerPreview(t) ?: itunesPreview(t)

    private fun deezerPreview(t: TrackInfo): AudioStream? {
        val q = java.net.URLEncoder.encode("${t.title} ${t.artist}", "UTF-8")
        val root = json("https://api.deezer.com/search/track?q=$q&limit=12", label = "preview Deezer") as? JsonObject ?: return null
        val rows = root["data"] as? JsonArray ?: return null
        var hit: JsonObject? = null
        for (e in rows) {
            val o = e as? JsonObject ?: continue
            if (bool(o, "readable") != true) continue
            val artist = (o["artist"] as? JsonObject)?.let { str(it, "name") }.orEmpty()
            if (!titleOk(str(o, "title").orEmpty(), t.title) || !artistOk(listOf(artist), t)) continue
            if (!durOk(t.durationMs, num(o, "duration") * 1000.0)) continue
            if (hit != null) return null
            hit = o
        }
        val u = str(hit ?: return null, "preview")?.replaceFirst(Regex("^http:"), "https:") ?: return null
        if (!safe(u)) return null
        return stream(u, "mp3", "audio/mpeg", t, "Deezer preview · 30s", 30_000)
    }

    private fun itunesPreview(t: TrackInfo): AudioStream? {
        val q = java.net.URLEncoder.encode("${t.title} ${t.artist}", "UTF-8")
        val root = json("https://itunes.apple.com/search?term=$q&entity=song&limit=12&country=US", label = "preview iTunes") as? JsonObject ?: return null
        val rows = root["results"] as? JsonArray ?: return null
        var hit: JsonObject? = null
        for (e in rows) {
            val o = e as? JsonObject ?: continue
            if (!titleOk(str(o, "trackName").orEmpty(), t.title) || !artistOk(listOf(str(o, "artistName").orEmpty()), t)) continue
            if (!durOk(t.durationMs, num(o, "trackTimeMillis"))) continue
            if (hit != null) return null
            hit = o
        }
        val u = str(hit ?: return null, "previewUrl")?.replaceFirst(Regex("^http:"), "https:") ?: return null
        if (!safe(u)) return null
        return stream(u, "aac", "audio/mp4", t, "Apple Music preview · 30s", 30_000)
    }

    // ── SoundCloud ──

    @Volatile private var scClient: String? = null
    @Volatile private var scClientAt = 0L

    private fun soundcloud(t: TrackInfo): AudioStream? {
        val cid = scClientId() ?: return null
        val q = java.net.URLEncoder.encode("${t.title} ${t.artist}", "UTF-8")
        val root = json("https://api-v2.soundcloud.com/search/tracks?q=$q&client_id=$cid&limit=15", label = "SoundCloud search") as? JsonObject ?: return null
        val rows = root["collection"] as? JsonArray ?: return null
        var hit: JsonObject? = null
        var bestDelta = Long.MAX_VALUE
        for (e in rows) {
            val o = e as? JsonObject ?: continue
            if (bool(o, "streamable") != true) continue
            val policy = str(o, "policy").orEmpty()
            if (policy == "BLOCK" || policy == "SNIP") continue
            val artist = (o["user"] as? JsonObject)?.let { str(it, "username") }.orEmpty()
            if (!titleOk(str(o, "title").orEmpty(), t.title) || !artistOk(listOf(artist), t)) continue
            if (!durOk(t.durationMs, num(o, "duration"))) continue
            val delta = if (t.durationMs > 0) kotlin.math.abs(t.durationMs - num(o, "duration").toLong()) else 0L
            if (delta < bestDelta) { bestDelta = delta; hit = o }
        }
        val track = hit ?: return null
        val auth = str(track, "track_authorization")
        val transcodings = ((track["media"] as? JsonObject)?.get("transcodings") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        // A progressive address may exist on older uploads: use it as it is.
        for (tr in transcodings) {
            if (str(tr["format"] as? JsonObject, "protocol") != "progressive") continue
            val u = resolveTranscoding(tr, cid, auth) ?: continue
            if (range(u) != null) return stream(u, "mp3", "audio/mpeg", t, "SoundCloud · MP3")
        }
        // Current uploads are HLS: return the playlist; the player fetches its segments once.
        val hls = transcodings.firstOrNull { str(it["format"] as? JsonObject, "protocol") == "hls" && str(it, "preset").orEmpty().startsWith("aac") }
            ?: transcodings.firstOrNull { str(it["format"] as? JsonObject, "protocol") == "hls" }
            ?: return null
        val playlist = resolveTranscoding(hls, cid, auth) ?: return null
        if (!body(playlist).orEmpty().contains("#EXTM3U")) return null
        return stream(playlist, "aac", "application/x-mpegURL", t, "SoundCloud · AAC")
    }

    private fun resolveTranscoding(tr: JsonObject, cid: String, auth: String?): String? {
        val base = str(tr, "url") ?: return null
        val sep = if (base.contains('?')) '&' else '?'
        var u = base + sep + "client_id=" + java.net.URLEncoder.encode(cid, "UTF-8")
        if (!auth.isNullOrBlank()) u += "&track_authorization=" + java.net.URLEncoder.encode(auth, "UTF-8")
        val root = json(u, label = "SoundCloud stream") as? JsonObject ?: return null
        return str(root, "url")?.takeIf { it.startsWith("https://") }
    }

    private fun scClientId(): String? {
        val now = System.currentTimeMillis()
        scClient?.let { if (now - scClientAt < 6 * 3_600_000L) return it }
        // A client_id seen in the wild, kept as fallback when the page cannot be read.
        val known = "7TU25ksePHAUljYcNwlDpH2HcSuW6ILQ"
        val html = body("https://soundcloud.com/") ?: return known.also { scClient = it; scClientAt = now }
        val scripts = Regex("""src="(https://a-v2\.sndcdn\.com/assets/[^"]+\.js)""""")
            .findAll(html).map { it.groupValues[1] }.take(12).toList()
        for (s in scripts) {
            val js = body(s) ?: continue
            val m = Regex("""client_id:"([a-zA-Z0-9]{32})"""").find(js)
                ?: Regex("""client_id=([a-zA-Z0-9]{32})""").find(js)
            val id = m?.groupValues?.get(1) ?: continue
            scClient = id; scClientAt = now
            Logbook.log("audio builtin: SoundCloud client id from page")
            return id
        }
        Logbook.log("audio builtin: SoundCloud client id not found, using the known one")
        scClient = known; scClientAt = now
        return known
    }

    // ── JioSaavn ──

    private fun jiosaavn(t: TrackInfo): AudioStream? {
        val q = java.net.URLEncoder.encode("${t.title} ${t.artist}", "UTF-8")
        val url = "https://www.jiosaavn.com/api.php?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&p=1&n=10&q=$q"
        val root = json(url, mapOf(
            "X-Forwarded-For" to "49.36.0.1", "X-Real-IP" to "49.36.0.1",
            "Accept-Language" to "en-IN,en;q=0.9",
        )) as? JsonObject ?: return null
        val results = root["results"] as? JsonArray ?: return null
        var match: Pair<String, Boolean>? = null
        for (e in results) {
            val o = e as? JsonObject ?: continue
            val more = o["more_info"] as? JsonObject ?: continue
            val rights = more["rights"] as? JsonObject
            if (str(rights, "code") != "0") continue
            val encrypted = str(more, "encrypted_media_url")?.takeIf { it.length <= 2048 } ?: continue
            val artists = ((more["artistMap"] as? JsonObject)?.get("primary_artists") as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let { a -> str(a, "name") } }.orEmpty()
            if (!artistOk(artists, t)) continue
            if (!titleOk(str(o, "title").orEmpty(), t.title)) continue
            if (!durOk(t.durationMs, num(more, "duration") * 1000.0)) continue
            if (match != null) { match = null; break } // more than one: not safe
            match = encrypted to (str(more, "320kbps").equals("true", true))
        }
        val (cipher, high) = match ?: return null
        val url2 = des(cipher) ?: return null
        val secure = url2.replaceFirst(Regex("^http:"), "https:")
        if (!safe(secure) || !host(secure, "saavncdn.com")) return null
        var play = secure
        var kbps = 0
        if (high && Regex("_(96|160)\\.mp4").containsMatchIn(play)) { play = play.replace(Regex("_(96|160)\\.mp4"), "_320.mp4"); kbps = 320 }
        else if (play.contains("_320.mp4")) kbps = 320
        else if (play.contains("_160.mp4")) kbps = 160
        else if (play.contains("_96.mp4")) kbps = 96
        if (kbps == 0) return null
        val head = range(play, extraBody = true) ?: return null
        if (head.size < 8 || !(head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() && head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte())) return null
        return stream(play, "aac", "audio/mp4", t, "JioSaavn · AAC ${kbps}k")
    }

    // ── Audius ──

    private fun audius(t: TrackInfo): AudioStream? {
        val q = java.net.URLEncoder.encode("${t.title} ${t.artist}", "UTF-8")
        val root = json("https://api.audius.co/v1/tracks/search?query=$q&limit=12") as? JsonObject ?: return null
        val rows = root["data"] as? JsonArray ?: return null
        for (e in rows) {
            val o = e as? JsonObject ?: continue
            if (bool(o, "is_streamable") != true || bool(o, "is_available") != true || bool(o, "is_stream_gated") == true) continue
            val id = str(o, "id") ?: continue
            val artist = (o["user"] as? JsonObject)?.let { str(it, "name").orEmpty() }.orEmpty()
            if (!titleOk(str(o, "title").orEmpty(), t.title) || !artistOk(listOf(artist), t)) continue
            if (!durOk(t.durationMs, num(o, "duration") * 1000.0)) continue
            val stream = json("https://api.audius.co/v1/tracks/${java.net.URLEncoder.encode(id, "UTF-8")}/stream?no_redirect=true")
            val u = str(stream as? JsonObject, "data") ?: continue
            if (safe(u)) return stream(u, "mp3", "audio/mpeg", t, "Audius")
        }
        return null
    }

    // ── Matching ──

    private fun titleOk(candidate: String, title: String): Boolean =
        normCore(candidate) == normCore(title) || (normCore(title).length >= 4 && normCore(candidate).startsWith(normCore(title)))

    private fun artistOk(candidates: List<String>, t: TrackInfo): Boolean {
        val wanted = (t.artists.ifEmpty { listOf(t.artist) }).map(::fold).filter { it.length > 2 }
        val got = candidates.map(::fold).filter { it.isNotEmpty() }
        if (wanted.isEmpty() || got.isEmpty()) return false
        return wanted.any { w -> got.any { g -> g == w || (w.length >= 4 && g.contains(w)) || (g.length >= 4 && w.contains(g)) } }
    }

    private fun durOk(trackMs: Long, candidateMs: Double): Boolean {
        if (trackMs <= 0 || candidateMs <= 0.0) return true
        return kotlin.math.abs(trackMs - candidateMs) <= 4000.0
    }

    private fun normCore(s: String): String = fold(
        s.replace(Regex("""(?i)\s*[\(\[]\s*(feat|ft|with|official|audio|video|remaster(ed)?|live|version|explicit)[^)\]]*[\)\]]"""), " ")
            .substringBefore(" feat.").substringBefore(" ft.").substringBefore(" (feat").substringBefore(" [feat"),
    )

    private fun fold(s: String): String = java.text.Normalizer
        .normalize(s.lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "")
        .replace("&", "and").replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    // ── HTTP ──

    private val gdCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<JsonObject>>>()

    private fun gdSearch(source: String, query: String): List<JsonObject> {
        val key = "$source\u0000$query"
        gdCache[key]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }?.let { return it.second }
        val url = "$GD?" + form(mapOf("types" to "search", "source" to source, "name" to query, "count" to "10", "pages" to "1"))
        val out = (json(url, label = "GD $source search") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (out.isNotEmpty()) gdCache[key] = System.currentTimeMillis() to out
        return out
    }

    private fun gdUrl(source: String, id: String): String? {
        val url = "$GD?" + form(mapOf("types" to "url", "source" to source, "id" to id, "br" to "999"))
        val root = json(url, label = "GD $source url") as? JsonObject ?: return null
        return str(root, "url")?.takeIf { it.startsWith("https://") }
    }

    private fun json(url: String, headers: Map<String, String> = emptyMap(), label: String? = null): JsonElement? = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        com.music.spotui.data.offline.InterruptibleHttp.read(YouTubeSource.http.newCall(b.build())) {
            if (!it.isSuccessful) {
                if (label != null) Logbook.log("audio builtin: fallback $label HTTP ${it.code}")
                null
            } else json.parseToJsonElement(it.body?.string().orEmpty())
        }
    }.getOrElse {
        if (label != null) Logbook.log("audio builtin: fallback $label ${it.javaClass.simpleName}: ${it.message}")
        null
    }

    private fun body(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        com.music.spotui.data.offline.InterruptibleHttp.read(YouTubeSource.http.newCall(b.build())) {
            if (!it.isSuccessful) null else it.body?.string()
        }
    }.getOrNull()

    /** The first bytes of [url] (a Range read), null when it does not answer 206. */
    private fun range(url: String, extraBody: Boolean = false): ByteArray? = runCatching {
        val b = Request.Builder().url(url).header("Range", "bytes=0-63").header("User-Agent", UA)
        YouTubeSource.http.newCall(b.build()).execute().use { r ->
            if (r.code != 206) return@use null
            if (extraBody) r.peekBody(128).bytes() else r.peekBody(64).bytes()
        }
    }.getOrNull()

    private fun stream(url: String, codec: String, mime: String, t: TrackInfo, source: String, lengthMs: Long = t.durationMs) = AudioStream(
        url = url, headers = emptyMap(), mimeType = mime,
        durationMs = lengthMs.takeIf { it > 0 }, providerId = null, manifest = null,
        expiresInMs = null, bitDepth = null, sampleRate = null, codec = codec, source = source,
    )

    private fun safe(u: String): Boolean =
        u.startsWith("https://") && !u.contains(' ') && !u.contains('\\')

    private fun host(u: String, suffix: String): Boolean =
        Regex("^https://([^/?#]+)", RegexOption.IGNORE_CASE).find(u)?.groupValues?.get(1)
            ?.substringBefore(':')?.let { it.equals(suffix, true) || it.endsWith(".$suffix", true) } == true

    private fun httpsMusic126(u: String): String =
        if (Regex("^http://([a-z0-9-]+\\.)*music\\.126\\.net", RegexOption.IGNORE_CASE).containsMatchIn(u))
            u.replaceFirst(Regex("^http:", RegexOption.IGNORE_CASE), "https:").replace(":80/", "/")
        else u

    /** JioSaavn's address is DES-ECB encrypted with the public web key, as the extension reads it. */
    private fun des(encrypted: String): String? = runCatching {
        val key = SecretKeySpec("38346591".toByteArray(Charsets.UTF_8), "DES")
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, key) }
        val bytes = Base64.getDecoder().decode(encrypted)
        String(cipher.doFinal(bytes), Charsets.UTF_8).trim()
    }.getOrNull()

    private fun form(values: Map<String, String>): String =
        values.entries.joinToString("&") { (k, v) -> "$k=" + java.net.URLEncoder.encode(v, "UTF-8") }

    private fun pick(
        items: List<JsonObject>,
        track: TrackInfo,
        title: (JsonObject) -> String,
        artists: (JsonObject) -> List<String>,
        durationMs: (JsonObject) -> Double,
    ): JsonObject? {
        var hit: JsonObject? = null
        for (o in items) {
            val name = title(o)
            if (name.isBlank() || !titleOk(name, track.title)) continue
            if (!artistOk(artists(o), track) || !durOk(track.durationMs, durationMs(o))) continue
            if (hit != null) return null // more than one safe match: nothing chosen
            hit = o
        }
        return hit
    }

    private fun str(o: JsonObject?, k: String): String? =
        (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun num(o: JsonObject?, k: String): Double =
        (o?.get(k) as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0

    private fun bool(o: JsonObject?, k: String): Boolean? =
        (o?.get(k) as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

    private fun arr(o: JsonObject?, k: String): List<String> =
        (o?.get(k) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
}
