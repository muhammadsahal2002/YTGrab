package com.ytgrab.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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

class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fetchJob: Job? = null

    private var current: Preview? = null
    private var qualityOpts: List<QOpt> = emptyList()
    private var audioOpts: List<AOpt> = emptyList()
    private var tracks: List<AudioTrack> = emptyList()
    private val entryChecks = ArrayList<CheckBox>()

    private lateinit var urlInput: EditText
    private lateinit var fetchBtn: Button
    private lateinit var cookieCheck: CheckBox
    private lateinit var fetchStatus: TextView
    private lateinit var optionsBox: LinearLayout
    private lateinit var thumbView: ImageView
    private lateinit var titleView: TextView
    private lateinit var metaView: TextView
    private lateinit var rbVideo: RadioButton
    private lateinit var rbAudio: RadioButton
    private lateinit var qualityLabel: TextView
    private lateinit var qualitySpinner: Spinner
    private lateinit var audioLabel: TextView
    private lateinit var audioBox: LinearLayout
    private lateinit var cbSubs: CheckBox
    private lateinit var cbChapters: CheckBox
    private lateinit var cbCover: CheckBox
    private lateinit var startInput: EditText
    private lateinit var skipInput: EditText
    private lateinit var playlistBox: LinearLayout
    private lateinit var cbAll: CheckBox
    private lateinit var listBox: LinearLayout
    private lateinit var permBtn: Button
    private lateinit var goBtn: Button
    private lateinit var cancelBtn: Button
    private lateinit var bar: ProgressBar
    private lateinit var statusView: TextView
    private lateinit var logView: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var lastLogLen = -1
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 400) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handleIntent(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(ticker) }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    /** Shared link -> fill the box and fetch info straight away (Seal / YTDLnis style). */
    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND && i.type?.startsWith("text/") == true) {
            val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
            urlInput.setText(Regex("https?://\\S+").find(text)?.value ?: text.trim())
            fetch()
        }
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val scroll = ScrollView(this).apply { addView(root) }

        fun add(parent: LinearLayout, v: View, topDp: Int = 0): View {
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            lp.topMargin = dp(topDp)
            parent.addView(v, lp)
            return v
        }
        fun header(text: String) = TextView(this).apply {
            this.text = text
            setTypeface(typeface, Typeface.BOLD)
            textSize = 14f
        }
        fun mkCheck(text: String, checked: Boolean = true) = CheckBox(this).apply {
            this.text = text
            isChecked = checked
        }

        // --- link row
        urlInput = EditText(this).apply {
            hint = "YouTube URL (video or playlist)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        fetchBtn = Button(this).apply { text = "Fetch"; setOnClickListener { fetch() } }
        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(urlInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(fetchBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        cookieCheck = mkCheck("Use cookies.txt (YouTube/Cookies/cookies.txt)")
        fetchStatus = TextView(this)

        add(root, urlRow)
        add(root, cookieCheck)
        add(root, fetchStatus)

        // --- options (hidden until a link was fetched)
        optionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        add(root, optionsBox, 8)

        thumbView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(220)
        }
        titleView = TextView(this).apply {
            setTypeface(typeface, Typeface.BOLD)
            textSize = 16f
        }
        metaView = TextView(this)
        add(optionsBox, thumbView)
        add(optionsBox, titleView, 8)
        add(optionsBox, metaView)

        // mode
        rbVideo = RadioButton(this).apply { text = "Video"; id = View.generateViewId() }
        rbAudio = RadioButton(this).apply { text = "Audio only"; id = View.generateViewId() }
        val modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(rbVideo)
            addView(rbAudio)
        }
        add(optionsBox, modeGroup, 12)

        // quality
        qualityLabel = header("Video quality")
        qualitySpinner = Spinner(this)
        add(optionsBox, qualityLabel, 8)
        add(optionsBox, qualitySpinner)

        // audio tracks
        audioLabel = header("Audio tracks")
        audioBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(optionsBox, audioLabel, 8)
        add(optionsBox, audioBox)

        // extras
        cbSubs = mkCheck("Subtitles (English)")
        cbChapters = mkCheck("Chapters")
        cbCover = mkCheck("Cover image")
        add(optionsBox, header("Extras"), 8)
        add(optionsBox, cbSubs)
        add(optionsBox, cbChapters)
        add(optionsBox, cbCover)

        // trim
        startInput = EditText(this).apply {
            hint = "Start time (e.g. 1:23 or empty)"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        skipInput = EditText(this).apply {
            hint = "Skip last X seconds (or empty)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
        }
        add(optionsBox, header("Trim"), 8)
        add(optionsBox, startInput)
        add(optionsBox, skipInput)

        // playlist list
        playlistBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        cbAll = mkCheck("Select all").apply {
            setOnCheckedChangeListener { _, on -> entryChecks.forEach { it.isChecked = on } }
        }
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(playlistBox, header("Playlist videos"), 8)
        add(playlistBox, cbAll)
        add(playlistBox, listBox)
        add(optionsBox, playlistBox)

        // --- action buttons + progress (always visible)
        permBtn = Button(this).apply { text = "Grant storage access"; setOnClickListener { requestStorage() } }
        goBtn = Button(this).apply { text = "Download"; setOnClickListener { startDownload() } }
        cancelBtn = Button(this).apply {
            text = "Cancel"
            setOnClickListener {
                startService(Intent(this@MainActivity, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL))
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(goBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        statusView = TextView(this)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        add(root, permBtn, 12)
        add(root, row)
        add(root, bar)
        add(root, statusView)
        add(root, logView, 8)

        setContentView(scroll)

        // listeners last, so nothing fires while views are still being created
        rbVideo.isChecked = true
        modeGroup.setOnCheckedChangeListener { _, _ -> rebuildOptions() }
    }

    // ------------------------------------------------------------------ fetching

    private fun fetch() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) { toast("No URL provided"); return }
        val url = Regex("https?://\\S+").find(raw)?.value ?: raw

        fetchJob?.cancel()
        current = null
        optionsBox.visibility = View.GONE
        fetchBtn.isEnabled = false
        fetchStatus.text = "Fetching info…"
        val useCookies = cookieCheck.isChecked

        fetchJob = scope.launch {
            try {
                val p = withContext(Dispatchers.IO) { Engine.fetch(url, useCookies) }
                fetchStatus.text = ""
                showPreview(p)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fetchStatus.text = "Failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                fetchBtn.isEnabled = true
            }
        }
    }

    private fun showPreview(p: Preview) {
        current = p
        val info = p.info
        entryChecks.clear()
        listBox.removeAllViews()

        if (info != null) {
            titleView.text = info.name
            val by = info.uploaderName
            metaView.text = (if (by.isNullOrBlank()) "" else "$by · ") + Engine.fmtDuration(info.duration)
            loadThumb(info.thumbnails.maxByOrNull { it.height }?.url)
            tracks = Engine.audioTracks(info)
            playlistBox.visibility = View.GONE
        } else {
            titleView.text = p.playlistTitle ?: "Playlist"
            metaView.text = "Playlist · ${p.entries.size} videos"
            loadThumb(p.entries.firstOrNull()?.thumbnails?.maxByOrNull { it.height }?.url)
            tracks = emptyList()
            for ((i, e) in p.entries.withIndex()) {
                val cb = CheckBox(this).apply { text = "%02d  %s".format(i + 1, e.name); isChecked = true }
                entryChecks += cb
                listBox.addView(cb)
            }
            cbAll.setOnCheckedChangeListener(null)
            cbAll.isChecked = true
            cbAll.setOnCheckedChangeListener { _, on -> entryChecks.forEach { it.isChecked = on } }
            playlistBox.visibility = View.VISIBLE
        }
        optionsBox.visibility = View.VISIBLE
        rbVideo.isChecked = true
        rebuildOptions()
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

    // ------------------------------------------------------------------ options

    private fun setSpinner(labels: List<String>) {
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        qualitySpinner.adapter = ad
    }

    private fun rebuildOptions() {
        val p = current ?: return
        val info = p.info
        if (rbAudio.isChecked) {
            qualityLabel.text = "Audio quality"
            audioOpts = if (info != null) Engine.audioOptions(info) else listOf(AOpt("Best audio (auto)", null))
            setSpinner(audioOpts.map { it.label })
            audioLabel.visibility = View.GONE
            audioBox.visibility = View.GONE
            cbSubs.visibility = View.GONE
        } else {
            qualityLabel.text = "Video quality"
            qualityOpts = if (info != null) Engine.videoOptions(info) else Engine.presetOptions()
            setSpinner(qualityOpts.map { it.label })
            audioLabel.visibility = View.VISIBLE
            audioBox.visibility = View.VISIBLE
            cbSubs.visibility = View.VISIBLE
            buildAudioBoxes(info != null)
        }
    }

    private fun buildAudioBoxes(single: Boolean) {
        audioBox.removeAllViews()
        if (single) {
            val langs = tracks.map { it.lang }
            val selected: Set<String> =
                if ("bn" in langs && "en" in langs) setOf("bn", "en")
                else setOfNotNull((tracks.firstOrNull { it.original } ?: tracks.firstOrNull())?.lang)
            for (t in tracks) {
                val cb = CheckBox(this).apply {
                    text = t.label
                    tag = t.lang
                    isChecked = t.lang in selected
                }
                audioBox.addView(cb)
            }
            if (tracks.isEmpty()) audioBox.addView(TextView(this).apply { text = "No separate audio (video+audio stream)" })
        } else {
            // playlist: pick wanted languages; each video uses the ones it has, else its default audio
            audioBox.addView(CheckBox(this).apply { text = "Bengali (bn)"; tag = "bn"; isChecked = true })
            audioBox.addView(CheckBox(this).apply { text = "English (en)"; tag = "en"; isChecked = true })
        }
    }

    private fun selectedLangs(): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        for (i in 0 until audioBox.childCount) {
            val v = audioBox.getChildAt(i)
            if (v is CheckBox && v.isChecked) out.add(v.tag as String)
        }
        return out
    }

    // ------------------------------------------------------------------ download

    private fun startDownload() {
        val p = current
        if (p == null) { toast("Fetch a link first"); return }
        if (!hasStorage()) { toast("Grant storage access first"); requestStorage(); return }

        val audioOnly = rbAudio.isChecked
        val info = p.info
        val langs = selectedLangs()
        var video: com.ytgrab.app.QOpt? = null
        var maxH = 1080
        var audios: List<org.schabi.newpipe.extractor.stream.AudioStream>? = null

        if (!audioOnly) {
            val q = qualityOpts[qualitySpinner.selectedItemPosition.coerceIn(0, qualityOpts.size - 1)]
            video = q
            maxH = q.maxHeight
            if (info != null && tracks.isNotEmpty()) {
                val chosen = tracks.filter { it.lang in langs }.map { it.stream }
                if (chosen.isEmpty()) { toast("Select at least one audio track"); return }
                audios = chosen
            }
        } else if (info != null) {
            val a = audioOpts[qualitySpinner.selectedItemPosition.coerceIn(0, audioOpts.size - 1)].stream
            if (a != null) audios = listOf(a)
        }

        val opts = DlOptions(
            audioOnly = audioOnly,
            maxHeight = maxH,
            video = video?.stream,
            audios = audios,
            langs = if (audioOnly) emptySet() else langs,
            subs = cbSubs.isChecked && !audioOnly,
            chapters = cbChapters.isChecked,
            cover = cbCover.isChecked,
            startStr = startInput.text.toString().trim(),
            skipSec = skipInput.text.toString().trim().toIntOrNull() ?: 0
        )

        val job: DlJob
        if (info != null) {
            job = DlJob(listOf(JobItem(p.url, info, 0)), "YouTube", opts, cookieCheck.isChecked)
        } else {
            val items = ArrayList<JobItem>()
            for ((i, e) in p.entries.withIndex()) if (entryChecks[i].isChecked) items += JobItem(e.url, null, i + 1)
            if (items.isEmpty()) { toast("Select at least one video"); return }
            job = DlJob(items, Engine.sanitizeFolder(p.playlistTitle ?: "Playlist"), opts, cookieCheck.isChecked)
        }

        DownloadState.clear()
        DownloadState.status = "Starting…"
        DownloadState.progress = -1
        DownloadState.running = true
        Pending.job = job
        startForegroundService(Intent(this, DownloadService::class.java))
    }

    // ------------------------------------------------------------------ misc

    private fun refresh() {
        val running = DownloadState.running
        goBtn.isEnabled = !running && current != null
        cancelBtn.isEnabled = running
        permBtn.visibility = if (hasStorage()) View.GONE else View.VISIBLE
        statusView.text = DownloadState.status
        val p = DownloadState.progress
        bar.isIndeterminate = running && p < 0
        if (p >= 0) bar.progress = p
        val t = DownloadState.logText()
        if (t.length != lastLogLen) {
            lastLogLen = t.length
            logView.text = t
        }
    }

    private fun hasStorage(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            )
        } else requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
