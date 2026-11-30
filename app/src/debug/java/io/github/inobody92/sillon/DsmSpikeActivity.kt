package io.github.inobody92.sillon

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.anderewrey.dsmclient.DsmAndroid
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.LogLevel
import io.github.anderewrey.dsmclient.Logger
import io.github.inobody92.sillon.ui.SillonTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * dsm-client spike, step 1a (debug builds only): calls DsmClient.discover() through UniFFI and
 * shows timings, results and the library's log lines (with the thread they come from).
 * To test cancellation, use an address that does not answer and press Cancel.
 */
class DsmSpikeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SillonTheme(dark = isSystemInDarkTheme()) {
                Surface(Modifier.fillMaxSize()) { SpikeScreen() }
            }
        }
    }
}

/** Loads the native library and initializes the certificate verifier once per process. */
private object SpikeInit {
    @Volatile var initMs: Double? = null

    @Synchronized
    fun ensure(context: Context): Double {
        initMs?.let { return it }
        val start = SystemClock.elapsedRealtimeNanos()
        DsmAndroid.init(context.applicationContext) // System.loadLibrary + JNI init
        val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        initMs = ms
        return ms
    }
}

@Composable
private fun SpikeScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("dsm_spike", Context.MODE_PRIVATE) }
    var url by remember { mutableStateOf(prefs.getString("url", "https://") ?: "https://") }
    val lines = remember { mutableStateListOf<String>() }
    var job by remember { mutableStateOf<Job?>(null) }
    var runs by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val main = remember { Handler(Looper.getMainLooper()) }

    fun add(line: String) = main.post { lines.add(0, line) }

    val logger = remember {
        object : Logger {
            override fun log(level: LogLevel, message: String) {
                add("[rust ${level.name.lowercase()} @${Thread.currentThread().name}] $message")
            }
        }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("dsm-client spike (step 1a)")
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("NAS URL (https://host:port)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = job == null, onClick = {
                prefs.edit().putString("url", url).apply()
                runs += 1
                val run = runs
                job = scope.launch {
                    try {
                        val init = SpikeInit.ensure(context)
                        add("#$run init (load + JNI): %.1f ms".format(init))
                        val t0 = SystemClock.elapsedRealtimeNanos()
                        val client = DsmClient(url.trim(), logger)
                        val t1 = SystemClock.elapsedRealtimeNanos()
                        val summary = client.discover()
                        val t2 = SystemClock.elapsedRealtimeNanos()
                        add(
                            "#$run discover OK in %.1f ms (client %.1f ms): %d APIs, Auth max v%s, %d Audio Station APIs"
                                .format(
                                    (t2 - t1) / 1e6, (t1 - t0) / 1e6, summary.apiCount.toInt(),
                                    summary.authMaxVersion?.toString() ?: "-",
                                    summary.audioStationApiCount.toInt(),
                                ),
                        )
                        client.close()
                    } catch (e: CancellationException) {
                        add("#$run cancelled on the Kotlin side")
                        throw e
                    } catch (e: DsmException) {
                        add("#$run ${e::class.simpleName}: ${e.message}")
                    } catch (e: Throwable) {
                        add("#$run unexpected ${e::class.qualifiedName}: ${e.message}")
                    } finally {
                        job = null
                    }
                }
            }) { Text("Discover") }
            OutlinedButton(enabled = job != null, onClick = { job?.cancel() }) { Text("Cancel") }
            OutlinedButton(onClick = { lines.clear() }) { Text("Clear") }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(lines) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        }
    }
}
