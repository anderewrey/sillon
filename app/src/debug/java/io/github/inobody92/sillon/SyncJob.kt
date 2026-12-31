package io.github.inobody92.sillon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Runs [ScanSync] with the screen off, on a network without a limit unless the user says otherwise: Android stops it when that network goes, and
 * starts it again later. When the user starts it, Android 14 and later let it run as long as it takes, with a
 * notification. Otherwise it goes on by turns of about ten minutes.
 */
class SyncJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var sync: ScanSync? = null
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        SpikeLog.init(applicationContext)
        stopped = false
        show(params)
        thread(name = "nas-sync-job") {
            val end = try {
                work()
            } catch (e: Exception) {
                SpikeLog.add("sync: ${e::class.simpleName}")
                ScanSync.End.FAILED
            }
            NasLibrary.sync = null
            sync = null
            NasLibrary.lastEnd = end
            main.removeCallbacksAndMessages(null)
            if (!stopped) jobFinished(params, end == ScanSync.End.FAILED)
        }
        return true
    }

    private fun work(): ScanSync.End {
        val app = applicationContext
        val store = NasLibrary.store(app) ?: return ScanSync.End.STOPPED
        if (NasLibrary.catalog(app) == null) runBlocking { NasLibrary.update(app) }
        val songs = NasLibrary.catalog(app)?.files ?: return ScanSync.End.STOPPED
        val sync = ScanSync(
            store, limit = { NasLibrary.limit(app) }, log = SpikeLog::add,
            busy = { SystemClock.elapsedRealtime() - SharedNas.readAt < QUIET_MS },
        ) { song, from, to ->
            try {
                fetchRange(SharedNas.http, runBlocking { SharedNas.open(app) }.streamUrl(song), from, to)
            } catch (e: IOException) {
                // Another address, or another session.
                val dsm = runBlocking { SharedNas.open(app).also { it.checkSession() } }
                fetchRange(SharedNas.http, dsm.streamUrl(song), from, to)
            }
        }
        this.sync = sync
        NasLibrary.sync = sync
        if (stopped) sync.stop()
        val start = SystemClock.elapsedRealtime()
        val before = songs.count(store::wants)
        val used = store.used
        SpikeLog.add("sync: starts, $before of ${songs.size} songs to prepare")
        val end = sync.run(songs)
        val done = before - songs.count(store::wants)
        SpikeLog.add("sync: $end, $done songs in ${(SystemClock.elapsedRealtime() - start) / 1000} s, ${(store.used - used) / 1_000_000} MB more on the phone")
        return end
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        sync?.stop()
        main.removeCallbacksAndMessages(null)
        val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.stopReason else 0
        SpikeLog.add("sync: stopped by Android, reason $reason")
        val byUser = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && reason == JobParameters.STOP_REASON_USER
        if (byUser) NasLibrary.Sync(this).on = false
        return NasLibrary.Sync(this).on
    }

    /** Android asks for it when the user started the job. */
    private fun show(params: JobParameters) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !params.isUserInitiatedJob) return
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.sync_channel), NotificationManager.IMPORTANCE_LOW))
        val store = NasLibrary.store(this)
        val songs = NasLibrary.catalog(this)?.files.orEmpty()
        val open = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.sync_channel))
            .setContentText(getString(if (sync?.waiting == true) R.string.sync_waiting else R.string.sync_running))
            .setProgress(songs.size, if (store == null) 0 else songs.count { !store.wants(it) }, songs.isEmpty())
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
        setNotification(params, NOTIFICATION, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        main.postDelayed({ if (!stopped) show(params) }, SHOW_MS)
    }

    companion object {
        private const val JOB = 1_000_001 // Far from those of WorkManager.
        private const val NOTIFICATION = 1002
        private const val CHANNEL = "nas_sync"
        private const val SHOW_MS = 5000L
        private const val QUIET_MS = 15_000L

        /** [shown] when the user asked for it on the screen: only then does Android allow the long form. */
        fun start(context: Context, shown: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (NasLibrary.sync != null || !shown && scheduler.getPendingJob(JOB) != null) return
            val catalog = NasLibrary.catalog(context)
            val store = NasLibrary.store(context) ?: return
            val left = catalog?.files?.count(store::wants)
            if (left == 0) return
            NasLibrary.lastEnd = null
            fun job() = JobInfo.Builder(JOB, ComponentName(context, SyncJob::class.java))
            val wifiOnly = NasLibrary.Sync(context).wifiOnly
            if (shown && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .apply { if (wifiOnly) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
                val bytes = ScanSync.estimate(left ?: 1000, store.used, NasLibrary.limit(context))
                val asked = runCatching {
                    scheduler.schedule(job().setUserInitiated(true).setRequiredNetwork(network).setEstimatedNetworkBytes(bytes, 0).build())
                }
                if (asked.getOrNull() == JobScheduler.RESULT_SUCCESS) return
                SpikeLog.add("sync: Android refuses the long form, ${asked.exceptionOrNull()?.let { it::class.simpleName }.orEmpty()}")
            }
            scheduler.schedule(job().setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY).build())
        }

        fun cancel(context: Context) {
            NasLibrary.sync?.stop()
            context.getSystemService(JobScheduler::class.java).cancel(JOB)
        }
    }
}
