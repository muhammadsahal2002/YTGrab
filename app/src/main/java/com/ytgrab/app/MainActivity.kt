package com.ytgrab.app

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/** Home screen: open the options sheet for a pasted link, see progress and the log. */
class MainActivity : Activity() {

    private lateinit var urlInput: EditText
    private lateinit var permBtn: Button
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        Perms.askNotifications(this)
    }

    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(ticker) }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        fun add(v: View, top: Int = 0) {
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            lp.topMargin = dp(top)
            root.addView(v, lp)
        }

        val title = TextView(this).apply {
            text = "YTGrab"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        }
        val hint = TextView(this).apply {
            text = "Tip: share a YouTube link and pick YTGrab - the options sheet opens on top of YouTube."
        }
        urlInput = EditText(this).apply {
            this.hint = "Paste a YouTube link"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val openBtn = Button(this).apply {
            text = "Open options"
            setOnClickListener {
                val u = urlInput.text.toString().trim()
                startActivity(Intent(this@MainActivity, ShareActivity::class.java).putExtra(Intent.EXTRA_TEXT, u))
            }
        }
        permBtn = Button(this).apply { text = "Grant storage access"; setOnClickListener { Perms.requestStorage(this@MainActivity) } }
        cancelBtn = Button(this).apply {
            text = "Cancel download"
            setOnClickListener {
                startService(Intent(this@MainActivity, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL))
            }
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        statusView = TextView(this)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }

        add(title)
        add(hint, 4)
        add(urlInput, 12)
        add(openBtn)
        add(permBtn, 8)
        add(cancelBtn)
        add(bar, 8)
        add(statusView)
        add(logView, 8)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun refresh() {
        val running = DownloadState.running
        cancelBtn.isEnabled = running
        permBtn.visibility = if (Perms.hasStorage(this)) View.GONE else View.VISIBLE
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
}
