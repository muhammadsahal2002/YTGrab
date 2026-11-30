package com.ytgrab.app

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
    val startStr: String,
    val skipSec: Int
)

/** number > 0 => file name gets a "01 - " prefix (playlist position). */
class JobItem(val url: String, val info: StreamInfo?, val number: Int)

class DlJob(
    val items: List<JobItem>,
    val folder: String,
    val opts: DlOptions,
    val useCookies: Boolean
)

/** Hand-over between UI and download service (same process). */
object Pending {
    @Volatile var job: DlJob? = null
}
