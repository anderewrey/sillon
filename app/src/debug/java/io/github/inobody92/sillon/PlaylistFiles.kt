package io.github.inobody92.sillon

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** The playlist files that sit next to the songs. Audio Station does not list them, File Station does. */
object PlaylistFiles {
    const val PATTERN = "*.m3u,*.m3u8,*.pls"

    // A playlist of ten thousand songs is about 1 MB.
    private const val LARGEST = 16L * 1024 * 1024

    fun mimeOf(name: String) = if (name.endsWith(".pls", ignoreCase = true)) "audio/x-scpls" else "audio/x-mpegurl"

    fun isOne(item: NasItem) = item.mime == "audio/x-scpls" || item.mime == "audio/x-mpegurl"

    /**
     * The bytes of a file, as they are on the NAS. [url] is told if the first try failed: the session may have ended,
     * which DSM may say with a JSON error in place of the file.
     */
    fun read(http: OkHttpClient, url: (failed: Boolean) -> String): ByteArray = try {
        ask(http, url(false))
    } catch (e: IOException) {
        ask(http, url(true))
    }

    private fun ask(http: OkHttpClient, url: String): ByteArray =
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            // The code only: the URL carries the session.
            if (response.code != 200) throw IOException("HTTP ${response.code}")
            val body = response.body!!
            if (body.contentLength() > LARGEST) throw IOException("too large for a playlist")
            if (!body.source().request(LARGEST + 1)) body.source().buffer.readByteArray() else throw IOException("too large for a playlist")
        }.also { if (ERROR.containsMatchIn(it.decodeToString(0, minOf(it.size, 200)))) throw IOException("not a playlist") }

    private val ERROR = Regex("""^\s*\{.*"(success|error)"""", RegexOption.DOT_MATCHES_ALL)
}
