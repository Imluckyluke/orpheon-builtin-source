package com.music.spotui.nativeaudio

import app.myspoti.host.android.Logbook
import com.music.spotui.video.YouTubeSource
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * SoundCloud serves its audio as HLS playlists now; the player reads one progressive stream.
 * This fetches the playlist's segments once, in order, into a file under `cacheDir/solid-hls/`,
 * and the player reads that file (seeking included). The next play of the same address is
 * instant. Nothing is kept outside the app's cache.
 */
object HlsCache {
    private const val MAX_BYTES = 160L * 1024 * 1024
    private const val MAX_SEGMENTS = 600
    private const val TIMEOUT_MS = 90_000L
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    private fun dir(): File = File(com.music.spotui.di.Graph.app.cacheDir, "solid-hls").apply { mkdirs() }

    private fun cacheFile(url: String): File {
        val d = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return File(dir(), d.joinToString("") { "%02x".format(it) }.take(32) + ".m4a")
    }

    /** Whether [url] is an HLS playlist address. */
    fun isHls(url: String): Boolean = url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    /** The whole stream as one local file, or null when it could not be fetched. Blocks. */
    fun file(url: String, headers: Map<String, String>): File? {
        val out = cacheFile(url)
        if (out.isFile && out.length() > 0) return out
        val part = File(out.path + ".part")
        return runCatching {
            val playlist = body(url, headers) ?: return null
            val base = java.net.URI(url)
            if (playlist.contains("#EXT-X-KEY") && !playlist.contains("METHOD=NONE")) {
                Logbook.log("audio builtin: SoundCloud playlist is encrypted, skipped")
                return null
            }
            // #EXT-X-MAP (fMP4 init) first, then the media segments, keeping byte ranges in mind.
            val init = Regex("""#EXT-X-MAP:[^\n]*URI="([^"]+)"""").find(playlist)?.groupValues?.get(1)
            val lines = playlist.lineSequence().map { it.trim() }.toList()
            val units = ArrayList<Pair<String, LongRange?>>()
            var nextOffset = 0L
            var pending: String? = null
            for (line in lines) {
                if (line.startsWith("#EXT-X-BYTERANGE:")) {
                    val v = line.substringAfter(':')
                    val n = v.substringBefore('@').trim().toLongOrNull() ?: continue
                    val o = v.substringAfter('@', "").trim().toLongOrNull() ?: nextOffset
                    pending = "$n@$o"
                    nextOffset = o + n
                    continue
                }
                if (line.startsWith("#") || line.isEmpty()) continue
                val r = pending?.let { p -> p.substringBefore('@').toLong()..(p.substringBefore('@').toLong() + p.substringAfter('@').toLong() - 1) }
                units += (runCatching { base.resolve(line).toString() }.getOrDefault(line)) to r
                pending = null
            }
            if (units.isEmpty() || units.size > MAX_SEGMENTS) return null
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            var total = 0L
            part.outputStream().use { sink ->
                if (init != null) {
                    val u = runCatching { base.resolve(init).toString() }.getOrDefault(init)
                    val bytes = bytes(u, headers, null) ?: return null
                    sink.write(bytes); total += bytes.size
                }
                for ((u, r) in units) {
                    if (System.currentTimeMillis() > deadline || total > MAX_BYTES) return null
                    val bytes = bytes(u, headers, r) ?: return null
                    sink.write(bytes); total += bytes.size
                }
            }
            if (total <= 0) return null
            if (!part.renameTo(out)) { part.copyTo(out, overwrite = true); part.delete() }
            out
        }.getOrElse {
            Logbook.log("audio builtin: HLS fetch failed: ${it.javaClass.simpleName}: ${it.message}")
            part.delete()
            null
        }
    }

    private fun body(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        com.music.spotui.data.offline.InterruptibleHttp.read(YouTubeSource.http.newCall(b.build())) {
            if (!it.isSuccessful) null else it.body?.string()
        }
    }.getOrNull()

    private fun bytes(url: String, headers: Map<String, String>, range: LongRange?): ByteArray? = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        if (range != null) b.header("Range", "bytes=${range.first}-${range.last}")
        headers.forEach { (k, v) -> b.header(k, v) }
        YouTubeSource.http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.bytes()
        }
    }.getOrNull()
}
