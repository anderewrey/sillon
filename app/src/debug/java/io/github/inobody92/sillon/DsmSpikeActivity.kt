package io.github.inobody92.sillon

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import io.github.anderewrey.dsmclient.Album
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.Route
import io.github.anderewrey.dsmclient.Song
import io.github.inobody92.sillon.ui.SillonTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL

/**
 * dsm-client spike (debug builds only): log in once, pick an album, play a song straight from the
 * NAS, survive the end of the session ("Kill session" closes it behind the library's back) and the
 * change of network. Everything goes to [SpikeLog].
 */
class DsmSpikeActivity : ComponentActivity() {
    private val model: SpikeModel by viewModels()

    override fun onStart() {
        super.onStart()
        SpikeLog.add("screen shown")
    }

    override fun onStop() {
        super.onStop()
        SpikeLog.add("screen hidden")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SpikeLog.init(applicationContext)
        // Without a media service, Android cuts the network of an app that leaves the screen.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            SillonTheme(dark = isSystemInDarkTheme()) {
                Surface(Modifier.fillMaxSize()) { SpikeScreen(model) }
            }
        }
    }
}

/** Everything the screen shows, and what its buttons do. */
class SpikeModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("dsm_spike", Context.MODE_PRIVATE)

    /** An address or a QuickConnect ID. The older versions kept them apart. */
    var nas by mutableStateOf(
        prefs.getString("nas", null) ?: prefs.getString(if (prefs.getBoolean("by_id", false)) "qc_id" else "url", null).orEmpty(),
    )
    var account by mutableStateOf(prefs.getString("account", null) ?: "")
    var password by mutableStateOf("")
    var otp by mutableStateOf("")
    var otpAsked by mutableStateOf(false)

    var job by mutableStateOf<Job?>(null)
        private set
    var loggedIn by mutableStateOf(false)
        private set
    val albums = mutableStateListOf<Album>()
    var albumTotal by mutableStateOf(0)
        private set
    var album by mutableStateOf<Album?>(null)
    val songs = mutableStateListOf<Song>()
    var playing by mutableStateOf<String?>(null)
        private set
    var showDebug by mutableStateOf(false)
    val byId get() = SharedNas.isId(nas)

    /** As if no direct address ever answered. */
    var relayOnly by mutableStateOf(false)
        private set
    var route by mutableStateOf<Route?>(null)
        private set

    private val client get() = SharedNas.client
    private var pressedPlay = 0L

    /**
     * The player only knows the song id: the URL, which carries the session, is asked for when a
     * connection opens, after a check that the session is alive.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun mediaSources() = DefaultMediaSourceFactory(getApplication<Application>()).setDataSourceFactory(
        ResolvingDataSource.Factory(DefaultHttpDataSource.Factory()) { spec ->
            val dsm = client ?: throw IOException("not logged in")
            val url = try {
                runBlocking { dsm.checkSession() }
                dsm.streamUrl(spec.uri.lastPathSegment!!)
            } catch (e: DsmException) {
                add("stream: ${e::class.simpleName} ${e.message.orEmpty()}")
                throw IOException("no stream url")
            }
            spec.withUri(Uri.parse(url))
        },
        // About 30 s of attempts, each at the address found then: long enough to change network.
    ).setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(10))

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val player = ExoPlayer.Builder(app).setMediaSourceFactory(mediaSources()).build().apply {
        addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                route = client?.route()
                if (isPlaying && pressedPlay != 0L) {
                    add("playing, %.0f ms after the tap".format(msSince(pressedPlay)))
                    pressedPlay = 0L
                }
            }

            // The code only: messages and causes can quote the URL, which carries the session.
            override fun onPlayerError(error: PlaybackException) {
                add("player error: ${error.errorCodeName}")
                playing = null
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING) add("player: waiting for music at ${currentPosition / 1000} s")
                if (state == Player.STATE_ENDED) add("end of the song")
            }
        })
    }

    private fun msSince(start: Long) = (SystemClock.elapsedRealtimeNanos() - start) / 1e6

    private fun add(line: String) = SpikeLog.add(line)

    private fun start(name: String, work: suspend () -> String) {
        if (job != null) return
        // Lazy: the work may end before `job` is assigned.
        val launched = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val start = SystemClock.elapsedRealtimeNanos()
            try {
                val result = work()
                route = client?.route()
                add("$name: %.0f ms, $result, by $route".format(msSince(start)))
            } catch (e: CancellationException) {
                add("$name: cancelled")
                throw e
            } catch (e: DsmException) {
                if (e is DsmException.OtpRequired || e is DsmException.OtpRejected) {
                    otpAsked = true
                    otp = ""
                }
                if (e is DsmException.LoginRequired) loggedIn = false
                add("$name: ${e::class.simpleName} ${e.message.orEmpty()}")
            } catch (e: Exception) {
                add("$name: unexpected ${e::class.qualifiedName}")
            } finally {
                job = null
            }
        }
        job = launched
        launched.start()
    }

    init {
        // Nothing to type if a login was remembered.
        if (nas.isNotBlank()) resume()
    }

    private fun connect() = SharedNas.connect(getApplication(), nas, relayOnly)

    private suspend fun showAlbums(dsm: DsmClient): String {
        val page = dsm.listAlbums(0u, PAGE)
        albums.clear()
        albums.addAll(page.albums)
        albumTotal = page.total.toInt()
        loggedIn = true
        // Now that a screen is shown: Android refuses it later.
        ShareService.start(getApplication())
        NasLibrary.refresh(getApplication())
        if (NasLibrary.Sync(getApplication()).on) withContext(Dispatchers.Default) { SyncJob.start(getApplication(), shown = true) }
        return "${page.total} albums"
    }

    fun resume() = start("resume") {
        val dsm = connect()
        if (dsm.resume()) showAlbums(dsm) else "nothing remembered, log in"
    }

    fun login() = start("login") {
        // Another account may see other songs.
        if (prefs.getString("nas", null) != nas.trim() || prefs.getString("account", null) != account.trim()) NasLibrary.forget(getApplication())
        prefs.edit().putString("nas", nas.trim()).putString("account", account.trim()).apply()
        val dsm = connect()
        val code = otp.trim().ifEmpty { null }
        dsm.login(account.trim(), password, "dsm-client spike ${Build.MODEL}", code, true)
        password = ""
        otp = ""
        otpAsked = false
        showAlbums(dsm)
    }

    fun logout() = start("logout") {
        stop()
        client!!.logout()
        ShareService.stop(getApplication())
        NasLibrary.Sync(getApplication()).on = false
        NasLibrary.forget(getApplication())
        loggedIn = false
        album = null
        "done"
    }

    /** Closes the session on the NAS without telling dsm-client, as DSM itself may do. */
    fun killSession() = start("kill session") {
        val stream = Uri.parse(client!!.streamUrl("x"))
        val target = stream.buildUpon().path("/webapi/entry.cgi").clearQuery()
            .appendQueryParameter("api", "SYNO.API.Auth")
            .appendQueryParameter("version", "6")
            .appendQueryParameter("method", "logout")
            .appendQueryParameter("session", "AudioStation")
            .appendQueryParameter("_sid", stream.getQueryParameter("_sid"))
            .build().toString()
        withContext(Dispatchers.IO) { URL(target).readText().take(80) }
    }

    fun moreAlbums() = start("albums") {
        val page = client!!.listAlbums(albums.size.toUInt(), PAGE)
        albums.addAll(page.albums)
        "${albums.size} of ${page.total}"
    }

    fun open(chosen: Album) = start("songs") {
        val page = client!!.listSongs(chosen.name, chosen.albumArtist, 0u, 500u)
        songs.clear()
        songs.addAll(page.songs)
        album = chosen
        "${page.songs.size} of ${page.total}"
    }

    fun play(song: Song) {
        player.setMediaItem(MediaItem.fromUri("dsm://song/${song.id}"))
        pressedPlay = SystemClock.elapsedRealtimeNanos()
        playing = song.id
        add("play: ${song.codec}, ${song.durationSeconds} s")
        player.prepare()
        player.play()
    }

    fun skip() {
        pressedPlay = SystemClock.elapsedRealtimeNanos()
        val target = player.currentPosition + 60_000
        add("skip to ${target / 1000} s")
        player.seekTo(target)
    }

    fun stop() {
        player.stop()
        playing = null
    }

    fun changeRelayOnly(on: Boolean) {
        if (job != null) return
        stop()
        relayOnly = on
        add("relay only: $on")
        resume()
    }

    /** Same as dsm-client's `capture.py --folders`. The file holds no name, address or session. */
    fun captureFolders() = start("capture folders") {
        val dsm = client!!
        val result = withContext(Dispatchers.IO) { FolderCapture { cgi, params -> SharedNas.rawCall(dsm, cgi, params) }.run() }
        val name = withContext(Dispatchers.IO) { SpikeLog.saveCapture(getApplication(), result.toString(2)) }
        "saved in Downloads: $name"
    }

    fun saveLog(context: Context) {
        val message = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            "Needs Android 10"
        } else {
            runCatching { "Saved in Downloads: ${SpikeLog.saveToDownloads(context)}" }
                .getOrElse { "Not saved: ${it.message}" }
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    fun cancel() = job?.cancel()

    override fun onCleared() {
        // The client stays: another app may be playing from the NAS.
        player.release()
    }

    private companion object {
        val PAGE = 100u
    }
}

@Composable
private fun DebugScreen(m: SpikeModel) {
    BackHandler { m.showDebug = false }
    val context = LocalContext.current
    LazyColumn(
        Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { m.saveLog(context) }) { Text("Download log") }
                OutlinedButton(onClick = { SpikeLog.lines.clear() }) { Text("Clear log") }
                OutlinedButton(onClick = { m.showDebug = false }) { Text("Back") }
            }
        }
        if (m.byId) {
            item { Check("Relay only (reconnects)", m.relayOnly, enabled = m.job == null) { m.changeRelayOnly(it) } }
        }
        if (m.loggedIn) {
            item { OutlinedButton(enabled = m.job == null, onClick = { m.captureFolders() }) { Text("Capture folders (no names)") } }
        }
        item {
            OutlinedButton(onClick = {
                SharedNas.blocks.clear()
                SpikeLog.add("memory: forgotten, the next scan downloads everything")
            }) { Text("Forget songs in memory") }
        }
        item { Text("Newest first. The zip holds the last 7 days, even after Clear.", fontSize = 12.sp) }
        items(SpikeLog.lines) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
    }
}

@Composable
private fun SpikeScreen(m: SpikeModel) {
    if (m.showDebug) {
        DebugScreen(m)
        return
    }
    BackHandler(enabled = m.album != null) { m.album = null }
    LazyColumn(
        Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Text("dsm-client spike (step 4b), by ${m.route ?: "nothing yet"}", Modifier.padding(top = 16.dp)) }
        if (!m.loggedIn) item { LoginForm(m) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!m.loggedIn) {
                    Button(enabled = m.job == null && m.password.isNotEmpty(), onClick = { m.login() }) { Text("Log in") }
                }
                if (m.job != null) OutlinedButton(onClick = { m.cancel() }) { Text("Cancel") }
                if (m.loggedIn && m.job == null) {
                    OutlinedButton(onClick = { m.killSession() }) { Text("Kill session") }
                    OutlinedButton(onClick = { m.logout() }) { Text("Log out") }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (m.playing != null) Button(onClick = { m.stop() }) { Text("Stop") }
                if (m.playing != null) OutlinedButton(onClick = { m.skip() }) { Text("+60 s") }
                if (m.album != null) OutlinedButton(onClick = { m.album = null }) { Text("Albums") }
            }
        }
        if (m.loggedIn) item { SyncPanel() }
        if (m.loggedIn) item {
            val context = LocalContext.current
            OutlinedButton(onClick = { context.startActivity(Intent(context, ReportActivity::class.java)) }) { Text(stringResource(R.string.report_title)) }
        }
        item { OutlinedButton(onClick = { m.showDebug = true }) { Text("Debug") } }
        items(SpikeLog.lines.take(if (m.loggedIn) 6 else 40)) {
            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
        if (m.loggedIn) {
            val album = m.album
            if (album == null) {
                item { Text("${m.albums.size} of ${m.albumTotal} albums: tap one") }
                items(m.albums) { Line(it.name, listOfNotNull(it.albumArtist, it.year?.toString())) { m.open(it) } }
                if (m.albums.size < m.albumTotal) {
                    item { OutlinedButton(enabled = m.job == null, onClick = { m.moreAlbums() }) { Text("More") } }
                }
            } else {
                item { Text("${album.name}: tap a song to play it") }
                items(m.songs) {
                    val mark = if (it.id == m.playing) "▶ " else ""
                    val time = "%d:%02d".format(it.durationSeconds.toInt() / 60, it.durationSeconds.toInt() % 60)
                    Line(mark + listOfNotNull(it.track?.toString(), it.title).joinToString(". "), listOf(it.artist, time)) { m.play(it) }
                }
            }
        }
    }
}

/** What [NasLibrary] keeps on the phone for the players. */
@Composable
private fun SyncPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<NasLibrary.State?>(null) }
    var on by remember { mutableStateOf(false) }
    var limit by remember { mutableStateOf(NasLibrary.Sync(context).limitGb) }
    suspend fun look() {
        state = withContext(Dispatchers.Default) { NasLibrary.state(context) }
        val ended = NasLibrary.lastEnd
        on = state!!.running || NasLibrary.Sync(context).on && state!!.left > 0 && (ended == null || ended == ScanSync.End.FAILED)
    }
    LaunchedEffect(Unit) {
        while (true) {
            look()
            delay(1000)
        }
    }
    val now = state ?: return
    Column {
        Text(stringResource(R.string.sync_title))
        Text(stringResource(R.string.sync_help), fontSize = 12.sp)
        Text(now.text, Modifier.padding(vertical = 4.dp), fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = NasLibrary.catalog(context) != null, onClick = {
                val choice = NasLibrary.Sync(context)
                if (on) {
                    choice.on = false
                    SyncJob.cancel(context)
                } else {
                    if (now.left == 0) NasLibrary.store(context)?.forgetScans()
                    choice.on = true
                    SyncJob.start(context, shown = true)
                }
                scope.launch { look() }
            }) { Text(stringResource(if (on) R.string.sync_stop else if (now.left == 0) R.string.sync_again else R.string.sync_start)) }
            OutlinedButton(onClick = {
                limit = NasLibrary.limits.let { it[(it.indexOf(limit) + 1) % it.size] }
                NasLibrary.Sync(context).limitGb = limit
                scope.launch { look() }
            }) { Text(stringResource(R.string.sync_limit, limit)) }
        }
    }
}

/** A code from an authenticator: `HintConstants.AUTOFILL_HINT_2FA_APP_OTP`, which Compose does not name. */
private val OTP_CODE = ContentType("2faAppOTPCode")

@Composable
private fun LoginForm(m: SpikeModel) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Field("NAS address or QuickConnect ID", m.nas, KeyboardType.Uri) { m.nas = it }
        Field("Account", m.account, KeyboardType.Email, ContentType.Username) { m.account = it }
        Field("Password (kept encrypted)", m.password, KeyboardType.Password, ContentType.Password) { m.password = it }
        if (m.otpAsked) Field("OTP code", m.otp, KeyboardType.Number, OTP_CODE) { m.otp = it }
    }
}

@Composable
private fun Check(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange, enabled = enabled)
        Text(label)
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    type: KeyboardType,
    content: ContentType? = null,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (type == KeyboardType.Password) {
            PasswordVisualTransformation()
        } else {
            androidx.compose.ui.text.input.VisualTransformation.None
        },
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        // Tells password managers what goes here.
        modifier = Modifier.fillMaxWidth().semantics { if (content != null) contentType = content },
    )
}

@Composable
private fun Line(title: String, details: List<String>, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp)) {
        Text(title.ifEmpty { "(untitled)" })
        Text(details.filter { it.isNotEmpty() }.joinToString(" · "), fontSize = 12.sp)
    }
}
