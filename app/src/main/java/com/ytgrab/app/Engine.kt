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

    // =================================================================== info / options (used by the UI)

    private fun initExtractor(useCookies: Boolean): CookieStore? {
        val c = if (useCookies) CookieStore.load(File(COOKIES_FILE)) else null
        NewPipe.init(NPDownloader(c))
        return c
    }

    /** Blocking: call from a background thread. */
    fun fetch(url: String, useCookies: Boolean): Preview {
        initExtractor(useCookies)
        var single = url
        val listId = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
        if (listId != null && !listId.startsWith("RD")) {
            try {
                val plUrl = "https://www.youtube.com/playlist?list=$listId"
                val pl = PlaylistInfo.getInfo(plUrl)
                val all = ArrayList<StreamInfoItem>(pl.relatedItems)
                var next: Page? = pl.nextPage
                while (next != null) {
                    val pg = PlaylistInfo.getMoreItems(ServiceList.YouTube, plUrl, next)
                    all.addAll(pg.items)
                    next = pg.nextPage
                }
                if (all.size > 1) return Preview(url, null, pl.name, all)
                if (all.size == 1) single = all[0].url
            } catch (e: Exception) {
                // fall through: treat as a single video
            }
        }
        return Preview(single, StreamInfo.getInfo(single), null, emptyList())
    }

    fun presetOptions(): List<QOpt> = listOf(
        QOpt("Auto - best up to 1080p (H.264)", null, 1080),
        QOpt("720p max", null, 720),
        QOpt("480p max", null, 480),
        QOpt("360p max", null, 360),
        QOpt("240p max", null, 240)
    )

    fun videoOptions(info: StreamInfo): List<QOpt> {
        val out = mutableListOf(QOpt("Auto - best up to 1080p (H.264)", null, 1080))
        val vo = info.videoOnlyStreams.filter { it.isUrl }
        val best = vo.groupBy { Triple(it.height, it.fps, famOf(it)) }
            .map { (_, l) -> l.maxByOrNull { it.bitrate }!! }
        val sorted = best.sortedWith(
            compareByDescending<VideoStream> { it.height }
                .thenByDescending { it.fps }
                .thenBy { if (famOf(it) == "H.264") 0 else 1 }
        )
        for (s in sorted) out += QOpt(videoLabel(s, false), s, s.height)
        for (s in info.videoStreams.filter { it.isUrl }.sortedByDescending { it.height }) {
            out += QOpt(videoLabel(s, true), s, s.height)
        }
        return out
    }

    fun audioOptions(info: StreamInfo): List<AOpt> {
        val out = mutableListOf(AOpt("Best audio (auto)", null))
        info.audioStreams
            .filter { it.isUrl && it.audioTrackType != AudioTrackType.DESCRIPTIVE }
            .sortedByDescending { kbps(it) }
            .forEach { out += AOpt(audioLabel(it), it) }
        return out
    }

    fun audioTracks(info: StreamInfo): List<AudioTrack> {
        val audios = info.audioStreams.filter { it.isUrl && it.audioTrackType != AudioTrackType.DESCRIPTIVE }
        val out = ArrayList<AudioTrack>()
        for ((lang, list) in audios.groupBy { it.audioLocale?.language ?: "" }) {
            val best = list.maxByOrNull { kbps(it) } ?: continue
            val label = if (lang.isEmpty()) "Default audio"
            else Locale(lang).getDisplayLanguage(Locale.ENGLISH).ifBlank { lang } + " ($lang)"
            out += AudioTrack(lang, label, best, list.any { it.audioTrackType == AudioTrackType.ORIGINAL })
        }
        return out.sortedWith(compareByDescending<AudioTrack> { it.original }.thenBy { it.label })
    }

    fun fmtDuration(sec: Long): String {
        if (sec <= 0) return "?"
        return if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
        else "%d:%02d".format(sec / 60, sec % 60)
    }

    fun sanitizeFolder(t: String): String {
        var s = Regex("[^\\p{L}\\p{N}\\p{M}_\\s\\-.]").replace(t, "")
        s = Regex("\\s+").replace(s, " ").trim().take(120)
        return if (s.isEmpty()) "Playlist" else s
    }

    private fun kbps(a: AudioStream): Int {
        val x = max(a.averageBitrate, a.bitrate)
        return if (x > 4000) x / 1000 else x
    }

    private fun famOf(s: VideoStream): String {
        val c = s.codec ?: ""
        return when {
            c.startsWith("avc1") -> "H.264"
            c.startsWith("vp09") || c.startsWith("vp9") -> "VP9"
            c.startsWith("av01") -> "AV1"
            c.isEmpty() -> "?"
            else -> c.substringBefore('.')
        }
    }

    private fun sizeOf(s: Stream): String? {
        val l = s.itagItem?.contentLength ?: -1L
        return if (l > 0) String.format(Locale.US, "%.1f MB", l / 1048576.0) else null
    }

    private fun videoLabel(s: VideoStream, muxed: Boolean): String = buildString {
        append("${s.height}p")
        if (s.fps > 30) append(s.fps)
        append(" · ${famOf(s)}")
        sizeOf(s)?.let { append(" · $it") }
        if (muxed) append(" · video+audio")
    }

    private fun audioLabel(a: AudioStream): String {
        val c = a.codec ?: ""
        val codec = when {
            c.startsWith("mp4a") -> "AAC"
            c.startsWith("opus") -> "Opus"
            c.isEmpty() -> "Audio"
            else -> c.substringBefore('.')
        }
        val lang = a.audioLocale?.language
        return buildString {
            append(codec)
            append(" · ${kbps(a)} kbps")
            sizeOf(a)?.let { append(" · $it") }
            if (!lang.isNullOrEmpty()) append(" · $lang")
        }
    }

    // =================================================================== download job

    suspend fun run(ctx: Context, job: DlJob, notify: (String, Int) -> Unit): String {
        cancelled = false
        notifyHolder = notify
        val cookies = initExtractor(job.useCookies)
        if (job.useCookies) log(if (cookies != null) "Cookies loaded (${cookies.size})" else "No usable cookies.txt - continuing without")

        val outDir = File(BASE_DIR, job.folder)
        outDir.mkdirs()
        if (!outDir.isDirectory || !outDir.canWrite()) {
            log("Cannot write to $outDir - grant 'All files access' to the app")
            return "No storage access"
        }
        log("Saving to: ${outDir.path}")

        val total = job.items.size
        var ok = 0
        for ((i, item) in job.items.withIndex()) {
            if (cancelled) throw CancellationException("cancelled")
            log(if (total > 1) "\n[${i + 1}/$total]" else "\n[Single video]")
            val success = try {
                downloadOne(ctx, item, outDir, job.opts, notify)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Failed: ${e.message ?: e.javaClass.simpleName}")
                false
            }
            if (success) ok++
        }
        val summary = "Finished: $ok/$total successful"
        log("\n$summary\nLocation: ${outDir.path}")
        return summary
    }

    private class Cover(val file: File, val ext: String) {
        val mime: String get() = when (ext) { "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg" }
    }

    private data class Part(val url: String, val file: File, val len: Long)

    private suspend fun downloadOne(
        ctx: Context, item: JobItem, outDir: File, o: DlOptions, notify: (String, Int) -> Unit
    ): Boolean {
        DownloadState.status = "Reading video info…"; DownloadState.progress = -1; notify("Reading video info…", -1)
        val info: StreamInfo = item.info ?: (try {
            StreamInfo.getInfo(item.url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not read video: ${e.message ?: e.javaClass.simpleName}")
            return false
        })
        log("Title: ${info.name}")
        val prefix = if (item.number > 0) "%02d - ".format(item.number) else ""
        val base = prefix + safeFileName(info.name)
        return if (o.audioOnly) downloadAudio(ctx, info, outDir, base, o, notify)
        else downloadVideo(ctx, info, outDir, base, o, notify)
    }

    // ------------------------------------------------------------------ video

    private suspend fun downloadVideo(
        ctx: Context, info: StreamInfo, outDir: File, base: String, o: DlOptions, notify: (String, Int) -> Unit
    ): Boolean {
        val v = o.video ?: autoVideo(info, o.maxHeight)
        if (v == null) { log("No suitable video stream found"); return false }
        val audios = if (v.isVideoOnly) selectAudios(info, o) else emptyList()
        log("Video: ${v.height}p ${v.codec ?: ""}  |  Audio tracks: ${audios.size}" +
            audios.joinToString(prefix = " (", postfix = ")") { it.audioLocale?.language ?: "default" })

        val finalFile = File(outDir, "$base.mkv")
        if (finalFile.exists()) { log("Already downloaded - skipping"); return true }

        val work = File(ctx.cacheDir, "job_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val parts = mutableListOf(Part(v.content, File(work, "video." + (v.format?.suffix ?: "mp4")), lengthOf(v)))
            audios.forEachIndexed { i, a ->
                parts += Part(a.content, File(work, "audio$i." + (a.format?.suffix ?: "m4a")), lengthOf(a))
            }
            downloadParts(parts) { i -> if (i == 0) "Downloading video…" else "Downloading audio $i…" }
            log("Download finished")

            val cover = if (o.cover) fetchCover(info, work) else null
            val subFile = if (o.subs) fetchSubs(info, work) else null
            val metaFile = if (o.chapters) buildMeta(info, work) else null
            log("Extras: cover=${cover != null} subs=${subFile != null} chapters=${metaFile != null}")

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
                if (extras && cover != null) a += listOf("-attach", cover.file.path)

                if (v.isVideoOnly) {
                    a += listOf("-map", "0:v:0")
                    audioIdx.forEach { a += listOf("-map", "$it:a:0") }
                } else a += listOf("-map", "0")
                if (subIdx >= 0) a += listOf("-map", "$subIdx:s:0")
                a += listOf("-map_chapters", if (metaIdx >= 0) "$metaIdx" else "-1")
                a += listOf("-map_metadata", "-1", "-c", "copy", "-metadata", "title=${info.name}")

                audios.forEachIndexed { j, s ->
                    val loc = s.audioLocale
                    if (loc != null) {
                        try { a += listOf("-metadata:s:a:$j", "language=${loc.isO3Language}") } catch (e: Exception) { }
                        val dn = loc.getDisplayLanguage(Locale.ENGLISH)
                        if (dn.isNotBlank()) a += listOf("-metadata:s:a:$j", "title=$dn")
                    }
                }
                if (subIdx >= 0) a += listOf("-metadata:s:s:0", "language=eng")
                if (extras && cover != null) {
                    a += listOf("-metadata:s:t:0", "mimetype=${cover.mime}", "-metadata:s:t:0", "filename=cover.${cover.ext}")
                }
                a += muxed.path
                return ffmpeg(a)
            }

            var ok = attempt(true)
            if (!ok) { log("Retrying without subtitles/cover/chapters…"); ok = attempt(false) }
            if (!ok) { log("Merge failed"); return false }

            val result = applyTrim(muxed, work, "mkv", o, info, false, cover, notify)
            return saveTo(result, finalFile)
        } finally {
            work.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ audio only

    private suspend fun downloadAudio(
        ctx: Context, info: StreamInfo, outDir: File, base: String, o: DlOptions, notify: (String, Int) -> Unit
    ): Boolean {
        val a = selectAudios(info, o).firstOrNull()
        if (a == null) { log("No audio stream found"); return false }
        val aac = (a.codec ?: "").startsWith("mp4a") || a.format?.suffix == "m4a"
        val ext = if (aac) "m4a" else "opus"
        log("Audio: ${audioLabel(a)}  ->  .$ext")

        val finalFile = File(outDir, "$base.$ext")
        if (finalFile.exists()) { log("Already downloaded - skipping"); return true }

        val work = File(ctx.cacheDir, "job_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val src = File(work, "audio." + (a.format?.suffix ?: "m4a"))
            downloadParts(listOf(Part(a.content, src, lengthOf(a)))) { "Downloading audio…" }
            log("Download finished")

            // cover + chapters only for m4a (ogg/opus has no simple equivalent)
            val rawCover = if (o.cover && aac) fetchCover(info, work) else null
            val cover: Cover? = if (rawCover != null && rawCover.ext in listOf("jpg", "jpeg", "png")) rawCover
            else { if (rawCover != null) log("Cover skipped (format ${rawCover.ext})"); null }
            val metaFile = if (o.chapters && aac) buildMeta(info, work) else null
            log("Extras: cover=${cover != null} chapters=${metaFile != null}")

            DownloadState.status = "Converting…"; DownloadState.progress = -1; notify("Converting…", -1)
            val out = File(work, "out.$ext")

            fun attempt(extras: Boolean): Boolean {
                out.delete()
                val c = mutableListOf("-y", "-hide_banner", "-loglevel", "error", "-i", src.path)
                var idx = 1
                var coverIdx = -1
                var metaIdx = -1
                if (extras && cover != null) { c += listOf("-i", cover.file.path); coverIdx = idx++ }
                if (extras && metaFile != null) { c += listOf("-f", "ffmetadata", "-i", metaFile.path); metaIdx = idx++ }
                c += listOf("-map", "0:a:0")
                if (coverIdx >= 0) c += listOf("-map", "$coverIdx:v")
                c += listOf("-map_chapters", if (metaIdx >= 0) "$metaIdx" else "-1")
                c += listOf("-map_metadata", "-1", "-c", "copy")
                if (coverIdx >= 0) c += listOf("-disposition:v:0", "attached_pic")
                c += listOf("-metadata", "title=${info.name}")
                val artist = info.uploaderName
                if (!artist.isNullOrBlank()) c += listOf("-metadata", "artist=$artist")
                c += out.path
                return ffmpeg(c)
            }

            var ok = attempt(true)
            if (!ok) { log("Retrying without cover/chapters…"); ok = attempt(false) }
            if (!ok) { log("Convert failed"); return false }

            val result = applyTrim(out, work, ext, o, info, true, cover, notify)
            return saveTo(result, finalFile)
        } finally {
            work.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ shared steps

    private suspend fun downloadParts(parts: List<Part>, label: (Int) -> String) {
        val tracker = Tracker(notifyHolder)
        tracker.total = parts.sumOf { max(it.len, 0L) }
        coroutineScope {
            val tick = launch { while (isActive) { tracker.tick("Downloading"); delay(500) } }
            try {
                for ((i, p) in parts.withIndex()) {
                    log(label(i))
                    ParallelDownloader.download(p.url, p.file, p.len, tracker.done)
                }
            } finally { tick.cancel() }
        }
    }

    // notify callback is passed once per job through run(); keep a reference for Tracker
    private var notifyHolder: (String, Int) -> Unit = { _, _ -> }

    private fun saveTo(result: File, finalFile: File): Boolean {
        return try {
            result.copyTo(finalFile, overwrite = true)
            log("Saved: ${finalFile.name}")
            true
        } catch (e: IOException) {
            log("Could not save file: ${e.message}")
            false
        }
    }

    private fun applyTrim(
        src: File, work: File, ext: String, o: DlOptions, info: StreamInfo,
        audioOnly: Boolean, cover: Cover?, notify: (String, Int) -> Unit
    ): File {
        if (o.startStr.isBlank() && o.skipSec <= 0) { log("No trimming requested"); return src }
        val dur = info.duration.toDouble()
        if (dur <= 0) { log("Could not get duration - skipping trim"); return src }
        val start = parseTime(o.startStr)
        val end = if (o.skipSec > 0) max(0.0, dur - o.skipSec) else dur
        if (end <= start) { log("Trim range is empty - skipping trim"); return src }
        DownloadState.status = "Trimming…"; DownloadState.progress = -1; notify("Trimming…", -1)
        log("Trimming: ${fmtTime(start)} → ${fmtTime(end)}")
        val dst = File(work, "trimmed.$ext")
        var ok = trimCmd(src, dst, start, end, audioOnly, cover, true)
        if (!ok) ok = trimCmd(src, dst, start, end, audioOnly, cover, false)
        return if (ok) { log("Trimmed version will replace original"); dst }
        else { log("Trim failed - keeping untrimmed"); src }
    }

    private fun trimCmd(src: File, dst: File, start: Double, end: Double, audioOnly: Boolean, cover: Cover?, withCover: Boolean): Boolean {
        dst.delete()
        val t = mutableListOf(
            "-y", "-hide_banner", "-loglevel", "error", "-i", src.path,
            "-ss", secs(start), "-to", secs(end)
        )
        if (audioOnly) {
            t += listOf("-map", "0:a:0")
            if (withCover) t += listOf("-map", "0:v?")
            t += listOf("-map_chapters", "0")
        } else {
            t += listOf("-map", "0:v:0", "-map", "0:a?", "-map", "0:s?", "-map_chapters", "0")
            if (withCover && cover != null) {
                t += listOf(
                    "-attach", cover.file.path,
                    "-metadata:s:t:0", "mimetype=${cover.mime}",
                    "-metadata:s:t:0", "filename=cover.${cover.ext}"
                )
            }
        }
        t += listOf("-c", "copy", dst.path)
        return ffmpeg(t)
    }

    private fun fetchCover(info: StreamInfo, work: File): Cover? {
        val img = info.thumbnails.maxByOrNull { it.height } ?: return null
        return try {
            val raw = img.url.substringBefore('?').substringAfterLast('.', "jpg").lowercase()
            val ext = if (raw in listOf("jpg", "jpeg", "png", "webp")) raw else "jpg"
            val f = File(work, "cover.$ext")
            Net.fetchToFile(img.url, f)
            Cover(f, ext)
        } catch (e: Exception) {
            log("Cover skipped: ${e.message}")
            null
        }
    }

    private fun fetchSubs(info: StreamInfo, work: File): File? {
        val sub = pickSubtitle(info.subtitles) ?: return null
        return try {
            val f = File(work, "sub.vtt")
            Net.fetchToFile(forceVtt(sub.content), f)
            if (f.length() > 0 && f.readText().trimStart().startsWith("WEBVTT")) f
            else { log("Subtitles skipped (not WebVTT)"); null }
        } catch (e: Exception) {
            log("Subtitles skipped: ${e.message}")
            null
        }
    }

    private fun buildMeta(info: StreamInfo, work: File): File? {
        val segs = info.streamSegments
        if (segs.isEmpty()) return null
        val sb = StringBuilder(";FFMETADATA1\n")
        for ((i, s) in segs.withIndex()) {
            val st = s.startTimeSeconds * 1000L
            val en = (if (i + 1 < segs.size) segs[i + 1].startTimeSeconds.toLong() else info.duration) * 1000L
            if (en > st) sb.append("[CHAPTER]\nTIMEBASE=1/1000\nSTART=$st\nEND=$en\ntitle=${escMeta(s.title)}\n")
        }
        return File(work, "meta.txt").also { it.writeText(sb.toString()) }
    }

    // ------------------------------------------------------------------ stream picking

    private fun autoVideo(info: StreamInfo, maxH: Int): VideoStream? {
        val cmp = compareBy<VideoStream>({ it.height }, { it.fps }, { it.bitrate })
        val vo = info.videoOnlyStreams.filter { it.isUrl && it.height <= maxH }
        val h264 = vo.filter { (it.codec ?: "").startsWith("avc1") }
        return h264.maxWithOrNull(cmp)
            ?: vo.maxWithOrNull(cmp)
            ?: info.videoStreams.filter { it.isUrl && it.height <= maxH }.maxWithOrNull(cmp)
            ?: info.videoStreams.filter { it.isUrl }.minWithOrNull(compareBy<VideoStream> { it.height })
            ?: info.videoOnlyStreams.filter { it.isUrl }.minWithOrNull(compareBy<VideoStream> { it.height })
    }

    private fun selectAudios(info: StreamInfo, o: DlOptions): List<AudioStream> {
        o.audios?.let { if (it.isNotEmpty()) return it }
        val tracks = audioTracks(info)
        val wanted = tracks.filter { it.lang.isNotEmpty() && it.lang in o.langs }
        if (wanted.isNotEmpty()) return wanted.map { it.stream }
        val pick = tracks.firstOrNull { it.original } ?: tracks.maxByOrNull { kbps(it.stream) }
        return if (pick != null) listOf(pick.stream) else emptyList()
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
}
