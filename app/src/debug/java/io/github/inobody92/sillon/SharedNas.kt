package io.github.inobody92.sillon

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import io.github.anderewrey.dsmclient.DsmAndroid
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.LogLevel
import io.github.anderewrey.dsmclient.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The one dsm-client of the process: the test screen and [NasDocuments] share its session. */
object SharedNas {
    @Volatile var client: DsmClient? = null
        private set
    private val opening = Mutex()
    private var watching = false

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 32 MB: the tags and covers of about 60 songs, or four songs played. */
    val blocks = BlockCache(32L * 1024 * 1024, 10 * 60_000L, SystemClock::elapsedRealtime)

    private val logger = object : Logger {
        override fun log(level: LogLevel, message: String) = SpikeLog.add("[rust ${level.name.lowercase()}] $message")
    }

    /** When a player read last, in the time of [SystemClock.elapsedRealtime]. */
    @Volatile var readAt = -3_600_000L

    /** One store per NAS, whatever its address of the day. */
    fun keyOf(nas: String) = if (isId(nas)) "quickconnect:${nas.trim().lowercase()}" else nas.trim().trimEnd('/')

    /** The NAS typed last. */
    fun saved(context: Context) = context.getSharedPreferences("dsm_spike", Context.MODE_PRIVATE).getString("nas", null).orEmpty()

    fun isId(nas: String) = nas.isNotBlank() && "." !in nas && "://" !in nas

    /** Replaces the client. No network access here. */
    @Synchronized
    fun connect(context: Context, nas: String, relayOnly: Boolean = false): DsmClient {
        val app = context.applicationContext
        SpikeLog.init(app)
        DsmAndroid.init(app)
        watchNetwork(app)
        client?.close()
        client = null
        blocks.clear()
        val secrets = KeystoreSecretStore(app, keyOf(nas))
        val dsm = if (isId(nas) && relayOnly) DsmClient.quickConnectByRelay(nas, secrets, logger) else DsmClient(nas, secrets, logger)
        return dsm.also { client = it }
    }

    /** For another app that comes first: takes up the login remembered by the test screen. */
    suspend fun open(context: Context): DsmClient = opening.withLock {
        client?.let { return it }
        val nas = saved(context)
        if (nas.isBlank()) throw IOException("log in with the DSM spike screen first")
        val dsm = connect(context, nas)
        try {
            if (dsm.resume()) return dsm
        } catch (e: Exception) {
            forget(dsm)
            throw e
        }
        forget(dsm)
        throw IOException("log in with the DSM spike screen first")
    }

    @Synchronized
    private fun forget(dsm: DsmClient) {
        if (client !== dsm) return
        client = null
        dsm.close()
    }

    /**
     * An Audio Station call as DSM answers it, with the session of dsm-client. For [FolderCapture] only.
     */
    suspend fun rawCall(dsm: DsmClient, cgi: String, params: Map<String, String>): RawResponse {
        val first = rawCallOnce(dsm, cgi, params)
        val code = first.json?.optJSONObject("error")?.optInt("code") ?: return first
        if (code !in SESSION_ERRORS) return first
        dsm.checkSession()
        return rawCallOnce(dsm, cgi, params)
    }

    private fun rawCallOnce(dsm: DsmClient, cgi: String, params: Map<String, String>): RawResponse {
        val stream = dsm.streamUrl("x").toHttpUrl()
        val url = stream.newBuilder().encodedPath("/webapi/AudioStation/$cgi.cgi").query(null).apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
            addQueryParameter("_sid", stream.queryParameter("_sid"))
        }.build()
        val start = SystemClock.elapsedRealtime()
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            val bytes = response.body!!.bytes()
            val text = bytes.decodeToString()
            return RawResponse(
                status = response.code,
                contentType = response.header("Content-Type").orEmpty(),
                size = bytes.size,
                json = if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else null,
                milliseconds = SystemClock.elapsedRealtime() - start,
            )
        }
    }

    /** For [FolderCovers] only. */
    suspend fun cover(dsm: DsmClient, method: String, id: String, bare: Boolean) = cover(dsm, mapOf("method" to method, "id" to id), bare)

    /** The cover that [of] names, or why there is none. With [bare], DSM may give an image of its own. */
    suspend fun cover(dsm: DsmClient, of: Map<String, String>, bare: Boolean): CoverReply {
        val first = coverOnce(dsm, of, bare)
        val code = if (first.bytes.size > 200) null else runCatching { JSONObject(first.bytes.decodeToString()).getJSONObject("error").getInt("code") }.getOrNull()
        if (code !in SESSION_ERRORS) return first
        dsm.checkSession()
        return coverOnce(dsm, of, bare)
    }

    private fun coverOnce(dsm: DsmClient, of: Map<String, String>, bare: Boolean): CoverReply {
        val stream = dsm.streamUrl("x").toHttpUrl()
        val url = stream.newBuilder().encodedPath("/webapi/AudioStation/cover.cgi").query(null)
            .addQueryParameter("api", "SYNO.AudioStation.Cover").addQueryParameter("version", "3")
            .apply { of.forEach { (name, value) -> addQueryParameter(name, value) } }
            .apply { if (!bare) addQueryParameter("view", "large").addQueryParameter("output_default", "false") }
            .addQueryParameter("_sid", stream.queryParameter("_sid")).build()
        http.newCall(Request.Builder().url(url).build()).execute().use {
            return CoverReply(it.code, it.header("Content-Type").orEmpty(), it.body!!.bytes())
        }
    }

    /** Wi-Fi without a limit, say: whether data may be spent on a guess. */
    fun unmetered(context: Context): Boolean = !context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    private fun watchNetwork(app: Context) {
        if (watching) return
        watching = true
        val manager = app.getSystemService(ConnectivityManager::class.java)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var known = false

            override fun onAvailable(network: Network) {
                SpikeLog.add("network: ${describe(manager.getNetworkCapabilities(network))}")
                // The first call only tells the current network. The client may be closed by now.
                if (known) runCatching { client?.networkChanged() }
                known = true
            }

            override fun onLost(network: Network) = SpikeLog.add("network: lost")
        })
    }

    private fun describe(now: NetworkCapabilities?) = listOfNotNull(
        "Wi-Fi".takeIf { now?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true },
        "mobile data".takeIf { now?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true },
        "VPN".takeIf { now?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true },
    ).joinToString(" + ").ifEmpty { "another kind" }

    private val SESSION_ERRORS = setOf(105, 106, 107, 119)
}

class RawResponse(
    val status: Int,
    val contentType: String,
    val size: Int,
    val json: JSONObject?,
    val milliseconds: Long,
) {
    /** The `data` of a success. */
    fun data(): JSONObject {
        if (json?.optBoolean("success") == true) return json.optJSONObject("data") ?: JSONObject()
        throw IOException("HTTP $status, DSM error ${json?.optJSONObject("error")?.optInt("code")}")
    }
}
