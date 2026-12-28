package com.ytgrab.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import kotlin.math.max

/** ScrollView that never grows taller than maxPx (so the area above the sheet stays tappable). */
private class MaxHeightScroll(ctx: Context, private val maxPx: Int) : ScrollView(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxPx, View.MeasureSpec.AT_MOST))
    }
}

/** Minimal wrapping row layout for the option chips. */
private class Flow(ctx: Context, private val gap: Int) : ViewGroup(ctx) {
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val maxW = View.MeasureSpec.getSize(wSpec)
        var x = 0
        var y = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            c.measure(
                View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
            x += c.measuredWidth + gap
            rowH = max(rowH, c.measuredHeight)
        }
        setMeasuredDimension(maxW, y + rowH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l
        var x = 0
        var y = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
            c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
            x += c.measuredWidth + gap
            rowH = max(rowH, c.measuredHeight)
        }
    }
}

/**
 * Share target: a bottom sheet that opens on top of YouTube (video keeps playing behind it),
 * like Seal / YTDLnis. Pick options, tap Download, the sheet closes and the download runs in the background.
 */
class ShareActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fetchJob: Job? = null

    private var current: Preview? = null
    private var audioMode = false
    private var qualityOpts: List<QOpt> = emptyList()
    private var audioOpts: List<AOpt> = emptyList()
    private var tracks: List<AudioTrack> = emptyList()
    private var trackChecked = BooleanArray(0)
    private var entryChecked = BooleanArray(0)
    private var wantBn = true
    private var wantEn = true
    private var cutStart = ""
    private var cutSkip = ""
    private var pendingStart = false
    private var lastDefaultDir = ""
    private var sbMode = "off"
    private val sbCats = linkedSetOf("sponsor", "selfpromo", "interaction")

    private lateinit var thumbView: ImageView
    private lateinit var statusText: TextView
    private lateinit var subText: TextView
    private lateinit var downloadBtn: Button
    private lateinit var tabAudio: TextView
    private lateinit var tabVideo: TextView
    private lateinit var titleInput: EditText
    private lateinit var authorInput: EditText
    private lateinit var containerSpinner: Spinner
    private lateinit var qualityLabel: TextView
    private lateinit var qualitySpinner: Spinner
    private lateinit var dirInput: EditText
    private lateinit var chipThumb: TextView
    private lateinit var chipMeta: TextView
    private lateinit var chipChapters: TextView
    private lateinit var chipSubs: TextView
    private lateinit var chipAudio: TextView
    private lateinit var chipCut: TextView
    private lateinit var chipCookies: TextView
    private lateinit var chipSponsor: TextView
    private lateinit var chipVideos: TextView
    private lateinit var urlInput: EditText

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(MATCH_PARENT, WRAP_CONTENT)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.45f)
        setFinishOnTouchOutside(true)

        buildUi()
        setMode(false)
        Perms.askNotifications(this)

        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        val url = text?.let { Regex("https?://\\S+").find(it)?.value ?: it.trim() }
        if (!url.isNullOrEmpty()) {
            urlInput.setText(url)
            fetch()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI helpers

    private fun bg(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun chipBase(label: String) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 14f
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private fun setChip(tv: TextView, on: Boolean) {
        tv.tag = on
        tv.background = bg(if (on) 0xFF2F5BB7.toInt() else 0xFF3A3C45.toInt(), 10)
    }

    private fun isOn(tv: TextView) = tv.tag == true

    private fun toggleChip(label: String, on: Boolean): TextView {
        val c = chipBase(label)
        setChip(c, on)
        c.setOnClickListener { v -> setChip(c, !isOn(c)) }
        return c
    }

    private fun actionChip(label: String, onClick: () -> Unit): TextView {
        val c = chipBase(label)
        setChip(c, false)
        c.setOnClickListener { onClick() }
        return c
    }

    private fun field(hint: String) = EditText(this).apply {
        this.hint = hint
        setHintTextColor(0xFF8A8D98.toInt())
        setTextColor(Color.WHITE)
        setSingleLine(true)
        background = bg(0xFF3A3C45.toInt(), 8)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    private fun smallLabel(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xFFB0B3BD.toInt())
    }

    private fun setSpinner(sp: Spinner, labels: List<String>) {
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        sp.adapter = ad
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val pad = dp(16)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.88).toInt()
        val sheet = MaxHeightScroll(this, maxH).apply {
            background = GradientDrawable().apply {
                setColor(0xFF23242B.toInt())
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            addView(content)
        }
        fun add(v: View, top: Int = 0) {
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            lp.topMargin = dp(top)
            content.addView(v, lp)
        }

        // --- header: thumbnail, status, download button
        thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = bg(0xFF3A3C45.toInt(), 8)
        }
        statusText = TextView(this).apply {
            text = "Waiting for a link"
            textSize = 16f
            setTextColor(Color.WHITE)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        subText = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFB0B3BD.toInt())
        }
        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusText)
            addView(subText)
            setOnClickListener {
                if (fetchJob?.isActive == true) { fetchJob?.cancel(); finish() }
            }
        }
        downloadBtn = Button(this).apply {
            text = "Download"
            isEnabled = false
            setOnClickListener { startDownload() }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val tl = LinearLayout.LayoutParams(dp(96), dp(54))
            tl.rightMargin = dp(12)
            addView(thumbView, tl)
            addView(statusCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(downloadBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        add(header)

        // --- tabs
        tabAudio = TextView(this).apply {
            text = "Audio"; textSize = 16f
            setPadding(dp(8), dp(8), dp(20), dp(8))
            setOnClickListener { setMode(true) }
        }
        tabVideo = TextView(this).apply {
            text = "Video"; textSize = 16f
            setPadding(dp(8), dp(8), dp(20), dp(8))
            setOnClickListener { setMode(false) }
        }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tabAudio)
            addView(tabVideo)
        }
        add(tabs, 8)

        // --- title / author / container
        titleInput = field("Title")
        authorInput = field("Author")
        containerSpinner = Spinner(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val al = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            al.rightMargin = dp(8)
            addView(authorInput, al)
            addView(containerSpinner, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        add(titleInput, 8)
        add(row, 8)

        // --- quality
        qualityLabel = smallLabel("Video quality")
        qualitySpinner = Spinner(this)
        add(qualityLabel, 12)
        add(qualitySpinner)

        // --- save dir
        dirInput = field("Save dir").apply { setSingleLine(false) }
        add(smallLabel("Save dir"), 12)
        add(dirInput)

        // --- chips
        chipThumb = toggleChip("Thumbnail", true)
        chipMeta = toggleChip("Metadata", true)
        chipChapters = toggleChip("Chapters", true)
        chipSubs = toggleChip("Subtitles", true)
        chipAudio = actionChip("Audio") { pickAudioTracks() }
        chipCut = actionChip("Cut") { pickCut() }
        chipCookies = toggleChip("Cookies", false)
        chipSponsor = actionChip("SponsorBlock") { pickSponsorBlock() }
        chipVideos = actionChip("Videos") { pickPlaylistVideos() }
        val flow = Flow(this, dp(8))
        for (c in listOf(chipThumb, chipMeta, chipChapters, chipSubs, chipAudio, chipCut, chipSponsor, chipCookies, chipVideos)) flow.addView(c)
        add(flow, 14)

        // --- link
        urlInput = field("YouTube link").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> fetch(); true }
        }
        add(urlInput, 16)

        setContentView(sheet)
    }

    private fun setMode(audio: Boolean) {
        audioMode = audio
        fun style(tv: TextView, on: Boolean) {
            tv.setTextColor(if (on) 0xFFA8C0FF.toInt() else 0xFF8A8D98.toInt())
            tv.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            tv.paintFlags = if (on) tv.paintFlags or Paint.UNDERLINE_TEXT_FLAG else tv.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
        }
        style(tabAudio, audio)
        style(tabVideo, !audio)
        rebuildOptions()
        syncDir()
    }

    private fun rebuildOptions() {
        val p = current
        val info = p?.info
        setSpinner(containerSpinner, listOf("Default (MKV)", "MP4"))
        containerSpinner.visibility = if (audioMode) View.GONE else View.VISIBLE
        if (audioMode) {
            qualityLabel.text = "Audio quality (always Opus)"
            audioOpts = if (info != null) Engine.audioOptions(info) else if (p != null) listOf(AOpt("Best Opus (auto)", null)) else emptyList()
            setSpinner(qualitySpinner, audioOpts.map { it.label })
        } else {
            qualityLabel.text = "Video quality"
            qualityOpts = if (p == null) emptyList() else if (info != null) Engine.videoOptions(info) else Engine.presetOptions()
            setSpinner(qualitySpinner, qualityOpts.map { it.label })
        }
        chipSubs.visibility = if (audioMode) View.GONE else View.VISIBLE
        chipChapters.visibility = if (audioMode) View.GONE else View.VISIBLE
        chipSponsor.visibility = if (audioMode) View.GONE else View.VISIBLE
        chipAudio.visibility = if (audioMode || p == null) View.GONE else View.VISIBLE
        chipVideos.visibility = if (p != null && p.info == null) View.VISIBLE else View.GONE
        updateChips()
    }

    private fun updateChips() {
        val p = current
        if (p?.info != null) {
            chipAudio.text = "Audio (${trackChecked.count { it }}/${tracks.size})"
        } else {
            val l = listOfNotNull(if (wantBn) "bn" else null, if (wantEn) "en" else null)
            chipAudio.text = "Audio (" + (if (l.isEmpty()) "auto" else l.joinToString("+")) + ")"
        }
        val cutOn = cutStart.isNotBlank() || cutSkip.isNotBlank()
        setChip(chipCut, cutOn)
        chipCut.text = if (cutOn) "Cut ✓" else "Cut"
        chipVideos.text = "Videos (${entryChecked.count { it }}/${entryChecked.size})"
        setChip(chipSponsor, sbMode != "off")
        chipSponsor.text = when (sbMode) { "remove" -> "SponsorBlock: remove"; "mark" -> "SponsorBlock: mark"; else -> "SponsorBlock" }
    }

    // ------------------------------------------------------------------ dialogs

    private fun pickAudioTracks() {
        val p = current ?: return
        if (p.info != null) {
            if (tracks.isEmpty()) { toast("This video has no separate audio tracks"); return }
            val labels = tracks.map { it.label }.toTypedArray()
            val checked = trackChecked.copyOf()
            AlertDialog.Builder(this)
                .setTitle("Audio tracks")
                .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
                .setPositiveButton("OK") { _, _ -> trackChecked = checked; updateChips() }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            val checked = booleanArrayOf(wantBn, wantEn)
            AlertDialog.Builder(this)
                .setTitle("Extra audio languages (main audio is always kept)")
                .setMultiChoiceItems(arrayOf("Bengali (bn)", "English (en)"), checked) { _, i, on -> checked[i] = on }
                .setPositiveButton("OK") { _, _ -> wantBn = checked[0]; wantEn = checked[1]; updateChips() }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun pickCut() {
        val s = EditText(this).apply {
            hint = "Start time (e.g. 1:23)"
            setText(cutStart)
            setSingleLine(true)
        }
        val k = EditText(this).apply {
            hint = "Skip last (seconds or M:SS)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(cutSkip)
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(s)
            addView(k)
        }
        AlertDialog.Builder(this)
            .setTitle("Cut")
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                cutStart = s.text.toString().trim()
                cutSkip = k.text.toString().trim()
                updateChips()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickSponsorBlock() {
        val cats = linkedMapOf(
            "sponsor" to "Sponsor",
            "selfpromo" to "Self promotion",
            "interaction" to "Interaction reminder (like, subscribe)",
            "intro" to "Intro",
            "outro" to "Outro / end cards",
            "preview" to "Preview / recap",
            "music_offtopic" to "Non-music section",
            "filler" to "Filler / tangent"
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val rbOff = RadioButton(this).apply { text = "Off"; id = View.generateViewId() }
        val rbRemove = RadioButton(this).apply { text = "Remove from the video"; id = View.generateViewId() }
        val rbMark = RadioButton(this).apply { text = "Only mark as chapters"; id = View.generateViewId() }
        val group = RadioGroup(this)
        group.addView(rbOff)
        group.addView(rbRemove)
        group.addView(rbMark)
        when (sbMode) {
            "remove" -> rbRemove.isChecked = true
            "mark" -> rbMark.isChecked = true
            else -> rbOff.isChecked = true
        }
        box.addView(group)
        val checks = ArrayList<Pair<String, CheckBox>>()
        for ((key, label) in cats) {
            val cb = CheckBox(this).apply { text = label; isChecked = key in sbCats }
            box.addView(cb)
            checks.add(key to cb)
        }
        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle("SponsorBlock")
            .setView(scroll)
            .setPositiveButton("OK") { _, _ ->
                sbMode = if (rbRemove.isChecked) "remove" else if (rbMark.isChecked) "mark" else "off"
                sbCats.clear()
                checks.filter { it.second.isChecked }.forEach { sbCats.add(it.first) }
                updateChips()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickPlaylistVideos() {
        val p = current ?: return
        val labels = p.entries.mapIndexed { i, e -> "%02d  %s".format(i + 1, e.name) }.toTypedArray()
        val checked = entryChecked.copyOf()
        AlertDialog.Builder(this)
            .setTitle("Videos")
            .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("OK") { _, _ -> entryChecked = checked; updateChips() }
            .setNeutralButton("All / none") { _, _ ->
                val all = checked.any { !it }
                entryChecked = BooleanArray(checked.size) { all }
                updateChips()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ default folder

    /** Video -> YouTube/Video/..., Audio -> YouTube/Music/ (same folders as your scripts). */
    private fun defaultDir(p: Preview?): String {
        val sub = when {
            p == null -> ""
            p.info != null -> if (audioMode) "" else "YouTube"
            else -> Engine.sanitizeFolder(p.playlistTitle ?: "Playlist")
        }
        return (if (audioMode) Engine.MUSIC_DIR else Engine.BASE_DIR) + sub
    }

    /** Follows the tab/video unless you typed your own folder. */
    private fun syncDir() {
        val cur = dirInput.text.toString().trim()
        if (cur.isEmpty() || cur == lastDefaultDir) {
            val d = defaultDir(current)
            dirInput.setText(d)
            lastDefaultDir = d
        }
    }

    // ------------------------------------------------------------------ fetching

    private fun fetch() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) { toast("Paste a YouTube link"); return }
        val url = Regex("https?://\\S+").find(raw)?.value ?: raw

        fetchJob?.cancel()
        current = null
        pendingStart = false
        downloadBtn.isEnabled = true
        statusText.text = "Fetching data…"
        subText.text = "Press here to cancel"
        rebuildOptions()
        val useCookies = isOn(chipCookies)

        fetchJob = scope.launch {
            try {
                val p = withContext(Dispatchers.IO) { Engine.fetch(url, useCookies) }
                applyPreview(p)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pendingStart = false
                downloadBtn.isEnabled = true
                statusText.text = "Failed to fetch"
                subText.text = e.message ?: e.javaClass.simpleName
            }
        }
    }

    private fun applyPreview(p: Preview) {
        current = p
        val info = p.info
        if (info != null) {
            statusText.text = info.name
            val by = info.uploaderName
            subText.text = (if (by.isNullOrBlank()) "" else "$by · ") + Engine.fmtDuration(info.duration)
            titleInput.setText(info.name)
            authorInput.setText(info.uploaderName ?: "")
            titleInput.visibility = View.VISIBLE
            authorInput.visibility = View.VISIBLE
            tracks = Engine.audioTracks(info)
            val main = (tracks.firstOrNull { it.original } ?: tracks.firstOrNull())?.lang
            val sel = LinkedHashSet<String>()
            if (main != null) sel.add(main)
            tracks.filter { it.lang == "bn" || it.lang == "en" }.forEach { sel.add(it.lang) }
            trackChecked = BooleanArray(tracks.size) { tracks[it].lang in sel }
            entryChecked = BooleanArray(0)
            loadThumb(info.thumbnails.maxByOrNull { it.height }?.url)
        } else {
            statusText.text = p.playlistTitle ?: "Playlist"
            subText.text = "Playlist · ${p.entries.size} videos"
            titleInput.visibility = View.GONE
            authorInput.visibility = View.GONE
            tracks = emptyList()
            trackChecked = BooleanArray(0)
            entryChecked = BooleanArray(p.entries.size) { true }
            loadThumb(p.entries.firstOrNull()?.thumbnails?.maxByOrNull { it.height }?.url)
        }
        downloadBtn.isEnabled = true
        rebuildOptions()
        syncDir()
        if (pendingStart) { pendingStart = false; startDownload() }
    }

    private fun loadThumb(url: String?) {
        thumbView.setImageDrawable(null)
        if (url == null) return
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    Net.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        r.body?.bytes()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    }
                } catch (e: Exception) { null }
            }
            if (bmp != null) thumbView.setImageBitmap(bmp)
        }
    }

    // ------------------------------------------------------------------ download

    private fun startDownload() {
        val p = current
        if (p == null) {
            if (fetchJob?.isActive == true) {
                pendingStart = true
                downloadBtn.isEnabled = false
                subText.text = "Will start as soon as the info is ready…"
            } else toast("Paste a link first")
            return
        }
        if (DownloadState.running) { toast("A download is already running"); return }
        if (!Perms.hasStorage(this)) { toast("Grant storage access, then tap Download again"); Perms.requestStorage(this); return }

        val info = p.info
        val langs = LinkedHashSet<String>()
        if (info != null) {
            tracks.forEachIndexed { i, t -> if (trackChecked[i]) langs.add(t.lang) }
        } else {
            if (wantBn) langs.add("bn")
            if (wantEn) langs.add("en")
        }

        var video: QOpt? = null
        var maxH = 1080
        var audios: List<org.schabi.newpipe.extractor.stream.AudioStream>? = null
        val spPos = qualitySpinner.selectedItemPosition

        if (!audioMode) {
            if (qualityOpts.isEmpty()) { toast("No video formats"); return }
            val q = qualityOpts[spPos.coerceIn(0, qualityOpts.size - 1)]
            video = q
            maxH = q.maxHeight
            if (info != null && tracks.isNotEmpty()) {
                val chosen = tracks.filterIndexed { i, _ -> trackChecked[i] }.map { it.stream }
                if (chosen.isEmpty()) { toast("Select at least one audio track"); return }
                audios = chosen
            }
        } else if (info != null && audioOpts.isNotEmpty()) {
            val a = audioOpts[spPos.coerceIn(0, audioOpts.size - 1)].stream
            if (a != null) audios = listOf(a)
        }

        val cPos = containerSpinner.selectedItemPosition
        val container = if (audioMode) "default" else listOf("default", "mp4").getOrElse(cPos) { "default" }

        val opts = DlOptions(
            audioOnly = audioMode,
            maxHeight = maxH,
            video = video?.stream,
            audios = audios,
            langs = if (audioMode) emptySet() else langs,
            subs = isOn(chipSubs) && !audioMode,
            chapters = isOn(chipChapters),
            cover = isOn(chipThumb),
            metadata = isOn(chipMeta),
            container = container,
            titleOverride = if (info != null) titleInput.text.toString().trim().ifEmpty { null } else null,
            artistOverride = if (info != null) authorInput.text.toString().trim().ifEmpty { null } else null,
            startStr = cutStart,
            skipSec = Engine.parseTime(cutSkip).toInt(),
            sbMode = if (audioMode) "off" else sbMode,
            sbCategories = sbCats.toList()
        )

        val outDir = dirInput.text.toString().trim().ifEmpty { defaultDir(p) }

        val job: DlJob
        if (info != null) {
            job = DlJob(listOf(JobItem(p.url, info, 0)), outDir, opts, isOn(chipCookies))
        } else {
            val items = ArrayList<JobItem>()
            for ((i, e) in p.entries.withIndex()) if (entryChecked[i]) items += JobItem(e.url, null, i + 1)
            if (items.isEmpty()) { toast("Select at least one video"); return }
            job = DlJob(items, outDir, opts, isOn(chipCookies))
        }

        DownloadState.clear()
        DownloadState.status = "Starting…"
        DownloadState.progress = -1
        DownloadState.running = true
        Pending.job = job
        startForegroundService(Intent(this, DownloadService::class.java))
        toast("Download started - see the notification")
        finish()
    }
}
