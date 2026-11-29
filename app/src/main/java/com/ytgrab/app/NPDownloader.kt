package com.ytgrab.app

import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.net.URI

/** HTTP layer NewPipeExtractor needs. Adds cookies.txt cookies for Google/YouTube hosts. */
class NPDownloader(private val cookies: CookieStore?) : Downloader() {

    override fun execute(request: Request): Response {
        val url = request.url()
        val builder = okhttp3.Request.Builder()
            .url(url)
            .method(request.httpMethod(), request.dataToSend()?.toRequestBody())
            .header("User-Agent", Net.UA_WEB)

        var hasCookie = false
        for ((name, values) in request.headers()) {
            if (name.equals("Cookie", ignoreCase = true)) hasCookie = true
            builder.removeHeader(name)
            for (v in values) builder.addHeader(name, v)
        }

        if (cookies != null && !hasCookie) {
            val host = try { URI(url).host } catch (e: Exception) { null }
            if (host != null) cookies.headerFor(host)?.let { builder.header("Cookie", it) }
        }

        Net.client.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 429) throw ReCaptchaException("reCaptcha Challenge requested", url)
            val body: String? = resp.body?.string()
            return Response(
                resp.code,
                resp.message,
                resp.headers.toMultimap(),
                body,
                resp.request.url.toString()
            )
        }
    }
}
