package io.github.inobody92.sillon

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import io.github.anderewrey.dsmclient.Album
import io.github.anderewrey.dsmclient.DsmAndroid
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.LogLevel
import io.github.anderewrey.dsmclient.Logger
import io.github.anderewrey.dsmclient.Song
import io.github.anderewrey.dsmclient.probeQuickConnect
import io.github.inobody92.sillon.ui.SillonTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * dsm-client spike (debug builds only): log in once, pick an album, play a song straight from the
 * NAS, survive the end of the session ("Kill session" closes it behind the library's back), and
 * probe the addresses QuickConnect gives. Everything goes to [SpikeLog].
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

    var url by mutableStateOf(prefs.getString("url", null) ?: "https://")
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
    var quickConnectId by mutableStateOf(prefs.getString("qc_id", null) ?: "")

    @Volatile private var client: DsmClient? = null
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
    )

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val player = ExoPlayer.Builder(app).setMediaSourceFactory(mediaSources()).build().apply {
        addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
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
                if (state == Player.STATE_ENDED) add("end of the song")
            }
        })
    }

    private val logger = object : Logger {
        override fun log(level: LogLevel, message: String) = add("[rust ${level.name.lowercase()}] $message")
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
                add("$name: %.0f ms, $result".format(msSince(start)))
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
        if (prefs.contains("url")) resume()
    }

    private fun connect(): DsmClient {
        val app = getApplication<Application>()
        DsmAndroid.init(app)
        client?.close()
        val nas = url.trim().trimEnd('/')
        return DsmClient(nas, KeystoreSecretStore(app, nas), logger).also { client = it }
    }

    private suspend fun showAlbums(dsm: DsmClient): String {
        val page = dsm.listAlbums(0u, PAGE)
        albums.clear()
        albums.addAll(page.albums)
        albumTotal = page.total.toInt()
        loggedIn = true
        return "${page.total} albums"
    }

    fun resume() = start("resume") {
        val dsm = connect()
        if (dsm.resume()) showAlbums(dsm) else "nothing remembered, log in"
    }

    fun login() = start("login") {
        prefs.edit().putString("url", url.trim()).putString("account", account.trim()).apply()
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

    fun stop() {
        player.stop()
        playing = null
    }

    /**
     * Step 3a: tries every address QuickConnect gives for the NAS, first with dsm-client, then with
     * Android's own HTTP client, which stands for the player. No login.
     */
    fun probe() = start("probe") {
        val id = quickConnectId.trim()
        prefs.edit().putString("qc_id", id).apply()
        DsmAndroid.init(getApplication())
        add("probe: on ${network()}")
        val found = probeQuickConnect(id)
        for (address in found) add("probe: ${address.kind}: ${address.report}")
        for (address in found) {
            add("probe: ${address.kind}: Android client: ${androidGet(address.url)}")
            address.pingPath?.let {
                add("probe: ${address.kind}: Android client, as the web portal does: ${portalGet(address.url, it)}")
            }
        }
        for (address in found) add("probe: ${address.kind}: certificate: ${certificate(address.url)}")
        // One address at a time, a new connection each: where does the time go?
        for (round in 1..2) {
            for (address in found) add("probe: ${address.kind}: alone, round $round: ${timings(address.url)}")
        }
        for (asList in listOf(false, true)) add("probe: smartdns, asked ${if (asList) "as a list" else "alone"}: ${smartDns(id, asList)}")
        "${found.size} addresses tried"
    }

    private fun network(): String {
        val manager = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        val now = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "no network"
        return listOfNotNull(
            "Wi-Fi".takeIf { now.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) },
            "mobile data".takeIf { now.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) },
            "VPN".takeIf { now.hasTransport(NetworkCapabilities.TRANSPORT_VPN) },
        ).joinToString(" + ").ifEmpty { "another network" }
    }

    /** Whoever holds the key of this certificate can read everything: the NAS, or Synology's relay? */
    private suspend fun certificate(base: String) = report {
        val connection = URL(base + SHORT_LIST).openConnection() as HttpsURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        try {
            connection.connect()
            val certificate = connection.serverCertificates.first() as X509Certificate
            val key = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
            val names = certificate.subjectAlternativeNames.orEmpty().map { it[1] }
            "names $names, issued by ${certificate.issuerX500Principal.name}, " +
                "key ${key.take(8).joinToString("") { "%02x".format(it) }}"
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun timings(base: String): String {
        val rust = try {
            DsmClient(base, null, null).use { nas ->
                val start = SystemClock.elapsedRealtimeNanos()
                nas.discover()
                val first = msSince(start)
                nas.discover()
                "%.0f ms then %.0f ms".format(first, msSince(start) - first)
            }
        } catch (e: DsmException) {
            return "FAILED, ${e::class.simpleName} ${e.message.orEmpty()}"
        }
        val close = mapOf("Connection" to "close")
        val short = report { get(base + SHORT_LIST, close).second.substringAfterLast(", ") }
        val full = report { get(base + FULL_LIST, close).second.substringAfterLast(", ") }
        return "dsm-client, full list: $rust; Android, short list: $short, full list: $full"
    }

    /** The capture asked for a list of two services, dsm-client asks for one: is that why names are missing? */
    private suspend fun smartDns(id: String, asList: Boolean) = report {
        fun question(service: String) = JSONObject(
            mapOf(
                "version" to 1, "command" to "get_server_info", "id" to service, "serverID" to id,
                "stop_when_error" to false, "stop_when_success" to false, "is_gofile" to false, "path" to "",
            ),
        )
        val body = when {
            asList -> JSONArray(listOf(question("dsm_portal_https"), question("dsm_portal"))).toString()
            else -> question("dsm_portal_https").toString()
        }
        val connection = URL("https://global.quickconnect.to/Serv.php").openConnection() as HttpsURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        try {
            connection.outputStream.use { it.write(body.toByteArray()) }
            val answer = connection.inputStream.use { it.readBytes() }.decodeToString()
            try {
                val first = if (asList) JSONArray(answer).getJSONObject(0) else JSONObject(answer)
                "errno ${first.opt("errno")}, ${first.opt("smartdns")}"
            } catch (e: JSONException) {
                "not the expected JSON: ${e.message.orEmpty().take(200)}"
            }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun androidGet(base: String) = report { get(base + SHORT_LIST, emptyMap()).second }

    /** What the web portal is said to do: a first call that sets cookies, then its own headers. */
    private suspend fun portalGet(base: String, pingPath: String) = report {
        val origin = base.removeSuffix(":443")
        val headers = mapOf("Origin" to origin, "Referer" to "$origin/")
        val (cookies, ping) = get(base + pingPath, headers)
        val names = cookies.joinToString { it.substringBefore('=') }
        "ping: $ping, cookies: [$names]; then: " +
            get(base + SHORT_LIST, headers + ("Cookie" to cookies.joinToString("; "))).second
    }

    private suspend fun report(work: () -> String) = withContext(Dispatchers.IO) {
        try {
            work()
        } catch (e: IOException) {
            "FAILED, ${e::class.simpleName} ${e.message.orEmpty()}"
        }
    }

    /** The cookies set by the answer, and what it was. */
    private fun get(url: String, headers: Map<String, String>): Pair<List<String>, String> {
        val start = SystemClock.elapsedRealtimeNanos()
        val connection = URL(url).openConnection() as HttpsURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.instanceFollowRedirects = false
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        try {
            val code = connection.responseCode
            val body = (if (code < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() }
            val isDsm = body?.decodeToString()?.contains("\"success\":true") == true
            val cookies = connection.headerFields["Set-Cookie"].orEmpty().map { it.substringBefore(';') }
            val what = "HTTP $code, ${connection.contentType}, ${body?.size ?: 0} bytes, " +
                (if (isDsm) "DSM answered" else "not DSM") + ", %.0f ms".format(msSince(start))
            return cookies to what
        } finally {
            connection.disconnect()
        }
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
        player.release()
        client?.close()
    }

    private companion object {
        val PAGE = 100u

        /** Asks for one API only: also tells whether `query.cgi` accepts a short list. */
        const val SHORT_LIST =
            "/webapi/query.cgi?api=SYNO.API.Info&version=1&method=query&query=SYNO.API.Auth"
        const val FULL_LIST = "/webapi/query.cgi?api=SYNO.API.Info&version=1&method=query&query=all"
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
        item { Field("QuickConnect ID (sent to Synology)", m.quickConnectId, KeyboardType.Uri) { m.quickConnectId = it } }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = m.job == null && m.quickConnectId.isNotBlank(), onClick = { m.probe() }) { Text("Probe") }
                if (m.job != null) OutlinedButton(onClick = { m.cancel() }) { Text("Cancel") }
            }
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
        item { Text("dsm-client spike (step 3a)", Modifier.padding(top = 16.dp)) }
        if (!m.loggedIn) item { LoginForm(m) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!m.loggedIn) {
                    Button(enabled = m.job == null && m.password.isNotEmpty(), onClick = { m.login() }) { Text("Log in") }
                    OutlinedButton(enabled = m.job == null, onClick = { m.resume() }) { Text("Resume") }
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
                if (m.album != null) OutlinedButton(onClick = { m.album = null }) { Text("Albums") }
            }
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

@Composable
private fun LoginForm(m: SpikeModel) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Field("NAS URL (https://host:port)", m.url, KeyboardType.Uri) { m.url = it }
        Field("Account", m.account, KeyboardType.Email) { m.account = it }
        Field("Password (kept encrypted)", m.password, KeyboardType.Password) { m.password = it }
        if (m.otpAsked) Field("OTP code", m.otp, KeyboardType.Number) { m.otp = it }
    }
}

@Composable
private fun Field(label: String, value: String, type: KeyboardType, onChange: (String) -> Unit) {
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
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Line(title: String, details: List<String>, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp)) {
        Text(title.ifEmpty { "(untitled)" })
        Text(details.filter { it.isNotEmpty() }.joinToString(" · "), fontSize = 12.sp)
    }
}
