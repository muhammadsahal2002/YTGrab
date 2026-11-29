package com.ytgrab.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var urlInput: EditText
    private lateinit var startInput: EditText
    private lateinit var skipInput: EditText
    private lateinit var cookieCheck: CheckBox
    private lateinit var goBtn: Button
    private lateinit var cancelBtn: Button
    private lateinit var permBtn: Button
    private lateinit var statusView: TextView
    private lateinit var bar: ProgressBar
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView

    private val handler = Handler(Looper.getMainLooper())
    private var lastLogLen = -1
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 400) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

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

    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND && i.type?.startsWith("text/") == true) {
            val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
            urlInput.setText(Regex("https?://\\S+").find(text)?.value ?: text.trim())
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        fun field(hint: String, type: Int) = EditText(this).apply {
            this.hint = hint
            inputType = type
            setSingleLine(true)
        }
        fun add(v: View) = root.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        urlInput = field("YouTube URL (video or playlist)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        startInput = field("Start time (e.g. 1:23 or empty)", InputType.TYPE_CLASS_TEXT)
        skipInput = field("Skip last X seconds (or empty)", InputType.TYPE_CLASS_NUMBER)
        cookieCheck = CheckBox(this).apply { text = "Use cookies.txt (YouTube/Cookies/cookies.txt)"; isChecked = true }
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
        scroll = ScrollView(this).apply { addView(logView) }

        add(urlInput); add(startInput); add(skipInput); add(cookieCheck)
        add(permBtn); add(row); add(bar); add(statusView)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun startDownload() {
        val url = urlInput.text.toString().trim()
        if (url.isEmpty()) { toast("No URL provided"); return }
        if (!hasStorage()) { toast("Grant storage access first"); requestStorage(); return }
        DownloadState.clear()
        DownloadState.status = "Starting…"
        DownloadState.progress = -1
        DownloadState.running = true
        startForegroundService(
            Intent(this, DownloadService::class.java)
                .putExtra("url", url)
                .putExtra("start", startInput.text.toString().trim())
                .putExtra("skip", skipInput.text.toString().trim())
                .putExtra("cookies", cookieCheck.isChecked)
        )
    }

    private fun refresh() {
        val running = DownloadState.running
        goBtn.isEnabled = !running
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
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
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
