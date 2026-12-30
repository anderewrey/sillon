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
 * as Bus Tracker's AppLog. Made to be sent to someone: names of NAS are masked before anything is
 * written, and dsm-client itself never logs a secret.
 */
object SpikeLog {
    private const val MAX_LINES = 2000
    private const val KEEP_DAYS = 7L
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** Host names, wherever they come from (certificate errors name the NAS too). */
    private val NAS_NAMES = Regex(
        """[\w-]+(\.[\w-]+)*\.(synology\.me|myds\.me|diskstation\.me|dscloud\.\w+|i234\.me|quickconnect\.(to|cn))""" +
            """|(?<=DnsName\(")[^"]+""",
        RegexOption.IGNORE_CASE,
    )

    private val main = Handler(Looper.getMainLooper())
    private var dir: File? = null
    private var build = ""

    private val IPV4 = Regex("""(?<![\d.])\d{1,3}(\.\d{1,3}){3}(?![\d.])""")

    /** The address the user typed: masked even if it is not a known kind of NAS name. */
    @Volatile var host = ""

    /** The QuickConnect ID the user typed. */
    @Volatile var quickConnectId = ""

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

    /** Masks what identifies the NAS. Callable from any thread. */
    fun add(message: String) {
        var masked = message
        if (host.isNotEmpty()) masked = masked.replace(host, "<nas>", ignoreCase = true)
        masked = masked.replace(NAS_NAMES, "<nas>").replace(IPV4, "<ip>")
        if (quickConnectId.isNotEmpty()) masked = masked.replace(quickConnectId, "<id>", ignoreCase = true)
        addMasked(masked)
    }

    /** For a text already masked in its own way, such as the reports of the probe. */
    @Synchronized
    fun addMasked(masked: String) {
        val now = LocalDateTime.now()
        val line = "${now.format(TIME)}  $masked"
        dir?.let { runCatching { File(it, "${now.toLocalDate()}.txt").appendText(line + "\n") } }
        main.post {
            lines.add(0, line)
            if (lines.size > MAX_LINES) lines.removeAt(lines.lastIndex)
        }
    }

    /** Writes every kept day into one zip in the Downloads folder. Returns its name. */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun saveToDownloads(context: Context): String {
        val name = "dsm-client-log-${LocalDateTime.now().format(STAMP)}.zip"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Downloads refused the file")
        val output = resolver.openOutputStream(uri) ?: throw IOException("Downloads cannot be written")
        output.use { writeZip(it) }
        return name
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
