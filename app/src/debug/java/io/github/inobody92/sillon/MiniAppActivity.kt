package io.github.inobody92.sillon

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * The mini-app in three screens: Home (login and preparation), Explore (check what the NAS holds and what the players get),
 * Settings. To check and to choose, never to listen: that is the player's work.
 */
class MiniAppActivity : Activity() {
    private val scope = MainScope()
    private var job: Job? = null
    private var watch: Job? = null
    private var loggedIn = false
    private var tab = 0

    private val prefs by lazy { getSharedPreferences("dsm_spike", Context.MODE_PRIVATE) } // Shared with the spike screen.
    private val home by lazy { column() }
    private val explore by lazy { FrameLayout(this) }
    private val settings by lazy { column() }
    private val screens by lazy { listOf(scroll(home), explore, scroll(settings)) }
    private val tabs = mutableListOf<Button>()

    private val status by lazy { text("") }
    private val form by lazy { column(0) }
    private val nas by lazy { field(R.string.mini_nas, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) }
    private val account by lazy { field(R.string.mini_account, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, View.AUTOFILL_HINT_USERNAME) }
    private val password by lazy { field(R.string.mini_password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, View.AUTOFILL_HINT_PASSWORD) }
    private val otp by lazy { field(R.string.mini_otp, InputType.TYPE_CLASS_NUMBER, "2faAppOTPCode").apply { visibility = View.GONE } }
    private val action by lazy { button { if (job != null) job?.cancel() else login() } }
    private val retry by lazy { button(R.string.mini_retry) { resume() } }

    private val sync by lazy { column(0) }
    private val percent by lazy { title("") }
    private val bar by lazy { ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal) }
    private val space by lazy { text("") }
    private val about by lazy { text("") }
    private val prepare by lazy { button { prepare() } }
    private var state: NasLibrary.State? = null

    private val limit by lazy { button { chooseLimit() } }
    private val logout by lazy { button(R.string.mini_log_out) { logout() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SpikeLog.init(applicationContext)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true }
        val pages = FrameLayout(this).apply { screens.forEach(::addView) }
        root.addView(pages, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val row = LinearLayout(this)
        listOf(R.string.mini_home, R.string.mini_explore, R.string.mini_settings).forEachIndexed { index, name ->
            val button = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                setText(name)
                setOnClickListener { choose(index) }
            }
            tabs += button
            row.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(row)
        setContentView(root)

        listOf(nas, account, password, otp).forEach(form::addView)
        listOf(percent, bar, space, about, prepare).forEach(sync::addView)
        listOf(title(getString(R.string.mini_name)), status, form, action, retry, sync).forEach(home::addView)
        about.setTextIsSelectable(false)
        val wifi = CheckBox(this).apply {
            setText(R.string.mini_wifi)
            isChecked = NasLibrary.Sync(context).wifiOnly
            minHeight = dp(48)
            setOnCheckedChangeListener { _, on -> wifiOnly(on) }
        }
        listOf(title(getString(R.string.mini_settings)), limit, wifi, button(R.string.mini_log) { saveLog() }, logout).forEach(settings::addView)

        nas.setText(SharedNas.saved(this))
        account.setText(prefs.getString("account", null).orEmpty())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        choose(savedInstanceState?.getInt("tab") ?: 0)
        if (nas.text.isEmpty()) show(getString(R.string.mini_logged_out)) else resume()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
    }

    override fun onStart() {
        super.onStart()
        watch = scope.launch {
            while (true) {
                showSync()
                delay(1000)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        watch?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        // The client stays: a player may be reading from the NAS.
        scope.cancel()
    }

    @Deprecated("Android 12 and older")
    override fun onBackPressed() = back()

    private fun back() {
        if (tab == 1 && (explore.getChildAt(0) as? ExploreView)?.back() == true) return
        if (tab != 0) choose(0) else finish()
    }

    private fun choose(index: Int) {
        tab = index
        screens.forEachIndexed { at, view -> view.visibility = if (at == index) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { at, button ->
            button.setTypeface(null, if (at == index) Typeface.BOLD else Typeface.NORMAL)
            button.isSelected = at == index
            button.alpha = if (at == index) 1f else 0.6f
        }
        if (index == 1) showExplore()
    }

    private fun showExplore() {
        if (loggedIn && explore.getChildAt(0) is ExploreView) return
        explore.removeAllViews()
        explore.addView(if (loggedIn) ExploreView(this, scope) else text(getString(R.string.mini_log_in_first)).apply { setPadding(dp(16), dp(16), dp(16), dp(16)) })
    }

    // -- Home

    private fun resume() = start("resume") {
        try {
            connected(SharedNas.open(this))
        } catch (e: IOException) {
            show(getString(R.string.mini_logged_out))
        }
    }

    private fun login() {
        val typed = nas.text.toString().trim()
        val name = account.text.toString().trim()
        val secret = password.text.toString()
        val code = otp.text.toString().trim().ifEmpty { null }
        if (typed.isEmpty() || name.isEmpty() || secret.isEmpty()) return
        start("login") {
            // Another account may see other songs.
            if (prefs.getString("nas", null) != typed || prefs.getString("account", null) != name) NasLibrary.forget(this)
            prefs.edit().putString("nas", typed).putString("account", name).apply()
            val dsm = SharedNas.connect(this, typed)
            dsm.login(name, secret, "dsm-client spike ${Build.MODEL}", code, true)
            password.text.clear()
            otp.text.clear()
            otp.visibility = View.GONE
            connected(dsm)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
    }

    private fun logout() = start("logout") {
        SharedNas.client?.logout()
        ShareService.stop(this)
        NasLibrary.Sync(this).on = false
        NasLibrary.forget(this)
        loggedIn = false
        choose(0)
        show(getString(R.string.mini_logged_out))
    }

    private fun connected(dsm: DsmClient) {
        loggedIn = true
        // Now that a screen is shown: Android refuses it later.
        ShareService.start(this)
        NasLibrary.refresh(this)
        if (NasLibrary.Sync(this).on) scope.launch(Dispatchers.Default) { SyncJob.start(this@MiniAppActivity, shown = true) }
        show(getString(R.string.mini_connected, SharedNas.saved(this), dsm.route()))
        if (tab == 1) showExplore()
    }

    private fun start(name: String, work: suspend () -> Unit) {
        if (job != null) return
        job = scope.launch {
            show(getString(R.string.mini_connecting))
            var failed: String? = null
            try {
                work()
            } catch (e: CancellationException) {
                failed = getString(R.string.mini_logged_out)
            } catch (e: Exception) {
                SpikeLog.add("$name: ${e::class.simpleName} ${(e as? DsmException)?.message.orEmpty()}")
                failed = explain(e)
            }
            job = null
            show(failed ?: status.text, canRetry = failed != null && name == "resume")
        }
        show(status.text)
    }

    private fun show(message: CharSequence, canRetry: Boolean = false) {
        status.text = message
        val busy = job != null
        form.visibility = if (loggedIn) View.GONE else View.VISIBLE
        for (field in listOf(nas, account, password, otp)) field.isEnabled = !busy
        action.visibility = if (loggedIn && !busy) View.GONE else View.VISIBLE
        action.setText(if (busy) R.string.mini_cancel else R.string.mini_log_in)
        retry.visibility = if (canRetry) View.VISIBLE else View.GONE
        logout.visibility = if (loggedIn && !busy) View.VISIBLE else View.GONE
    }

    private fun explain(e: Exception): String = when (e) {
        is DsmException.OtpRequired, is DsmException.OtpRejected -> {
            otp.visibility = View.VISIBLE
            otp.text.clear()
            otp.requestFocus()
            getString(R.string.mini_otp_needed)
        }
        is DsmException.Network -> getString(R.string.mini_no_nas)
        is DsmException.InvalidCredentials -> getString(R.string.mini_wrong)
        is DsmException.LoginRequired -> getString(R.string.mini_logged_out)
        else -> getString(R.string.mini_failed, e::class.simpleName)
    }

    private suspend fun showSync() {
        sync.visibility = if (loggedIn) View.VISIBLE else View.GONE
        limit.text = getString(R.string.sync_limit, NasLibrary.Sync(this).limitGb)
        if (!loggedIn) return
        val now = withContext(Dispatchers.Default) { NasLibrary.state(this@MiniAppActivity) }
        state = now
        val done = if (now.songs == 0) 0 else ((now.songs - now.left) * 100L / now.songs).toInt()
        percent.text = getString(R.string.mini_percent, done)
        bar.progress = done
        bar.isIndeterminate = now.songs == 0
        space.text = getString(R.string.mini_space, Formatter.formatShortFileSize(this, now.used), Formatter.formatShortFileSize(this, now.limit))
        if (about.text.toString() != now.text) about.text = now.text
        prepare.setText(if (going(now)) R.string.sync_stop else if (now.left == 0) R.string.sync_again else R.string.sync_start)
        prepare.isEnabled = now.songs > 0
    }

    /** Running, or to go on by itself. */
    private fun going(now: NasLibrary.State) = now.running ||
        NasLibrary.Sync(this).on && now.left > 0 && NasLibrary.lastEnd.let { it == null || it == ScanSync.End.FAILED }

    private fun prepare() {
        val now = state ?: return
        val choice = NasLibrary.Sync(this)
        if (going(now)) {
            choice.on = false
            SyncJob.cancel(this)
        } else {
            if (now.left == 0) NasLibrary.store(this)?.forgetScans()
            choice.on = true
            SyncJob.start(this, shown = true)
        }
        scope.launch { showSync() }
    }

    // -- Settings

    private fun chooseLimit() {
        val choice = NasLibrary.Sync(this)
        AlertDialog.Builder(this)
            .setTitle(R.string.sync_limit_title)
            .setSingleChoiceItems(NasLibrary.limits.map { getString(R.string.sync_gb, it) }.toTypedArray(), NasLibrary.limits.indexOf(choice.limitGb)) { dialog, which ->
                choice.limitGb = NasLibrary.limits[which]
                dialog.dismiss()
                scope.launch { showSync() }
            }
            .show()
    }

    /** A sync under way keeps the network it was started for: started again. */
    private fun wifiOnly(on: Boolean) {
        val choice = NasLibrary.Sync(this)
        choice.wifiOnly = on
        if (!choice.on || !loggedIn) return
        SyncJob.cancel(this)
        scope.launch {
            while (NasLibrary.sync != null) delay(100)
            if (choice.on) SyncJob.start(this@MiniAppActivity, shown = true)
        }
    }

    private fun saveLog() {
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { SpikeLog.saveToDownloads(this@MiniAppActivity) } }
            val text = saved.fold({ getString(R.string.mini_saved, it) }, { getString(R.string.mini_not_saved, it.message) })
            android.widget.Toast.makeText(this@MiniAppActivity, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // -- Views

    private fun column(margin: Int = 16) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(margin), dp(margin), dp(margin), dp(margin))
    }

    private fun scroll(view: View) = ScrollView(this).apply { addView(view) }

    private fun text(text: String) = TextView(this).apply {
        this.text = text
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun title(text: String) = text(text).apply {
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(name: Int? = null, work: () -> Unit) = Button(this).apply {
        name?.let(::setText)
        setOnClickListener { work() }
    }

    private fun field(name: Int, type: Int, fill: String? = null) = EditText(this).apply {
        setHint(name)
        inputType = type
        minHeight = dp(48)
        if (fill != null) setAutofillHints(fill)
    }

    private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()
}
