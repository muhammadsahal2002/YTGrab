package com.ytgrab.app

import android.content.Context
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.SubtitlesStream
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max

/** Kotlin port of the Termux yt-dlp script. */
object Engine {
    const val BASE_DIR = "/storage/emulated/0/YouTube/Video/"
    const val COOKIES_FILE = "/storage/emulated/0/YouTube/Cookies/cookies.txt"

    @Volatile var cancelled = false

    fun cancelAll() {
        cancelled = true
        Net.cancelAll()
        try { FFmpegKit.cancel() } catch (e: Throwable) { }
    }

    private fun log(s: String) = DownloadState.log(s)

    // ------------------------------------------------------------------ main flow

    suspend fun run(
        ctx: Context, url: String, startStr: String, skipStr: String,
        useCookies: Boolean, notify: (String, Int) -> Unit
    ): String {
        cancelled = false
        val cookies = if (useCookies) CookieStore.load(File(COOKIES_FILE)) else null
        if (useCookies) log(if (cookies != null) "Cookies loaded (${cookies.size})" else "No usable cookies.txt - continuing without")
        NewPipe.init(NPDownloader(cookies))

        val skipSec = skipStr.trim().toIntOrNull() ?: 0

        // ---- playlist detection (same behaviour as the script: >1 entries = playlist)
        var folder = "YouTube"
        var entries: List<String> = listOf(url)
        val listId = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
        if (listId != null && !listId.startsWith("RD")) {
            try {
                val plUrl = "https://www.youtube.com/playlist?list=$listId"
                val pl = PlaylistInfo.getInfo(plUrl)
                val all = ArrayList<StreamInfoItem>(pl.relatedItems)
                var next: Page? = pl.nextPage
                while (next != null) {
                    if (cancelled) throw CancellationException("cancelled")
                    val pg = PlaylistInfo.getMoreItems(ServiceList.YouTube, plUrl, next)
                    all.addAll(pg.items)
                    next = pg.nextPage
                }
                if (all.size > 1) {
                    folder = sanitizeFolder(pl.name)
                    entries = all.map { it.url }
                    log("Playlist: $folder  (${all.size} videos)")
                } else if (all.size == 1) {
                    entries = listOf(all[0].url)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Playlist lookup failed (${e.message}) - treating as single video")
            }
        }
        if (entries.size == 1) log("Single video")

        val outDir = File(BASE_DIR, folder)
        outDir.mkdirs()
        if (!outDir.isDirectory || !outDir.canWrite()) {
            log("Cannot write to $outDir - grant 'All files access' to the app")
            return "No storage access"
        }
        log("Saving to: ${outDir.path}")

        var ok = 0
        for ((i, entryUrl) in entries.withIndex()) {
            if (cancelled) throw CancellationException("cancelled")
            val prefix = if (entries.size > 1) "%02d - ".format(i + 1) else ""
            log(if (entries.size > 1) "\n[${i + 1}/${entries.size}]" else "\n[Single video]")
            val success = try {
                downloadOne(ctx, entryUrl, outDir, prefix, startStr, skipSec, notify)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Failed: ${e.message ?: e.javaClass.simpleName}")
                false
            }
            if (success) ok++
        }
        val summary = "Finished: $ok/${entries.size} successful"
        log("\n$summary\nLocation: ${outDir.path}")
        return summary
    }

    // ------------------------------------------------------------------ one video

    private data class Pick(val video: VideoStream, val audios: List<AudioStream>)
    private data class Part(val url: String, val file: File, val len: Long)

    private suspend fun downloadOne(
        ctx: Context, url: String, outDir: File, prefix: String,
        startStr: String, skipSec: Int, notify: (String, Int) -> Unit
    ): Boolean {
        DownloadState.status = "Reading video info…"; DownloadState.progress = -1; notify("Reading video info…", -1)
        val info = try {
            StreamInfo.getInfo(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not read video: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
        log("Title: ${info.name}")

        val finalFile = File(outDir, prefix + safeFileName(info.name) + ".mkv")
        if (finalFile.exists()) { log("Already downloaded - skipping"); return true }

        val pick = pickStreams(info)
        if (pick == null) { log("No suitable streams found"); return false }
        val v = pick.video
        log("Video: ${v.height}p ${v.codec ?: ""}  |  Audio tracks: ${pick.audios.size}" +
            pick.audios.joinToString(prefix = " (", postfix = ")") { it.audioLocale?.language ?: "default" })

        val work = File(ctx.cacheDir, "job_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // ---- download streams (4 parallel connections each)
            val parts = mutableListOf(Part(v.content, File(work, "video." + (v.format?.suffix ?: "mp4")), lengthOf(v)))
            pick.audios.forEachIndexed { i, a ->
                parts += Part(a.content, File(work, "audio$i." + (a.format?.suffix ?: "m4a")), lengthOf(a))
            }
            val tracker = Tracker(notify)
            tracker.total = parts.sumOf { max(it.len, 0L) }
            coroutineScope {
                val tick = launch { while (isActive) { tracker.tick("Downloading"); delay(500) } }
                try {
                    for ((i, p) in parts.withIndex()) {
                        log(if (i == 0) "Downloading video…" else "Downloading audio $i…")
                        ParallelDownloader.download(p.url, p.file, p.len, tracker.done)
                    }
                } finally { tick.cancel() }
            }
            log("Download finished")

            // ---- extras: cover, subtitles, chapters
            var thumb: File? = null
            var thumbExt = "jpg"
            val img = info.thumbnails.maxByOrNull { it.height }
            if (img != null) try {
                val e = img.url.substringBefore('?').substringAfterLast('.', "jpg").lowercase()
                thumbExt = if (e in listOf("jpg", "jpeg", "png", "webp")) e else "jpg"
                thumb = File(work, "cover.$thumbExt").also { Net.fetchToFile(img.url, it) }
            } catch (e: Exception) { log("Cover skipped: ${e.message}"); thumb = null }

            var subFile: File? = null
            val sub = pickSubtitle(info.subtitles)
            if (sub != null) try {
                val f = File(work, "sub.vtt")
                Net.fetchToFile(forceVtt(sub.content), f)
                if (f.length() > 0 && f.readText().trimStart().startsWith("WEBVTT")) subFile = f
                else log("Subtitles skipped (not WebVTT)")
            } catch (e: Exception) { log("Subtitles skipped: ${e.message}") }

            var metaFile: File? = null
            val segs = info.streamSegments
            if (segs.isNotEmpty()) {
                val sb = StringBuilder(";FFMETADATA1\n")
                for ((i, s) in segs.withIndex()) {
                    val st = s.startTimeSeconds * 1000L
                    val en = (if (i + 1 < segs.size) segs[i + 1].startTimeSeconds.toLong() else info.duration) * 1000L
                    if (en > st) sb.append("[CHAPTER]\nTIMEBASE=1/1000\nSTART=$st\nEND=$en\ntitle=${escMeta(s.title)}\n")
                }
                metaFile = File(work, "meta.txt").also { it.writeText(sb.toString()) }
            }
            log("Extras: cover=${thumb != null} subs=${subFile != null} chapters=${metaFile != null}")

            // ---- mux
            DownloadState.status = "Merging…"; DownloadState.progress = -1; notify("Merging…", -1)
            val muxed = File(work, "out.mkv")
            val audioFiles = parts.drop(1).map { it.file }

            fun attempt(extras: Boolean): Boolean {
                muxed.delete()
                val a = mutableListOf("-y", "-hide_banner", "-loglevel", "error", "-i", parts[0].file.path)
                var idx = 1
                val audioIdx = mutableListOf<Int>()
                for (af in audioFiles) { a += listOf("-i", af.path); audioIdx += idx++ }
                var subIdx = -1
                var metaIdx = -1
                if (extras && subFile != null) { a += listOf("-i", subFile.path); subIdx = idx++ }
                if (extras && metaFile != null) { a += listOf("-f", "ffmetadata", "-i", metaFile.path); metaIdx = idx++ }
                if (extras && thumb != null) a += listOf("-attach", thumb.path)

                if (v.isVideoOnly) {
                    a += listOf("-map", "0:v:0")
                    audioIdx.forEach { a += listOf("-map", "$it:a:0") }
                } else a += listOf("-map", "0")
                if (subIdx >= 0) a += listOf("-map", "$subIdx:s:0")
                a += listOf("-map_chapters", if (metaIdx >= 0) "$metaIdx" else "-1")
                a += listOf("-map_metadata", "-1", "-c", "copy", "-metadata", "title=${info.name}")

                pick.audios.forEachIndexed { j, s ->
                    val loc = s.audioLocale
                    if (loc != null) {
                        try { a += listOf("-metadata:s:a:$j", "language=${loc.isO3Language}") } catch (e: Exception) { }
                        val dn = loc.getDisplayLanguage(Locale.ENGLISH)
                        if (dn.isNotBlank()) a += listOf("-metadata:s:a:$j", "title=$dn")
                    }
                }
                if (subIdx >= 0) a += listOf("-metadata:s:s:0", "language=eng")
                if (extras && thumb != null) {
                    val mime = when (thumbExt) { "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg" }
                    a += listOf("-metadata:s:t:0", "mimetype=$mime", "-metadata:s:t:0", "filename=cover.$thumbExt")
                }
                a += muxed.path
                return ffmpeg(a)
            }

            var ok = attempt(true)
            if (!ok) { log("Retrying without subtitles/cover/chapters…"); ok = attempt(false) }
            if (!ok) { log("Merge failed"); return false }

            // ---- trimming (same logic as the script)
            var result = muxed
            if (startStr.isNotBlank() || skipSec > 0) {
                val dur = info.duration.toDouble()
                if (dur > 0) {
                    val start = parseTime(startStr)
                    val end = if (skipSec > 0) max(0.0, dur - skipSec) else dur
                    if (end <= start) {
                        log("Trim range is empty - skipping trim")
                    } else {
                        DownloadState.status = "Trimming…"; notify("Trimming…", -1)
                        log("Trimming: ${fmtTime(start)} → ${fmtTime(end)}")
                        val trimmed = File(work, "trimmed.mkv")
                        val tOk = ffmpeg(listOf(
                            "-y", "-hide_banner", "-loglevel", "error", "-i", muxed.path,
                            "-ss", secs(start), "-to", secs(end), "-map", "0", "-c", "copy", trimmed.path
                        ))
                        if (tOk) { result = trimmed; log("Trimmed version will replace original") }
                        else log("Trim failed - keeping untrimmed")
                    }
                } else log("Could not get duration - skipping trim")
            } else log("No trimming requested")

            // ---- save to final folder
            try {
                result.copyTo(finalFile, overwrite = true)
            } catch (e: IOException) {
                log("Could not save file: ${e.message}")
                return false
            }
            log("Saved: ${finalFile.name}")
            return true
        } finally {
            work.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ stream picking

    /** bestvideo[height<=1080][vcodec^=avc1] + bn audio + en audio, else best video + best audio. */
    private fun pickStreams(info: StreamInfo): Pick? {
        val vo = info.videoOnlyStreams.filter { it.isUrl && it.height <= 1080 }
        val h264 = vo.filter { (it.codec ?: "").startsWith("avc1") }
        val cmp = compareBy<VideoStream>({ it.height }, { it.fps }, { it.bitrate })
        val v = h264.maxWithOrNull(cmp) ?: vo.maxWithOrNull(cmp)
        if (v == null) {
            val muxed = info.videoStreams.filter { it.isUrl }.maxWithOrNull(cmp) ?: return null
            return Pick(muxed, emptyList())
        }
        val audios = info.audioStreams.filter { it.isUrl && it.audioTrackType != AudioTrackType.DESCRIPTIVE }
        fun best(l: List<AudioStream>): AudioStream? = l.maxByOrNull { max(it.averageBitrate, it.bitrate) }
        val bn = best(audios.filter { it.audioLocale?.language == "bn" })
        val en = best(audios.filter { it.audioLocale?.language == "en" })
        val chosen = if (bn != null && en != null && bn !== en) {
            listOf(bn, en)
        } else {
            val originals = audios.filter { it.audioTrackType == AudioTrackType.ORIGINAL }
            listOfNotNull(best(if (originals.isNotEmpty()) originals else audios))
        }
        return Pick(v, chosen)
    }

    private fun pickSubtitle(subs: List<SubtitlesStream>): SubtitlesStream? =
        subs.firstOrNull { !it.isAutoGenerated && it.languageTag.startsWith("en") }
            ?: subs.firstOrNull { it.languageTag.startsWith("en") }

    private fun forceVtt(u: String): String =
        if (Regex("([?&])fmt=[^&]*").containsMatchIn(u)) u.replace(Regex("([?&])fmt=[^&]*"), "$1fmt=vtt")
        else "$u&fmt=vtt"

    private fun lengthOf(s: Stream): Long {
        val l = s.itagItem?.contentLength ?: -1L
        return if (l > 0) l else ParallelDownloader.probeLength(s.content)
    }

    // ------------------------------------------------------------------ ffmpeg + helpers

    private fun ffmpeg(args: List<String>): Boolean {
        val session = FFmpegKit.executeWithArguments(args.toTypedArray())
        if (cancelled) throw CancellationException("cancelled")
        val ok = ReturnCode.isSuccess(session.returnCode)
        if (!ok) {
            val tail = (session.output ?: "").lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" | ")
            log("FFmpeg error: $tail")
        }
        return ok
    }

    private class Tracker(private val notify: (String, Int) -> Unit) {
        val done = AtomicLong()
        @Volatile var total = 0L
        private var lastBytes = 0L
        private var lastT = System.nanoTime()
        private var speed = 0.0

        fun tick(stage: String) {
            val now = System.nanoTime()
            val d = done.get()
            val dt = (now - lastT) / 1e9
            if (dt >= 0.4) {
                val inst = (d - lastBytes) / dt
                speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
                lastBytes = d; lastT = now
            }
            val pct = if (total > 0) ((d * 100) / total).toInt().coerceIn(0, 100) else -1
            val text = buildString {
                append(stage)
                if (pct >= 0) append(" $pct%")
                append(" · ${mb(speed.toLong())}/s · ${mb(d)}")
                if (total > 0) append(" / ${mb(total)}")
            }
            DownloadState.status = text
            DownloadState.progress = pct
            notify(text, pct)
        }

        private fun mb(b: Long) = String.format(Locale.US, "%.1f MB", b / 1048576.0)
    }

    fun parseTime(s: String): Double {
        val t = s.trim()
        if (t.isEmpty()) return 0.0
        val p = t.split(":")
        return try {
            when (p.size) {
                3 -> p[0].toInt() * 3600 + p[1].toInt() * 60 + p[2].toDouble()
                2 -> p[0].toInt() * 60 + p[1].toDouble()
                1 -> t.toDouble()
                else -> 0.0
            }
        } catch (e: NumberFormatException) { 0.0 }
    }

    private fun secs(d: Double) = String.format(Locale.US, "%.3f", d)

    private fun fmtTime(d: Double): String {
        val t = d.toLong()
        return "%d:%02d:%02d".format(t / 3600, (t % 3600) / 60, t % 60)
    }

    private fun escMeta(s: String) = s.replace("\n", " ")
        .replace("\\", "\\\\").replace("=", "\\=").replace(";", "\\;").replace("#", "\\#")

    private fun safeFileName(t: String): String {
        var s = t.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.', ' ')
        if (s.isEmpty()) s = "video"
        return s.take(150)
    }

    private fun sanitizeFolder(t: String): String {
        var s = Regex("[^\\p{L}\\p{N}\\p{M}_\\s\\-.]").replace(t, "")
        s = Regex("\\s+").replace(s, " ").trim().take(120)
        return if (s.isEmpty()) "Playlist" else s
    }
}
