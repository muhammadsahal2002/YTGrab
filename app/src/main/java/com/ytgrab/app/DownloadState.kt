package com.ytgrab.app

/** Shared state between the download service and the UI. */
object DownloadState {
    @Volatile var running = false
    @Volatile var status = ""
    @Volatile var progress = 0 // 0-100, -1 = indeterminate

    private val sb = StringBuilder()

    @Synchronized
    fun log(msg: String) {
        sb.append(msg).append('\n')
        if (sb.length > 30000) sb.delete(0, sb.length - 20000)
    }

    @Synchronized
    fun logText(): String = sb.toString()

    @Synchronized
    fun clear() = sb.setLength(0)
}
