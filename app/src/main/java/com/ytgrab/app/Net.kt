package com.ytgrab.app

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

object Net {
    const val UA_WEB = "Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0"
    const val UA_ANDROID = "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip"
    const val UA_IOS = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun cancelAll() = client.dispatcher.cancelAll()

    /** googlevideo URLs are tied to the client that created them (c=IOS / c=ANDROID). */
    fun uaFor(url: String): String = when {
        "c=IOS" in url -> UA_IOS
        "c=ANDROID" in url -> UA_ANDROID
        else -> UA_WEB
    }

    fun fetchToFile(url: String, dest: File) {
        val req = Request.Builder().url(url).header("User-Agent", UA_WEB).build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val body = r.body ?: throw IOException("Empty body")
            body.byteStream().use { input -> FileOutputStream(dest).use { input.copyTo(it) } }
        }
    }
}
