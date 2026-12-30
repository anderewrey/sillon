package io.github.inobody92.sillon

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import androidx.media3.exoplayer.ExoPlayer
import io.github.anderewrey.dsmclient.Album
import io.github.anderewrey.dsmclient.DsmAndroid
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.LogLevel
import io.github.anderewrey.dsmclient.Logger
import io.github.anderewrey.dsmclient.Song
import io.github.inobody92.sillon.ui.SillonTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * dsm-client spike, step 1b (debug builds only): log in, pick an album, play a song straight from
 * the NAS. Shows timings and the library's log lines. The password is never stored; the NAS address
 * is masked in the log so that screenshots can be shared.
 */
class DsmSpikeActivity : ComponentActivity() {
    private val model: SpikeModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SillonTheme(dark = isSystemInDarkTheme()) {
                Surface(Modifier.fillMaxSize()) { SpikeScreen(model) }
            }
        }
    }
}

class SpikeModel(app: android.app.Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("dsm_spike", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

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
    val lines = mutableStateListOf<String>()

    private var client: DsmClient? = null
    private var pressedPlay = 0L

    private val player = ExoPlayer.Builder(app).build().apply {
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

    /** Callable from any thread. */
    private fun add(line: String) {
        main.post {
            val host = Uri.parse(url.trim()).host.orEmpty()
            lines.add(0, if (host.isEmpty()) line else line.replace(host, "<nas>"))
        }
    }

    private fun start(name: String, work: suspend () -> String) {
        if (job != null) return
        job = viewModelScope.launch {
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
    }

    fun login() = start("login") {
        val app = getApplication<android.app.Application>()
        prefs.edit().putString("url", url.trim()).putString("account", account.trim()).apply()
        DsmAndroid.init(app)
        client?.close()
        val nas = url.trim().trimEnd('/')
        val dsm = DsmClient(nas, KeystoreSecretStore(app, nas), logger).also { client = it }
        dsm.login(account.trim(), password, "dsm-client spike ${Build.MODEL}", otp.trim().ifEmpty { null })
        password = ""
        otp = ""
        otpAsked = false
        loggedIn = true
        val page = dsm.listAlbums(0u, PAGE)
        albums.clear()
        albums.addAll(page.albums)
        albumTotal = page.total.toInt()
        "session opened, ${page.total} albums"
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
        try {
            player.setMediaItem(MediaItem.fromUri(client!!.streamUrl(song.id)))
        } catch (e: DsmException) {
            add("play: ${e::class.simpleName}")
            return
        }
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

    fun cancel() = job?.cancel()

    override fun onCleared() {
        player.release()
        client?.close()
    }

    private companion object {
        val PAGE = 100u
    }
}

@Composable
private fun SpikeScreen(m: SpikeModel) {
    BackHandler(enabled = m.album != null) { m.album = null }
    LazyColumn(
        Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Text("dsm-client spike (step 1b)", Modifier.padding(top = 16.dp)) }
        if (!m.loggedIn) item { LoginForm(m) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!m.loggedIn) {
                    Button(enabled = m.job == null && m.password.isNotEmpty(), onClick = { m.login() }) { Text("Log in") }
                }
                if (m.job != null) OutlinedButton(onClick = { m.cancel() }) { Text("Cancel") }
                if (m.playing != null) Button(onClick = { m.stop() }) { Text("Stop") }
                if (m.album != null) OutlinedButton(onClick = { m.album = null }) { Text("Albums") }
            }
        }
        items(m.lines.take(if (m.loggedIn) 6 else 40)) {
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
        Field("Password (not stored)", m.password, KeyboardType.Password) { m.password = it }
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
