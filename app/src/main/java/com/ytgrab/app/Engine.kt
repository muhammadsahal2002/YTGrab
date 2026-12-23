package com.ytgrab.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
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
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max

object Engine {
    const val BASE_DIR = "/storage/emulated/0/YouTube/Video/"
    const val COOKIES_FILE = "/storage/emulated/0/YouTube/Cookies/cookies.txt"
    const val MUSIC_DIR = "/storage/emulated/0/YouTube/Music/"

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
        val out = mutableListOf(AOpt("Best Opus (auto)", null))
        val all = info.audioStreams.filter { it.isUrl && it.audioTrackType != AudioTrackType.DESCRIPTIVE }
        val opus = all.filter { !isAac(it) }.ifEmpty { all }
        opus.sortedByDescending { kbps(it) }.forEach { out += AOpt(audioLabel(it), it) }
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

    private fun isAac(a: AudioStream): Boolean =
        (a.codec ?: "").startsWith("mp4a") || a.format?.suffix == "m4a"

    private fun sameTrack(a: AudioStream, b: AudioStream): Boolean =
        a.audioLocale?.language == b.audioLocale?.language && a.audioTrackType != AudioTrackType.DESCRIPTIVE

    private fun aacFor(info: StreamInfo, s: AudioStream): AudioStream? =
        info.audioStreams.filter { it.isUrl && isAac(it) && sameTrack(it, s) }.maxByOrNull { kbps(it) }

    private fun opusFor(info: StreamInfo, s: AudioStream): AudioStream? =
        info.audioStreams.filter { it.isUrl && !isAac(it) && sameTrack(it, s) }.maxByOrNull { kbps(it) }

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

    private var notifyHolder: (String, Int) -> Unit = { _, _ -> }

    suspend fun run(ctx: Context, job: DlJob, notify: (String, Int) -> Unit): String {
        cancelled = false
        notifyHolder = notify
        val cookies = initExtractor(job.useCookies)
        if (job.useCookies) log(if (cookies != null) "Cookies loaded (${cookies.size})" else "No usable cookies.txt - continuing without")

        val outDir = File(job.outDir)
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
        val title = o.titleOverride?.takeIf { it.isNotBlank() } ?: info.name
        val artist = o.artistOverride?.takeIf { it.isNotBlank() } ?: info.uploaderName
        log("Title: $title")
        val prefix = if (item.number > 0) "%02d - ".format(item.number) else ""
        val base = prefix + safeFileName(title)
        return if (o.audioOnly) downloadAudio(ctx, info, outDir, base, title, artist, item.url, o, notify)
        else downloadVideo(ctx, info, outDir, base, title, artist, o, notify)
    }

    // ------------------------------------------------------------------ video

    private suspend fun downloadVideo(
        ctx: Context, info: StreamInfo, outDir: File, base: String, title: String, artist: String?,
        o: DlOptions, notify: (String, Int) -> Unit
    ): Boolean {
        val v = o.video ?: autoVideo(info, o.maxHeight)
        if (v == null) { log("No suitable video stream found"); return false }
        var audios = if (v.isVideoOnly) selectAudios(info, o) else emptyList()

        val removeMode = o.sbMode == "remove"
        if (removeMode && o.container == "mp4") log("SponsorBlock removal saves as MKV")
        val wantMp4 = o.container == "mp4" && !removeMode
        if (wantMp4) audios = audios.map { if (isAac(it)) it else (aacFor(info, it) ?: it) }
        val mp4Possible = wantMp4 && audios.all { isAac(it) }
        if (wantMp4 && !mp4Possible) log("MP4 needs AAC audio, none available - using MKV")

        log("Video: ${v.height}p ${v.codec ?: ""}  |  Audio tracks: ${audios.size}" +
            audios.joinToString(prefix = " (", postfix = ")") { it.audioLocale?.language ?: "default" })

        val wantExt = if (mp4Possible) "mp4" else "mkv"
        if (File(outDir, "$base.$wantExt").exists()) { log("Already downloaded - skipping"); return true }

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
            val sbSegs = if (o.sbMode != "off") fetchSponsorSegments(info, o.sbCategories) else emptyList()
            val metaFile = if (o.chapters || (o.sbMode == "mark" && sbSegs.isNotEmpty()))
                buildMeta(info, work, if (o.sbMode == "mark") sbSegs else emptyList()) else null
            log("Extras: cover=${cover != null} subs=${subFile != null} chapters=${metaFile != null}")

            DownloadState.status = "Merging…"; DownloadState.progress = -1; notifyHolder("Merging…", -1)
            val audioFiles = parts.drop(1).map { it.file }
            var produced: File? = null

            fun attempt(extras: Boolean, mp4: Boolean): Boolean {
                val outFile = File(work, if (mp4) "out.mp4" else "out.mkv")
                outFile.delete()
                val a = mutableListOf("-y", "-hide_banner", "-loglevel", "error", "-i", parts[0].file.path)
                var idx = 1
                val audioIdx = mutableListOf<Int>()
                for (af in audioFiles) { a += listOf("-i", af.path); audioIdx += idx++ }
                var subIdx = -1
                var metaIdx = -1
                var coverIdx = -1
                if (extras && subFile != null) { a += listOf("-i", subFile.path); subIdx = idx++ }
                if (extras && metaFile != null) { a += listOf("-f", "ffmetadata", "-i", metaFile.path); metaIdx = idx++ }
                val useCover = extras && cover != null && (!mp4 || cover.ext == "jpg" || cover.ext == "jpeg" || cover.ext == "png")
                if (useCover && cover != null) {
                    if (mp4) { a += listOf("-i", cover.file.path); coverIdx = idx++ }
                    else a += listOf("-attach", cover.file.path)
                }

                if (v.isVideoOnly) {
                    a += listOf("-map", "0:v:0")
                    audioIdx.forEach { a += listOf("-map", "$it:a:0") }
                } else a += listOf("-map", "0")
                if (subIdx >= 0) a += listOf("-map", "$subIdx:s:0")
                if (coverIdx >= 0) a += listOf("-map", "$coverIdx:v")
                a += listOf("-map_chapters", if (metaIdx >= 0) "$metaIdx" else "-1")
                a += listOf("-map_metadata", "-1", "-c", "copy")
                if (subIdx >= 0 && mp4) a += listOf("-c:s", "mov_text")
                if (coverIdx >= 0) a += listOf("-disposition:v:1", "attached_pic")
                if (o.metadata) {
                    a += listOf("-metadata", "title=$title")
                    if (!artist.isNullOrBlank()) a += listOf("-metadata", "artist=$artist")
                }
                audios.forEachIndexed { j, s ->
                    val loc = s.audioLocale
                    if (loc != null) {
                        try { a += listOf("-metadata:s:a:$j", "language=${loc.isO3Language}") } catch (e: Exception) { }
                        val dn = loc.getDisplayLanguage(Locale.ENGLISH)
                        if (dn.isNotBlank()) a += listOf("-metadata:s:a:$j", "title=$dn")
                    }
                }
                if (subIdx >= 0) a += listOf("-metadata:s:s:0", "language=eng")
                if (useCover && !mp4 && cover != null) {
                    a += listOf("-metadata:s:t:0", "mimetype=${cover.mime}", "-metadata:s:t:0", "filename=cover.${cover.ext}")
                }
                a += outFile.path
                val ok = ffmpeg(a)
                if (ok) produced = outFile
                return ok
            }

            val plan = if (mp4Possible) listOf(true to true, false to true, true to false, false to false)
            else listOf(true to false, false to false)
            var ok = false
            for ((n, step) in plan.withIndex()) {
                if (n > 0) log("Retrying with fewer extras" + (if (!step.second && mp4Possible) " / MKV" else "") + "…")
                if (attempt(step.first, step.second)) { ok = true; break }
            }
            val merged = produced
            if (!ok || merged == null) { log("Merge failed"); return false }
            val mp4Used = merged.name.endsWith(".mp4")

            val cut = if (removeMode) cutPass(merged, work, o, info, sbSegs, audios.size, subFile != null, cover, notify) else null
            val result = cut ?: applyTrim(merged, work, if (mp4Used) "mp4" else "mkv", o, info, false, cover, mp4Used, notify)
            return saveTo(result, File(outDir, "$base." + (if (mp4Used) "mp4" else "mkv")))
        } finally {
            work.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ audio (always Opus + cover, like audio.py)

    private class JpegCover(val bytes: ByteArray, val w: Int, val h: Int)

    private suspend fun downloadAudio(
        ctx: Context, info: StreamInfo, outDir: File, base: String, title: String, artist: String?,
        srcUrl: String, o: DlOptions, notify: (String, Int) -> Unit
    ): Boolean {
        val a = pickOpus(info, o)
        if (a == null) { log("No audio stream found"); return false }
        val srcIsOpus = !isAac(a)
        log("Audio: ${audioLabel(a)}" + if (srcIsOpus) "  (Opus, copied without re-encoding)" else "  (will be converted to Opus)")

        if (File(outDir, "$base.opus").exists()) { log("Already downloaded - skipping"); return true }

        // trimming: start time + "skip from end", same rules as audio.py
        var start = 0.0
        var length = 0.0
        if (o.startStr.isNotBlank() || o.skipSec > 0) {
            val dur = info.duration.toDouble()
            if (dur > 0) {
                start = parseTime(o.startStr)
                val end = dur - o.skipSec
                if (end <= start) { log("End time must be greater than start time"); return false }
                length = end - start
                log("Trimming: ${fmtTime(start)} → ${fmtTime(end)}")
            } else log("Could not get duration - skipping trim")
        }
        val trimStart = start
        val trimLength = length

        val work = File(ctx.cacheDir, "job_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val src = File(work, "audio." + (a.format?.suffix ?: "webm"))
            downloadParts(listOf(Part(a.content, src, lengthOf(a)))) { "Downloading audio…" }
            log("Download finished")

            val cover = if (o.cover) fetchCoverJpeg(info) else null
            val picture = if (cover != null) pictureBlock(cover.bytes, cover.w, cover.h) else null
            log("Extras: cover=${picture != null}")

            DownloadState.status = "Converting…"; DownloadState.progress = -1; notifyHolder("Converting…", -1)

            fun encode(codec: List<String>, ext: String, withPicture: Boolean): File? {
                val out = File(work, "out.$ext")
                out.delete()
                val c = mutableListOf("-y", "-hide_banner", "-loglevel", "error")
                if (trimLength > 0) c += listOf("-ss", secs(trimStart))
                c += listOf("-i", src.path)
                if (trimLength > 0) c += listOf("-t", secs(trimLength))
                c += listOf("-map", "0:a:0", "-map_metadata", "-1", "-map_chapters", "-1")
                c += codec
                if (o.metadata) {
                    c += listOf("-metadata", "title=$title")
                    if (!artist.isNullOrBlank()) c += listOf("-metadata", "artist=$artist")
                    val y = yearOf(info)
                    if (y.isNotEmpty()) c += listOf("-metadata", "date=$y")
                    c += listOf("-metadata", "Source=$srcUrl")
                }
                if (withPicture && picture != null) c += listOf("-metadata", "METADATA_BLOCK_PICTURE=$picture")
                c += out.path
                return if (ffmpeg(c)) out else null
            }

            var result: File?
            var ext = "opus"
            if (srcIsOpus) {
                val copy = listOf("-c:a", "copy")
                result = encode(copy, "opus", true)
                if (result == null && picture != null) { log("Retrying without cover…"); result = encode(copy, "opus", false) }
            } else {
                val libopus = listOf("-c:a", "libopus", "-b:a", "192k")
                val native = listOf("-c:a", "opus", "-strict", "-2", "-b:a", "192k")
                result = encode(libopus, "opus", true) ?: encode(libopus, "opus", false)
                    ?: encode(native, "opus", true) ?: encode(native, "opus", false)
                if (result == null) {
                    log("No Opus encoder in this FFmpeg - keeping the original codec as .m4a")
                    ext = "m4a"
                    result = encode(listOf("-c:a", "copy"), "m4a", false)
                }
            }
            if (result == null) { log("Convert failed"); return false }
            return saveTo(result, File(outDir, "$base.$ext"))
        } finally {
            work.deleteRecursively()
        }
    }

    /** Best Opus stream of the original track (or the exact one picked in the list). */
    private fun pickOpus(info: StreamInfo, o: DlOptions): AudioStream? {
        o.audios?.firstOrNull()?.let { return it }
        val all = info.audioStreams.filter { it.isUrl && it.audioTrackType != AudioTrackType.DESCRIPTIVE }
        val originals = all.filter { it.audioTrackType == AudioTrackType.ORIGINAL }
        val pool = if (originals.isNotEmpty()) originals else all
        return pool.filter { !isAac(it) }.maxByOrNull { kbps(it) }
            ?: all.filter { !isAac(it) }.maxByOrNull { kbps(it) }
            ?: pool.maxByOrNull { kbps(it) }
    }

    private fun yearOf(info: StreamInfo): String =
        Regex("\\b(19|20)\\d{2}\\b").find(info.textualUploadDate ?: "")?.value ?: ""

    /** Downloads the thumbnail and converts it to JPEG (like the PIL step in audio.py). */
    private fun fetchCoverJpeg(info: StreamInfo): JpegCover? {
        val imgs = info.thumbnails.sortedByDescending { it.height }.take(3)
        for (img in imgs) {
            try {
                val req = Request.Builder().url(img.url).header("User-Agent", Net.UA_WEB).build()
                val raw: ByteArray = Net.client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) r.body?.bytes() else null
                } ?: continue
                val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: continue
                var q = 92
                var bytes = ByteArray(0)
                do {
                    val bos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)
                    bytes = bos.toByteArray()
                    q -= 8
                } while (bytes.size > 400_000 && q > 50)
                return JpegCover(bytes, bmp.width, bmp.height)
            } catch (e: Exception) {
                log("Cover attempt failed: ${e.message}")
            }
        }
        log("Cover skipped")
        return null
    }

    /** FLAC "picture" block, base64 - the standard way to put cover art into Ogg Opus tags. */
    private fun pictureBlock(jpeg: ByteArray, w: Int, h: Int): String {
        val mime = "image/jpeg".toByteArray(Charsets.US_ASCII)
        val bos = ByteArrayOutputStream()
        val out = DataOutputStream(bos)
        out.writeInt(3)              // front cover
        out.writeInt(mime.size)
        out.write(mime)
        out.writeInt(0)              // description length
        out.writeInt(w)
        out.writeInt(h)
        out.writeInt(24)             // colour depth
        out.writeInt(0)              // indexed colours
        out.writeInt(jpeg.size)
        out.write(jpeg)
        out.flush()
        return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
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
        audioOnly: Boolean, cover: Cover?, mp4: Boolean, notify: (String, Int) -> Unit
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
        var ok = trimCmd(src, dst, start, end, audioOnly, cover, mp4, true)
        if (!ok) ok = trimCmd(src, dst, start, end, audioOnly, cover, mp4, false)
        return if (ok) { log("Trimmed version will replace original"); dst }
        else { log("Trim failed - keeping untrimmed"); src }
    }

    private fun trimCmd(
        src: File, dst: File, start: Double, end: Double,
        audioOnly: Boolean, cover: Cover?, mp4: Boolean, withCover: Boolean
    ): Boolean {
        dst.delete()
        val t = mutableListOf(
            "-y", "-hide_banner", "-loglevel", "error", "-i", src.path,
            "-ss", secs(start), "-to", secs(end)
        )
        if (audioOnly) {
            t += listOf("-map", "0:a:0")
            if (withCover) t += listOf("-map", "0:v?")
            t += listOf("-map_chapters", "0")
        } else if (mp4) {
            t += listOf("-map", if (withCover) "0:v" else "0:v:0", "-map", "0:a?", "-map", "0:s?", "-map_chapters", "0")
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
            val ext = if (raw == "jpg" || raw == "jpeg" || raw == "png" || raw == "webp") raw else "jpg"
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

    private fun buildMeta(info: StreamInfo, work: File, mark: List<Seg> = emptyList()): File? {
        class Ch(val s: Double, val e: Double, val t: String)
        val dur = info.duration.toDouble()
        val segs = info.streamSegments
        val base = ArrayList<Ch>()
        for ((i, s) in segs.withIndex()) {
            val st = s.startTimeSeconds.toDouble()
            val en = if (i + 1 < segs.size) segs[i + 1].startTimeSeconds.toDouble() else dur
            if (en > st) base.add(Ch(st, en, s.title))
        }
        var chapters: List<Ch> = base
        if (mark.isNotEmpty() && dur > 0) {
            val cuts = java.util.TreeSet<Double>()
            cuts.add(0.0)
            cuts.add(dur)
            base.forEach { cuts.add(it.s); cuts.add(it.e) }
            mark.forEach { cuts.add(it.start.coerceIn(0.0, dur)); cuts.add(it.end.coerceIn(0.0, dur)) }
            val pts = cuts.toList()
            val pieces = ArrayList<Ch>()
            for (i in 0 until pts.size - 1) {
                val a = pts[i]
                val b = pts[i + 1]
                if (b - a < 0.05) continue
                val mid = (a + b) / 2
                val hit = mark.firstOrNull { mid >= it.start && mid <= it.end }
                val title = if (hit != null) "[SponsorBlock]: ${sbLabel(hit.category)}"
                else base.firstOrNull { mid >= it.s && mid <= it.e }?.t ?: "Video"
                val last = pieces.lastOrNull()
                if (last != null && last.t == title) pieces[pieces.size - 1] = Ch(last.s, b, title)
                else pieces.add(Ch(a, b, title))
            }
            chapters = pieces
        }
        if (chapters.isEmpty()) return null
        val out = StringBuilder(";FFMETADATA1\n")
        for (c in chapters) {
            val st = (c.s * 1000).toLong()
            val en = (c.e * 1000).toLong()
            if (en > st) out.append("[CHAPTER]\nTIMEBASE=1/1000\nSTART=$st\nEND=$en\ntitle=${escMeta(c.t)}\n")
        }
        return File(work, "meta.txt").also { it.writeText(out.toString()) }
    }

    // ------------------------------------------------------------------ SponsorBlock

    private class Seg(val start: Double, val end: Double, val category: String)

    private fun sbLabel(cat: String): String = when (cat) {
        "sponsor" -> "Sponsor"
        "selfpromo" -> "Self promotion"
        "interaction" -> "Interaction reminder"
        "intro" -> "Intro"
        "outro" -> "Outro"
        "preview" -> "Preview / recap"
        "music_offtopic" -> "Non-music section"
        "filler" -> "Filler"
        else -> cat
    }

    /** Looks segments up by the first 4 hex chars of the video id hash (the privacy-friendly SponsorBlock API). */
    private fun fetchSponsorSegments(info: StreamInfo, cats: List<String>): List<Seg> {
        if (cats.isEmpty()) return emptyList()
        val id: String = info.id ?: return emptyList()
        if (id.isEmpty()) return emptyList()
        try {
            val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
                .joinToString("") { "%02x".format(it) }.take(4)
            val catsJson = URLEncoder.encode(JSONArray(cats).toString(), "UTF-8")
            val actions = URLEncoder.encode("[\"skip\"]", "UTF-8")
            val url = "https://sponsor.ajay.app/api/skipSegments/$hash?categories=$catsJson&actionTypes=$actions"
            val req = Request.Builder().url(url).header("User-Agent", Net.UA_WEB).build()
            val body: String? = Net.client.newCall(req).execute().use { r ->
                if (r.code == 404) null
                else if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                else r.body?.string()
            }
            if (body == null) { log("SponsorBlock: no segments for this video"); return emptyList() }
            val out = ArrayList<Seg>()
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val v = arr.getJSONObject(i)
                if (v.optString("videoID") != id) continue
                val segs = v.optJSONArray("segments") ?: continue
                for (j in 0 until segs.length()) {
                    val s = segs.getJSONObject(j)
                    val t = s.optJSONArray("segment") ?: continue
                    if (t.length() < 2) continue
                    out.add(Seg(t.getDouble(0), t.getDouble(1), s.optString("category", "sponsor")))
                }
            }
            val sorted = out.sortedBy { it.start }
            log("SponsorBlock: ${sorted.size} segment(s) found")
            return sorted
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            log("SponsorBlock unavailable (${ex.message}) - continuing without")
            return emptyList()
        }
    }

    /**
     * Removes the SponsorBlock segments (plus the start/skip-last trim) in ONE stream-copy pass.
     * Stream copy can only cut on keyframes, so a cut may be off by a second or two.
     * Returns null when there is nothing to cut or it failed (caller then does the normal trim).
     */
    private fun cutPass(
        src: File, work: File, o: DlOptions, info: StreamInfo, sb: List<Seg>,
        audioCount: Int, hasSub: Boolean, cover: Cover?, notify: (String, Int) -> Unit
    ): File? {
        if (sb.isEmpty()) return null
        val dur = info.duration.toDouble()
        if (dur <= 0) return null

        val rem = ArrayList<Seg>()
        sb.forEach { rem.add(Seg(it.start.coerceIn(0.0, dur), it.end.coerceIn(0.0, dur), it.category)) }
        val trimStart = parseTime(o.startStr)
        if (trimStart > 0) rem.add(Seg(0.0, trimStart.coerceAtMost(dur), "trim"))
        if (o.skipSec > 0) rem.add(Seg(max(0.0, dur - o.skipSec), dur, "trim"))

        val merged = ArrayList<Seg>()
        for (s in rem.filter { it.end > it.start }.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && s.start <= last.end) {
                if (s.end > last.end) merged[merged.size - 1] = Seg(last.start, s.end, last.category)
            } else merged.add(s)
        }
        if (merged.isEmpty()) return null

        val keep = ArrayList<DoubleArray>()
        var pos = 0.0
        for (r in merged) {
            if (r.start - pos >= 0.3) keep.add(doubleArrayOf(pos, r.start))
            pos = max(pos, r.end)
        }
        if (dur - pos >= 0.3) keep.add(doubleArrayOf(pos, dur))
        if (keep.isEmpty()) { log("Nothing would be left after cutting - skipping cuts"); return null }

        log("Cutting out ${merged.size} part(s), ${fmtTime(merged.sumOf { it.end - it.start })} in total")
        DownloadState.status = "Cutting…"; DownloadState.progress = -1; notify("Cutting…", -1)

        val list = File(work, "cuts.txt")
        list.writeText(buildString {
            append("ffconcat version 1.0\n")
            for (k in keep) append("file '${src.path}'\ninpoint ${secs(k[0])}\noutpoint ${secs(k[1])}\n")
        })

        // chapters moved onto the new (shorter) timeline
        fun mapT(t: Double): Double {
            var cum = 0.0
            for (k in keep) {
                if (t < k[0]) return cum
                if (t <= k[1]) return cum + (t - k[0])
                cum += k[1] - k[0]
            }
            return cum
        }
        val segs = info.streamSegments
        val chapFile: File? = if (o.chapters && segs.isNotEmpty()) {
            val out = StringBuilder(";FFMETADATA1\n")
            for ((i, s) in segs.withIndex()) {
                val cs = s.startTimeSeconds.toDouble()
                val ce = if (i + 1 < segs.size) segs[i + 1].startTimeSeconds.toDouble() else dur
                val ns = (mapT(cs) * 1000).toLong()
                val ne = (mapT(ce) * 1000).toLong()
                if (ne > ns) out.append("[CHAPTER]\nTIMEBASE=1/1000\nSTART=$ns\nEND=$ne\ntitle=${escMeta(s.title)}\n")
            }
            File(work, "chapters2.txt").also { it.writeText(out.toString()) }
        } else null

        val outFile = File(work, "cut.mkv")
        fun attempt(extras: Boolean): Boolean {
            outFile.delete()
            val c = mutableListOf(
                "-y", "-hide_banner", "-loglevel", "error",
                "-f", "concat", "-safe", "0", "-i", list.path,
                "-i", src.path
            )
            var idx = 2
            var chapIdx = -1
            if (extras && chapFile != null) { c += listOf("-f", "ffmetadata", "-i", chapFile.path); chapIdx = idx++ }
            if (extras && cover != null) c += listOf("-attach", cover.file.path)
            c += listOf("-map", "0:v:0", "-map", "0:a?")
            if (extras && hasSub) c += listOf("-map", "0:s?")
            c += listOf("-map_metadata", "1")
            for (j in 0 until audioCount) c += listOf("-map_metadata:s:a:$j", "1:s:a:$j")
            if (extras && hasSub) c += listOf("-map_metadata:s:s:0", "1:s:s:0")
            c += listOf("-map_chapters", if (chapIdx >= 0) "$chapIdx" else "-1")
            c += listOf("-c", "copy")
            if (extras && cover != null) {
                c += listOf("-metadata:s:t:0", "mimetype=${cover.mime}", "-metadata:s:t:0", "filename=cover.${cover.ext}")
            }
            c += outFile.path
            return ffmpeg(c)
        }
        var ok = attempt(true)
        if (!ok) { log("Retrying cut without extras…"); ok = attempt(false) }
        if (!ok) { log("Cutting failed - saving without the SponsorBlock cuts"); return null }
        return outFile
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
        // main (original) audio first, then the wanted extra languages (bn / en) if the video has them
        val main = tracks.firstOrNull { it.original } ?: tracks.maxByOrNull { kbps(it.stream) }
        val out = ArrayList<AudioStream>()
        if (main != null) out.add(main.stream)
        for (t in tracks) {
            if (t !== main && t.lang.isNotEmpty() && t.lang in o.langs) out.add(t.stream)
        }
        return out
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
