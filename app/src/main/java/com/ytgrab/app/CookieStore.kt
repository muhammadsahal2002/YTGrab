package com.ytgrab.app

import java.io.File

/** Minimal Netscape cookies.txt reader (same file yt-dlp uses). */
class CookieStore private constructor(private val entries: List<Entry>) {

    private data class Entry(val domain: String, val name: String, val value: String)

    val size: Int get() = entries.size

    fun headerFor(host: String): String? {
        val h = host.lowercase()
        val parts = entries.filter { h == it.domain || h.endsWith("." + it.domain) }
            .map { "${it.name}=${it.value}" }
        return if (parts.isEmpty()) null else parts.joinToString("; ")
    }

    companion object {
        private val SAFE = Regex("^[\\x21-\\x7E]*$")

        fun load(file: File): CookieStore? {
            if (!file.isFile) return null
            val list = ArrayList<Entry>()
            try {
                file.forEachLine { raw ->
                    var line = raw.trim()
                    if (line.startsWith("#HttpOnly_")) line = line.removePrefix("#HttpOnly_")
                    else if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    val f = line.split('\t')
                    if (f.size < 7) return@forEachLine
                    val value = f[6].trim()
                    if (!SAFE.matches(value)) return@forEachLine
                    list += Entry(f[0].trim().trimStart('.').lowercase(), f[5].trim(), value)
                }
            } catch (e: Exception) {
                return null
            }
            return if (list.isEmpty()) null else CookieStore(list)
        }
    }
}
