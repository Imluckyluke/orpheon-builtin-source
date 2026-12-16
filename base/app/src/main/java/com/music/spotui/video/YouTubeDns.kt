package com.music.spotui.video

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DNS for the YouTube hosts. Some VPNs and "smart DNS" apps answer youtube.com (and the friends)
 * with a local address such as 10.10.34.36 and then refuse the connection; the system resolver
 * then makes every YouTube request fail before a poToken or a client can help. This asks Google's
 * and Cloudflare's DNS-over-HTTPS first and only falls back to the system when neither answers.
 */
object YouTubeDns : Dns {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private const val KEEP_MS = 10 * 60_000L

    // The DoH request goes through the system DNS: the hosts used here are not the hijacked ones.
    private val doh: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private fun watched(host: String): Boolean {
        val h = host.lowercase()
        return h.endsWith("youtube.com") || h.endsWith("youtu.be") ||
            h.endsWith("googlevideo.com") || h.endsWith("ytimg.com") ||
            h.endsWith("googleapis.com") || h.endsWith("ggpht.com")
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (!watched(hostname)) return Dns.SYSTEM.lookup(hostname)
        cache[hostname]?.takeIf { System.currentTimeMillis() - it.first < KEEP_MS }?.let { return it.second }
        val resolved = resolveDoh(hostname)
        if (resolved != null && resolved.isNotEmpty()) {
            cache[hostname] = System.currentTimeMillis() to resolved
            return resolved
        }
        return Dns.SYSTEM.lookup(hostname)
    }

    private fun resolveDoh(host: String): List<InetAddress>? {
        for (base in listOf("https://dns.google/resolve", "https://cloudflare-dns.com/dns-query")) {
            val out = runCatching {
                val url = "$base?name=" + java.net.URLEncoder.encode(host, "UTF-8") + "&type=A"
                val req = Request.Builder().url(url).header("Accept", "application/dns-json").build()
                doh.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val text = r.body?.string().orEmpty()
                    val root = json.parseToJsonElement(text) as? JsonObject ?: return@use null
                    val answers = root["Answer"] as? JsonArray ?: return@use null
                    answers.mapNotNull { e ->
                        val o = e as? JsonObject ?: return@mapNotNull null
                        val type = (o["type"] as? JsonPrimitive)?.content?.toIntOrNull()
                        val data = (o["data"] as? JsonPrimitive)?.content
                        if ((type == 1 || type == 28) && !data.isNullOrBlank()) {
                            runCatching { InetAddress.getByName(data) }.getOrNull()
                        } else null
                    }
                }
            }.getOrNull()
            if (!out.isNullOrEmpty()) return out
        }
        return null
    }
}
