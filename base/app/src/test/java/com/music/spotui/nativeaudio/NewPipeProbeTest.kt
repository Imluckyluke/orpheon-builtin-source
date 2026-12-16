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
