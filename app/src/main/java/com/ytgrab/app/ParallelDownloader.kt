package com.ytgrab.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

private class NoRange : IOException("Server ignored Range header")

/** Multi-connection downloader: 4 workers pulling 8 MB Range chunks (same idea as NewPipe / yt-dlp fragments). */
object ParallelDownloader {
    private const val CHUNK = 8L * 1024 * 1024
    private const val THREADS = 4
    private const val RETRIES = 4

    /** Total size via a 1-byte range request, or -1 if unknown. */
    fun probeLength(url: String): Long {
        val req = Request.Builder().url(url)
            .header("User-Agent", Net.uaFor(url))
            .header("Range", "bytes=0-0").build()
        Net.client.newCall(req).execute().use { r ->
            if (r.code != 206) return -1L
            return r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
        }
    }

    suspend fun download(url: String, dest: File, total: Long, counter: AtomicLong) =
        withContext(Dispatchers.IO) {
            val ua = Net.uaFor(url)
            if (total <= 0) {
                single(url, ua, dest, counter)
                return@withContext
            }
            val mine = AtomicLong()
            try {
                RandomAccessFile(dest, "rw").use { raf ->
                    raf.setLength(total)
                    val ch = raf.channel
                    val queue = ConcurrentLinkedQueue<LongArray>()
                    var s = 0L
                    while (s < total) {
                        queue.add(longArrayOf(s, minOf(s + CHUNK, total) - 1))
                        s += CHUNK
                    }
                    coroutineScope {
                        repeat(THREADS) {
                            launch {
                                while (true) {
                                    val c = queue.poll() ?: break
                                    ensureActive()
                                    fetchRange(url, ua, c[0], c[1], ch) { n ->
                                        counter.addAndGet(n)
                                        mine.addAndGet(n)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: NoRange) {
                counter.addAndGet(-mine.get())
                dest.delete()
                single(url, ua, dest, counter)
            }
        }

    private fun fetchRange(
        url: String, ua: String, start: Long, end: Long,
        ch: FileChannel, onBytes: (Long) -> Unit
    ) {
        var pos = start
        var last: IOException? = null
        for (attempt in 1..RETRIES) {
            try {
                val req = Request.Builder().url(url)
                    .header("User-Agent", ua)
                    .header("Range", "bytes=$pos-$end").build()
                Net.client.newCall(req).execute().use { r ->
                    if (r.code == 200) throw NoRange()
                    if (r.code != 206) throw IOException("HTTP ${r.code}")
                    val body = r.body ?: throw IOException("Empty body")
                    val buf = ByteArray(64 * 1024)
                    body.byteStream().use { input ->
                        while (pos <= end) {
                            val n = input.read(buf)
                            if (n < 0) break
                            val bb = ByteBuffer.wrap(buf, 0, n)
                            var p = pos
                            while (bb.hasRemaining()) p += ch.write(bb, p)
                            pos += n
                            onBytes(n.toLong())
                        }
                    }
                }
                if (pos > end) return
                last = IOException("Short read")
            } catch (e: NoRange) {
                throw e
            } catch (e: IOException) {
                if (Engine.cancelled) throw CancellationException("cancelled")
                last = e
            }
            try { Thread.sleep(600L * attempt) } catch (e: InterruptedException) { throw CancellationException("cancelled") }
        }
        throw last ?: IOException("Download failed")
    }

    private fun single(url: String, ua: String, dest: File, counter: AtomicLong) {
        val req = Request.Builder().url(url).header("User-Agent", ua).build()
        try {
            Net.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                val body = r.body ?: throw IOException("Empty body")
                body.byteStream().use { input ->
                    FileOutputStream(dest).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            counter.addAndGet(n.toLong())
                        }
                    }
                }
            }
        } catch (e: IOException) {
            if (Engine.cancelled) throw CancellationException("cancelled")
            throw e
        }
    }
}
