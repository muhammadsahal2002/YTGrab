package com.ytgrab.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream

/** Result of "Fetch": either one video (info != null) or a playlist (entries). */
class Preview(
    val url: String,
    val info: StreamInfo?,
    val playlistTitle: String?,
    val entries: List<StreamInfoItem>
)

/** One row in the video-quality spinner. stream == null means "auto, up to maxHeight". */
class QOpt(val label: String, val stream: VideoStream?, val maxHeight: Int)

/** One row in the audio-quality spinner (audio-only mode). stream == null means "best". */
class AOpt(val label: String, val stream: AudioStream?)

/** One audio language/track of a video. */
class AudioTrack(val lang: String, val label: String, val stream: AudioStream, val original: Boolean)

class DlOptions(
    val audioOnly: Boolean,
    val maxHeight: Int,              // cap used when no exact video stream was chosen
    val video: VideoStream?,         // exact choice (single video only)
    val audios: List<AudioStream>?,  // exact choice (single video only)
    val langs: Set<String>,          // wanted audio languages for playlists / auto mode
    val subs: Boolean,
    val chapters: Boolean,
    val cover: Boolean,
    val metadata: Boolean,           // write title / artist tags
    val container: String,           // "default", "mp4" (video) | "default", "m4a", "opus" (audio)
    val titleOverride: String?,      // single video only
    val artistOverride: String?,     // single video only
    val startStr: String,
    val skipSec: Int,
    val sbMode: String,              // "off", "remove", "mark"
    val sbCategories: List<String>
)

/** number > 0 => file name gets a "01 - " prefix (playlist position). */
class JobItem(val url: String, val info: StreamInfo?, val number: Int)

class DlJob(
    val items: List<JobItem>,
    val outDir: String,              // absolute folder path
    val opts: DlOptions,
    val useCookies: Boolean
)

/** Hand-over between UI and download service (same process). */
object Pending {
    @Volatile var job: DlJob? = null
}

object Perms {
    fun hasStorage(a: Activity): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else a.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    fun requestStorage(a: Activity) {
        if (Build.VERSION.SDK_INT >= 30) {
            a.startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${a.packageName}"))
            )
        } else a.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
    }

    fun askNotifications(a: Activity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }
}
