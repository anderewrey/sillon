package io.github.inobody92.sillon

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableStateListOf
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What the test screen and dsm-client do, one file per day kept 7 days, saved as a zip. Same idea
 * as Bus Tracker's AppLog. Names and IPs of the NAS are written in full: for the developer's eyes,
 * not for a public issue. Session ids are masked, and dsm-client itself never logs a secret.
 */
object SpikeLog {
    private const val MAX_LINES = 2000
    private const val MAX_SHOWN = 500 // On the screen. The file has it all.
    private const val KEEP_DAYS = 7L
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** A session id opens the NAS to whoever has it. An error of the player could quote one. */
    private val SESSION_ID = Regex("""(_sid=)[^&\s"]+""")

    private val main = Handler(Looper.getMainLooper())
    private var dir: File? = null
    private var build = ""

    /** Newest first. Changed on the main thread only. */
    val lines = mutableStateListOf<String>()

    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        build = "${context.packageName} ${info.versionName}, sillon ${context.getString(R.string.sillon_commit)}, " +
            "dsm-client ${context.getString(R.string.dsm_client_commit)}, ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
        dir = File(context.filesDir, "spike-logs").apply { mkdirs() }
        val oldest = LocalDate.now().minusDays(KEEP_DAYS - 1).toString()
        dir?.listFiles()?.filter { it.name.removeSuffix(".txt") < oldest }?.forEach { it.delete() }
        add("app start: $build")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            add("CRASH on ${thread.name}: ${error.stackTraceToString().take(8000)}")
            previous?.uncaughtException(thread, error)
        }
    }

    /** Callable from any thread. */
    @Synchronized
    fun add(message: String) {
        val now = LocalDateTime.now()
        val line = "${now.format(TIME)}  ${message.replace(SESSION_ID, "$1***")}"
        dir?.let { runCatching { File(it, "${now.toLocalDate()}.txt").appendText(line + "\n") } }
        main.post {
            lines.add(0, line.take(MAX_SHOWN))
            if (lines.size > MAX_LINES) lines.removeAt(lines.lastIndex)
        }
    }

    /** Writes every kept day into one zip in the Downloads folder. Returns its name. */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun saveToDownloads(context: Context): String {
        val name = "dsm-client-log-${LocalDateTime.now().format(STAMP)}.zip"
        download(context, name, "application/zip") { writeZip(it) }
        return name
    }

    fun saveCapture(context: Context, json: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IOException("needs Android 10")
        val name = "dsm-folders-${LocalDateTime.now().format(STAMP)}.json"
        download(context, name, "application/json") { it.write(json.toByteArray()) }
        return name
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun download(context: Context, name: String, type: String, write: (OutputStream) -> Unit) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, type)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Downloads refused the file")
        val output = resolver.openOutputStream(uri) ?: throw IOException("Downloads cannot be written")
        output.use(write)
    }

    @Synchronized
    private fun writeZip(output: OutputStream) = ZipOutputStream(output).use { zip ->
        zip.putNextEntry(ZipEntry("build.txt"))
        zip.write("$build\n".toByteArray())
        zip.closeEntry()
        for (file in dir?.listFiles()?.sortedBy { it.name }.orEmpty()) {
            zip.putNextEntry(ZipEntry(file.name))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }
}
