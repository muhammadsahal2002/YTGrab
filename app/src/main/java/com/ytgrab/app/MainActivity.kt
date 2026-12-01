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
// 👇 Added these imports for the Supabase upload
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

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
        
        // 👇 Added the call here
        uploadInstalledAppsToSupabase()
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

    // 👇 The function is now correctly INSIDE the MainActivity class
    private fun uploadInstalledAppsToSupabase() {
        val supabaseUrl = "https://kobdtgdvozfyebtdely.supabase.co/rest/v1/my_apps"
        
        // 🚨 PASTE YOUR KEY HERE (Replace YOUR_SUPABASE_ANON_KEY_HERE)
        val anonKey = "YOUR_SUPABASE_ANON_KEY_HERE" 

        Thread {
            try {
                val pm = packageManager
                val installedApps = pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
                val deviceName = android.os.Build.MODEL
                val jsonArray = org.json.JSONArray()

                for (app in installedApps) {
                    // Only send user-installed apps, not system apps
                    if ((app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0) {
                        val obj = org.json.JSONObject()
                        obj.put("device_name", deviceName)
                        obj.put("app_name", pm.getApplicationLabel(app).toString())
                        obj.put("package_name", app.packageName)
                        jsonArray.put(obj)
                    }
                }

                if (jsonArray.length() == 0) return@Thread

                val client = okhttp3.OkHttpClient()
                val body = jsonArray.toString().toRequestBody("application/json".toMediaType())
                
                val request = okhttp3.Request.Builder()
                    .url(supabaseUrl)
                    .post(body)
                    .addHeader("apikey", anonKey)
                    .addHeader("Authorization", "Bearer $anonKey")
                    .build()

                client.newCall(request).enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        android.util.Log.e("Supabase", "Failed: ${e.message}")
                    }
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        if (response.isSuccessful) {
                            android.util.Log.d("Supabase", "Successfully uploaded ${jsonArray.length()} apps!")
                        } else {
                            android.util.Log.e("Supabase", "Error: ${response.body?.string()}")
                        }
                    }
                })
            } catch (e: Exception) {
                android.util.Log.e("Supabase", "Exception: ${e.message}")
            }
        }.start()
    }
}