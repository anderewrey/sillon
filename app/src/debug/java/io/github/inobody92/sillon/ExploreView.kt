package io.github.inobody92.sillon

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Explorer: shows what Audio Station answers right now, and for a folder or a song puts beside it what the mini-app offers to the
 * players and what they last asked for: to tell where a problem is. Changes nothing and plays nothing.
 */
@SuppressLint("ViewConstructor")
class ExploreView(activity: Activity, private val scope: CoroutineScope) : LinearLayout(activity) {
    private class Page(val of: Told, val compares: Boolean) {
        var place = 0
    }

    private sealed interface Row {
        class Text(val text: String) : Row
        class Compare(val of: Told, var brief: String) : Row
        class Item(val told: Told) : Row
    }

    private var job: Job? = null
    private val pages = ArrayDeque<Page>()
    private val covers = HashMap<Map<String, String>, Pair<Bitmap?, String>>()
    private val asking = HashSet<Map<String, String>>()
    private val turns = Semaphore(4)
    private val rows = Rows()

    private val heading by lazy { TextView(context).apply { textSize = 20f; typeface = Typeface.DEFAULT_BOLD; pad(12) } }
    private val list by lazy { ListView(context) }
    private val report by lazy { LinearLayout(context).apply { orientation = VERTICAL; pad(16) } }
    private val reportScroll by lazy { ScrollView(context).apply { addView(report) } }

    init {
        orientation = VERTICAL
        addView(heading)
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(reportScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        list.adapter = rows
        list.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.items[position]) {
                is Row.Item -> open(Page(row.told, compares = row.told.kind == Told.Kind.SONG))
                is Row.Compare -> open(Page(row.of, compares = true))
                is Row.Text -> Unit
            }
        }
        pages += Page(Told(Told.Kind.TOP, getString(R.string.report_title)), compares = false)
        show()
    }

    /** False when there is nothing to go back to. */
    fun back(): Boolean {
        if (pages.size <= 1) return false
        pages.removeLast()
        show()
        return true
    }

    private fun getString(id: Int, vararg with: Any?): String = resources.getString(id, *with)

    private fun open(page: Page) {
        pages.lastOrNull()?.place = list.firstVisiblePosition
        pages += page
        show()
    }

    /** Asks again, on the way back too: nothing here is an old answer. */
    private fun show() {
        val page = pages.last()
        job?.cancel()
        heading.text = page.of.title.ifEmpty { getString(R.string.report_untitled) }
        list.visibility = if (page.compares) View.GONE else View.VISIBLE
        reportScroll.visibility = if (page.compares) View.VISIBLE else View.GONE
        if (page.of.kind == Told.Kind.TOP) return rows.show(top())
        if (page.compares) report.show(getString(R.string.report_asking)) else rows.show(listOf(Row.Text(getString(R.string.report_asking))))
        job = scope.launch {
            try {
                if (page.compares) compare(page.of) else {
                    val answer = ask(page.of)
                    val content = content(page.of, answer)
                    rows.show(content)
                    list.setSelection(page.place)
                    content.filterIsInstance<Row.Compare>().forEach {
                        it.brief = brief(page.of, answer)
                        rows.notifyDataSetChanged()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = getString(R.string.report_failed, "${e::class.simpleName} ${e.message.orEmpty()}")
                if (page.compares) report.show(text) else rows.show(listOf(Row.Text(text)))
            }
        }
    }

    private fun top() = listOf(
        Row.Text(getString(R.string.report_help)),
        Row.Item(Told(Told.Kind.FOLDER, getString(R.string.report_folders))),
        Row.Item(Told(Told.Kind.ALBUMS, getString(R.string.report_albums))),
        Row.Item(Told(Told.Kind.ARTISTS, getString(R.string.report_artists))),
        Row.Item(Told(Told.Kind.PLAYLISTS, getString(R.string.report_playlists))),
    )

    private suspend fun <T> nas(work: suspend (io.github.anderewrey.dsmclient.DsmClient) -> T): T =
        withContext(Dispatchers.IO) { work(SharedNas.open(context)) }

    private suspend fun ask(of: Told): Answer = nas { dsm -> NasReport { cgi, params -> SharedNas.rawCall(dsm, cgi, params) }.inside(of) }

    private fun content(of: Told, answer: Answer): List<Row> = buildList {
        add(Row.Text(summary(answer)))
        if (of.kind == Told.Kind.FOLDER) add(Row.Compare(of, getString(R.string.report_asking)))
        answer.items.mapTo(this) { Row.Item(it) }
    }

    /** The three sides in three lines. */
    private suspend fun brief(of: Told, answer: Answer): String {
        val song = answer.items.firstOrNull { it.kind == Told.Kind.SONG }
        val ofFolder = of.cover?.let { cover(it, bare = false).mime != null } == true
        val ofSong = song?.cover?.let { cover(it, bare = false).mime != null } == true
        val station = when {
            ofFolder -> R.string.brief_folder_cover
            ofSong -> R.string.brief_song_cover
            else -> R.string.brief_no_cover
        }
        val id = withContext(Dispatchers.IO) { idOf(of) }
        val offered = if (id == null || song == null) null else withContext(Dispatchers.IO) { read("$id/$IMAGE") }
        val calls = if (id == null) emptyList() else PlayerCalls.about(id)
        val image = calls.firstOrNull { it.id.endsWith("/$IMAGE") }
        val call = image ?: calls.firstOrNull()
        val player = when (call) {
            null -> getString(R.string.brief_not_asked, clock(PlayerCalls.since))
            else -> getString(R.string.brief_asked, call.player.substringAfterLast('.'), if (call.id == id) getString(R.string.brief_this_folder) else call.id.substringAfterLast('/'), clock(call.at))
        }
        return listOf(getString(station), getString(if (offered != null) R.string.brief_offered else R.string.brief_not_offered), player).joinToString("\n")
    }

    private fun summary(answer: Answer): String {
        val counts = answer.items.groupingBy { it.kind }.eachCount().map { (kind, count) -> "$count ${getString(kindName(kind))}" }
        val got = counts.joinToString(", ").ifEmpty { getString(R.string.report_nothing) }
        val lines = mutableListOf(getString(R.string.report_answer, clock(System.currentTimeMillis()), answer.milliseconds, answer.bytes / 1000, got))
        if (answer.total != answer.items.size) lines += getString(R.string.report_total, answer.total)
        return lines.joinToString("\n")
    }

    private fun kindName(kind: Told.Kind) = when (kind) {
        Told.Kind.FOLDER -> R.string.report_kind_folder
        Told.Kind.ALBUM, Told.Kind.ALBUMS -> R.string.report_kind_album
        Told.Kind.ARTIST, Told.Kind.ARTISTS -> R.string.report_kind_artist
        Told.Kind.PLAYLIST, Told.Kind.PLAYLISTS -> R.string.report_kind_playlist
        else -> R.string.report_kind_song
    }

    private fun clock(at: Long): String = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(at))

    // -- One folder or song, seen from the three sides.

    private suspend fun compare(of: Told) {
        val answer = if (of.kind == Told.Kind.FOLDER) ask(of) else null
        val firstSong = answer?.items?.firstOrNull { it.kind == Told.Kind.SONG }
        val station = buildList {
            if (answer != null) add(summary(answer)) else add(getString(R.string.report_listed))
            if (of.json.length() > 0) add(NasReport.fields(of.json).joinToString("\n"))
        }
        val images = buildList {
            of.cover?.let {
                add(getString(R.string.report_cover) to cover(it, bare = false))
                add(getString(R.string.report_cover_plain) to cover(it, bare = true))
            }
            firstSong?.cover?.let { add(getString(R.string.report_cover_song, firstSong.name) to cover(it, bare = false)) }
        }
        val id = withContext(Dispatchers.IO) { idOf(of) }
        val mine = withContext(Dispatchers.IO) { offered(of, id, answer) }
        val folderImage = withContext(Dispatchers.IO) {
            val folder = if (of.kind == Told.Kind.FOLDER) id else id?.substringBeforeLast('/')
            folder?.let { read("$it/$IMAGE") }
        }
        val calls = if (id == null) emptyList() else PlayerCalls.about(id).take(MAX_CALLS)
        val asked = if (calls.isEmpty()) getString(R.string.report_no_call, clock(PlayerCalls.since)) else calls.joinToString("\n") {
            "${clock(it.at)}  ${it.player.substringAfterLast('.')}: ${word(it.what)} « ${it.id.substringAfterLast('/')} » → ${word(it.answer)}"
        }

        val text = buildString {
            appendLine("== ${of.title}").appendLine("-- Audio Station").appendLine(station.joinToString("\n"))
            images.forEach { (name, reply) -> appendLine("$name: $reply") }
            appendLine("-- mini-app").appendLine(mine).appendLine("$IMAGE: ${folderImage?.size ?: "none"} bytes")
            appendLine("-- player").append(asked)
        }
        report.removeAllViews()
        report.addView(Button(context).apply {
            setText(R.string.report_copy)
            setOnClickListener {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("report", text))
                SpikeLog.add("report:\n$text")
                setText(R.string.report_copied)
            }
        })
        section(R.string.report_side_station)
        station.forEach(::line)
        for ((name, reply) in images) image(name, reply.takeIf { it.mime != null }?.bytes, reply.toString())
        section(R.string.report_side_app)
        line(mine)
        image(getString(R.string.report_folder_image), folderImage, folderImage?.let { "${it.size}" } ?: getString(R.string.report_no_folder_image))
        section(R.string.report_side_player)
        line(asked)
    }

    /** Its name in the storage, if the list on the phone knows its folder. */
    private fun idOf(of: Told): String? {
        if (of.kind == Told.Kind.FOLDER && of.path.isEmpty()) return FOLDERS
        val catalog = NasLibrary.catalog(context) ?: return null
        return if (of.kind == Told.Kind.FOLDER) catalog.folderOf("${of.path}/x")?.let { FOLDERS + it } else catalog.folderOf(of.path)?.let { "$FOLDERS$it/${of.name}" }
    }

    /** What a player gets, by the way a player takes. */
    private fun offered(of: Told, id: String?, answer: Answer?): String {
        val catalog = NasLibrary.catalog(context) ?: return getString(R.string.report_no_list)
        if (id == null) return getString(R.string.report_elsewhere)
        val lines = mutableListOf(getString(R.string.report_from_list, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(catalog.at))), id)
        val about = query(DocumentsContract.buildDocumentUri(authority, id))?.firstOrNull()
        if (about == null) return (lines + getString(R.string.report_not_offered)).joinToString("\n")
        if (answer == null) {
            lines += "${about[1]}, ${about[2]}"
            val store = NasLibrary.store(context)
            val item = catalog.files.find { it.key == of.id }
            if (store != null && item != null) {
                lines += getString(if (store.has(item)) R.string.report_prepared else R.string.report_not_prepared)
                if (store.wasScanned(item)) lines += getString(R.string.report_scanned)
            }
            return lines.joinToString("\n")
        }
        val children = query(DocumentsContract.buildChildDocumentsUri(authority, id)).orEmpty()
        val told = answer.items.map { it.name }
        val (missing, more) = NasReport.differences(told, children.map { it[0] })
        lines += getString(R.string.report_offers, children.count { it[1] == Document.MIME_TYPE_DIR }, children.count { it[1] != Document.MIME_TYPE_DIR })
        if (missing.isEmpty() && more.isEmpty()) lines += getString(R.string.report_same)
        if (missing.isNotEmpty()) lines += getString(R.string.report_missing, missing.joinToString("\n"))
        if (more.isNotEmpty()) lines += getString(R.string.report_more, more.joinToString("\n"))
        return lines.joinToString("\n")
    }

    private val authority get() = "${context.packageName}.nas"

    private fun query(uri: android.net.Uri): List<List<String>>? = try {
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE), null, null)?.use { cursor ->
            buildList { while (cursor.moveToNext()) add(List(3) { cursor.getString(it).orEmpty() }) }
        }
    } catch (e: Exception) {
        null
    }

    private fun read(id: String): ByteArray? = try {
        context.contentResolver.openInputStream(DocumentsContract.buildDocumentUri(authority, id))?.use { it.readBytes() }
    } catch (e: Exception) {
        null
    }

    private fun word(told: String) = when (told) {
        "type" -> getString(R.string.report_call_type)
        "list" -> getString(R.string.report_call_list)
        "open" -> getString(R.string.report_call_open)
        "not found" -> getString(R.string.report_call_not_found)
        "failed" -> getString(R.string.report_call_failed)
        else -> told
    }

    private suspend fun cover(of: Map<String, String>, bare: Boolean): CoverReply = nas { SharedNas.cover(it, of, bare) }

    // -- Views, without a layout file: this screen is for a trial.

    private fun section(name: Int) = report.addView(TextView(context).apply {
        setText(name)
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(24), 0, dp(4))
    })

    private fun line(text: String) = report.addView(TextView(context).apply {
        this.text = text
        setTextIsSelectable(true)
        setPadding(0, dp(4), 0, dp(4))
    })

    private fun image(name: String, bytes: ByteArray?, about: String) {
        val bitmap = bytes?.let(::decode)
        line("$name\n$about" + if (bitmap != null) ", ${bitmap.width} × ${bitmap.height}" else "")
        if (bitmap != null) report.addView(ImageView(context).apply { setImageBitmap(bitmap); contentDescription = name }, LinearLayout.LayoutParams(dp(160), dp(160)))
    }

    private fun LinearLayout.show(text: String) {
        removeAllViews()
        line(text)
    }

    private fun View.pad(by: Int) = setPadding(dp(by), dp(by), dp(by), dp(by))

    private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()

    /** Small enough for the screen, whatever the image. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        var part = 1
        while (maxOf(size.outWidth, size.outHeight) / part > 1024) part *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = part })
    }

    private inner class Rows : BaseAdapter() {
        var items = emptyList<Row>()
            private set

        fun show(rows: List<Row>) {
            items = rows
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun isEnabled(position: Int) = items[position] !is Row.Text

        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val row = old as? LinearLayout ?: LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                pad(12)
                minimumHeight = dp(56)
                addView(ImageView(context), LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
                addView(TextView(context).apply { textSize = 16f }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            val picture = row.getChildAt(0) as ImageView
            val text = row.getChildAt(1) as TextView
            val of = (items[position] as? Row.Item)?.told
            val cover = of?.cover
            val known = cover?.let { covers[it] }
            picture.visibility = if (cover == null) View.GONE else View.VISIBLE
            picture.setImageBitmap(known?.first)
            text.text = when (val item = items[position]) {
                is Row.Text -> item.text
                is Row.Compare -> item.brief + "\n" + getString(R.string.report_compare)
                is Row.Item -> listOfNotNull(item.told.title.ifEmpty { getString(R.string.report_untitled) }, about(item.told), known?.second).joinToString("\n")
            }
            if (cover != null && known == null) fetch(cover)
            return row
        }

        private fun about(told: Told): String? = when (told.kind) {
            Told.Kind.SONG -> told.name
            Told.Kind.ALBUM -> told.json.optString("album_artist").ifEmpty { null }
            Told.Kind.PLAYLIST -> listOf(told.json.optString("library"), told.path).filter { it.isNotEmpty() }.joinToString(", ")
            else -> null
        }

        private fun fetch(cover: Map<String, String>) {
            if (!asking.add(cover)) return
            scope.launch {
                val result = try {
                    val reply = turns.withPermit { cover(cover, bare = false) }
                    val bitmap = if (reply.mime == null) null else withContext(Dispatchers.Default) { decode(reply.bytes) }
                    bitmap?.let { Bitmap.createScaledBitmap(it, dp(48), dp(48), true) } to
                        if (reply.mime == null) getString(R.string.report_no_cover, reply.status) else getString(R.string.report_has_cover, reply.bytes.size / 1000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null to getString(R.string.report_failed, e::class.simpleName)
                }
                covers[cover] = result
                notifyDataSetChanged()
            }
        }
    }

    private companion object {
        const val FOLDERS = "Dossiers"
        const val IMAGE = "folder.jpg"
        const val MAX_CALLS = 40
    }
}
