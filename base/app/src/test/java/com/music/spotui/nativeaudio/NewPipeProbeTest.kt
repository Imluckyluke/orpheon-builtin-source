package com.music.spotui.nativeaudio

import org.junit.Test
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
import java.net.HttpURLConnection
import java.net.URL

/** Prints what NewPipeExtractor (the version the app ships) gets from YouTube today; run in CI. */
class NewPipeProbeTest {
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    private object Dl : Downloader() {
        override fun execute(request: Request): Response {
            val c = URL(request.url()).openConnection() as HttpURLConnection
            c.requestMethod = request.httpMethod()
            c.connectTimeout = 15000
            c.readTimeout = 25000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0")
            request.headers().forEach { (k, vs) -> vs.forEach { c.addRequestProperty(k, it) } }
            val body = request.dataToSend()
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val text = runCatching {
                (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()
            val headers = c.headerFields.filterKeys { it != null }.mapValues { it.value.toList() }
            println("PROBE http ${request.httpMethod()} ${request.url().take(90)} -> $code (${text.length} chars)")
            return Response(code, c.responseMessage.orEmpty(), headers, text, c.url.toString())
        }
    }

    @Test fun probeClients() {
        NewPipe.init(Dl, Localization("en", "US"), ContentCountry("US"))
        val loc = Localization("en", "US")
        val cc = ContentCountry("US")
        val ids = listOf("9sJZOGxRxwM", "yQzL3S1_1vE", "dQw4w9WgXcQ")
        for (id in ids) {
            for (cname in listOf("visionos", "ios", "android")) {
                try {
                    val cpn = org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.generateContentPlaybackNonce()
                    val pr: com.grack.nanojson.JsonObject = when (cname) {
                        "visionos" -> org.schabi.newpipe.extractor.services.youtube.YoutubeStreamHelper.getVisionOsPlayerResponse(cc, loc, id, cpn)
                        "ios" -> org.schabi.newpipe.extractor.services.youtube.YoutubeStreamHelper.getIosPlayerResponse(cc, loc, id, cpn, null)
                        else -> org.schabi.newpipe.extractor.services.youtube.YoutubeStreamHelper.getAndroidReelPlayerResponse(cc, loc, id, cpn)
                    }
                    val ps = pr.getObject("playabilityStatus")
                    println("PROBE3 $id $cname status=${ps?.getString("status")} reason=${ps?.getString("reason")?.take(80)}")
                    val fmts = pr.getObject("streamingData")?.getArray("adaptiveFormats")
                    if (fmts != null) {
                        val audio = fmts.streamAsJsonObjects().filter { it.getString("mimeType", "").startsWith("audio/") }.toList()
                        println("PROBE3 $id $cname adaptive audio=${audio.size} all=${fmts.size()}")
                        for (f in audio.take(4)) {
                            runCatching {
                                val it = f.getInt("itag")
                                val mt = f.getString("mimeType", "")
                                var u: String? = f.getString("url", null)
                                if (u == null) {
                                    val cipherStr = f.getString("signatureCipher", f.getString("cipher", null))
                                    if (cipherStr != null) {
                                        val params = cipherStr.split("&").mapNotNull { kv ->
                                            kv.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") }
                                        }.toMap()
                                        val sp = params["sp"] ?: "signature"
                                        val sig = org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager.deobfuscateSignature(id, params["s"].orEmpty())
                                        u = params["url"] + "&" + sp + "=" + sig
                                    }
                                }
                                if (u == null) { println("PROBE3   itag=$it no url"); return@runCatching }
                                u = org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(id, u)
                                u = u + "&cpn=" + cpn
                                fun p(k: String) = Regex("[?&]$k=([^&]*)").find(u!!)?.groupValues?.get(1)?.take(10) ?: "-"
                                println("PROBE3   itag=$it mt=${mt.take(30)} c=${p("c")} n=${p("n")} pot=${p("pot")} ip=${p("ip")}")
                                val ua = when (cname) {
                                    "visionos" -> org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getVisionOsUserAgent(loc)
                                    "ios" -> org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getIosUserAgent(loc)
                                    else -> org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getAndroidUserAgent(loc)
                                }
                                val c = URL(u).openConnection() as HttpURLConnection
                                c.connectTimeout = 10000; c.readTimeout = 10000
                                c.setRequestProperty("Range", "bytes=0-1023")
                                c.setRequestProperty("User-Agent", ua)
                                val code = runCatching { c.responseCode }.getOrElse { -1 }
                                println("PROBE3   GET $cname itag=$it -> $code")
                                c.disconnect()
                            }.onFailure { println("PROBE3   fmt err $it") }
                        }
                    }
                } catch (t: Throwable) {
                    println("PROBE3 $id $cname ERR ${t.javaClass.simpleName}: ${t.message?.take(100)}")
                }
            }
        }
    }

    @Test fun probeStreams() {
        NewPipe.init(Dl, Localization("en", "US"), ContentCountry("US"))
        val queries = listOf("Kanye West Praise God audio", "JAY-Z Kanye West Ni**as In Paris audio")
        for (q in queries) {
            try {
                val ext = ServiceList.YouTube.getSearchExtractor(q, listOf(YoutubeSearchQueryHandlerFactory.VIDEOS), "")
                ext.fetchPage()
                val hit = ext.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull { it.duration > 0 }
                println("PROBE2 hit name=${hit?.name} url=${hit?.url} dur=${hit?.duration}")
                val info = StreamInfo.getInfo(ServiceList.YouTube, hit!!.url)
                println("PROBE2 got ${info.audioStreams.size} audio streams")
                for (a in info.audioStreams) {
                    val u = a.content
                    fun p(k: String) = Regex("[?&]$k=([^&]*)").find(u)?.groupValues?.get(1)?.take(12) ?: "-"
                    val ua = when {
                        org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.isAndroidStreamingUrl(u) ->
                            org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getAndroidUserAgent(Localization.DEFAULT)
                        org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.isIosStreamingUrl(u) ->
                            org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getIosUserAgent(Localization.DEFAULT)
                        org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.isVisionOsStreamingUrl(u) ->
                            org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getVisionOsUserAgent(Localization.DEFAULT)
                        else -> ""
                    }
                    println("PROBE2 itag=${a.itag} fmt=${a.format} br=${a.averageBitrate} c=${p("c")} n=${p("n")} pot=${p("pot")} ip=${p("ip")} expire=${p("expire")} ua=${ua.take(28)}")
                    for ((name, agent) in listOf("client" to ua, "dalvik" to "Dalvik/2.1.0 (Linux; U; Android 17; A142 Build/AP3A.240905.015.A2)")) {
                        runCatching {
                            val c = URL(u).openConnection() as HttpURLConnection
                            c.connectTimeout = 10000; c.readTimeout = 10000
                            c.setRequestProperty("Range", "bytes=0-1023")
                            if (agent.isNotEmpty()) c.setRequestProperty("User-Agent", agent)
                            val code = c.responseCode
                            val body = runCatching { (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readNBytes(200) }?.decodeToString() }.getOrNull().orEmpty()
                            println("PROBE2 GET $name itag=${a.itag} -> $code ${body.replace('\n', ' ').take(100)}")
                            c.disconnect()
                        }.onFailure { println("PROBE2 GET $name itag=${a.itag} ERR $it") }
                    }
                }
            } catch (t: Throwable) {
                println("PROBE2 failed for $q: ${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test fun probe() {
        NewPipe.init(Dl, Localization("en", "US"), ContentCountry("US"))
        try {
            val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
            println("PROBE info name=${info.name} duration=${info.duration} audio=${info.audioStreams.size} video=${info.videoStreams.size}")
            info.audioStreams.take(4).forEach { println("PROBE audio fmt=${it.format} br=${it.averageBitrate} itag=${it.itag} url=${it.content.take(70)}") }
        } catch (t: Throwable) {
            println("PROBE info FAILED ${t.javaClass.name}: ${t.message}")
        }
        try {
            val ext = ServiceList.YouTube.getSearchExtractor("Blinding Lights The Weeknd", listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS), "")
            ext.fetchPage()
            ext.initialPage.items.take(4).forEach {
                val s = it as? StreamInfoItem
                println("PROBE hit name=${s?.name} dur=${s?.duration} uploader=${s?.uploaderName} url=${it.url}")
            }
        } catch (t: Throwable) {
            println("PROBE search FAILED ${t.javaClass.name}: ${t.message}")
        }
    }
}
