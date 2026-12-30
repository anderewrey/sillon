package io.github.inobody92.sillon

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What the test screen and dsm-client do, one file per day kept 7 days, shared as a zip. Same idea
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

    /** The address the user typed: masked even if it is not a known kind of NAS name. */
    @Volatile var host = ""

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
        val masked = (if (host.isEmpty()) message else message.replace(host, "<nas>")).replace(NAS_NAMES, "<nas>")
        val now = LocalDateTime.now()
        val line = "${now.format(TIME)}  $masked"
        dir?.let { runCatching { File(it, "${now.toLocalDate()}.txt").appendText(line + "\n") } }
        main.post {
            lines.add(0, line)
            if (lines.size > MAX_LINES) lines.removeAt(lines.lastIndex)
        }
    }

    /** Writes every kept day into one zip and opens the share sheet. */
    fun share(context: Context) {
        val folder = File(context.cacheDir, "shared-logs").apply { deleteRecursively(); mkdirs() }
        val zip = File(folder, "dsm-client-log-${LocalDateTime.now().format(STAMP)}.zip")
        synchronized(this) {
            ZipOutputStream(zip.outputStream()).use { out ->
                out.putNextEntry(ZipEntry("build.txt"))
                out.write("$build\n".toByteArray())
                out.closeEntry()
                for (file in dir?.listFiles()?.sortedBy { it.name }.orEmpty()) {
                    out.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", zip)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(zip.name, uri)
        context.startActivity(Intent.createChooser(send, zip.name))
    }
}
