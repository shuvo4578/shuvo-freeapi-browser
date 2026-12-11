package com.freeapi.browser

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val app: App
        get() = application as App

    private enum class ServerPhase { STOPPED, STARTING, RUNNING, STOPPING }

    private lateinit var serverState: TextView
    private lateinit var statusIndicator: View
    private lateinit var serverUrl: TextView
    private lateinit var apiKeyView: TextView
    private lateinit var accountLog: TextView
    private lateinit var accountLogScroll: ScrollView
    private lateinit var profileCount: TextView
    private lateinit var loginCount: TextView
    private lateinit var readyCount: TextView
    private lateinit var requestStats: TextView
    private lateinit var serverError: TextView
    private lateinit var serverToggle: Button
    private lateinit var emptyProfiles: TextView
    private lateinit var profileList: RecyclerView
    private lateinit var adapter: ProfileAdapter

    private var phase = ServerPhase.STOPPED
    private var phaseChangedAt = 0L
    private var profileSignature: String? = null
    private var logSignature: String? = null
    private val modelTester = Executors.newSingleThreadExecutor()

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            refreshProfiles()
            refreshAccountLog()
            syncServerPhase()
            updateDashboard()
            refreshHandler.postDelayed(this, REFRESH_MS)
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { startApiService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        serverState = findViewById(R.id.serverState)
        statusIndicator = findViewById(R.id.statusIndicator)
        serverUrl = findViewById(R.id.serverUrl)
        apiKeyView = findViewById(R.id.apiKey)
        accountLog = findViewById(R.id.accountLog)
        accountLogScroll = findViewById(R.id.accountLogScroll)
        profileCount = findViewById(R.id.profileCount)
        loginCount = findViewById(R.id.loginCount)
        readyCount = findViewById(R.id.readyCount)
        requestStats = findViewById(R.id.requestStats)
        serverError = findViewById(R.id.serverError)
        serverToggle = findViewById(R.id.serverToggle)
        emptyProfiles = findViewById(R.id.emptyProfiles)
        profileList = findViewById(R.id.profileList)

        adapter = ProfileAdapter(
            status = { profile -> profileStatus(profile) },
            onOpen = { profile -> openProfile(profile) },
            onRename = ::renameProfile,
            onDelete = ::confirmDeleteProfile,
            onToggleEnabled = ::setProfileEnabled,
        )
        profileList.layoutManager = LinearLayoutManager(this)
        profileList.adapter = adapter
        refreshProfiles()

        serverUrl.text = "http://127.0.0.1:${ServerState.PORT}/v1"
        apiKeyView.text = app.apiKey
        findViewById<Button>(R.id.copyUrl).setOnClickListener {
            copyToClipboard("API URL", serverUrl.text.toString(), R.string.url_copied)
        }
        findViewById<Button>(R.id.copyApiKey).setOnClickListener {
            copyToClipboard("API key", app.apiKey, R.string.api_key_copied)
        }
        findViewById<Button>(R.id.showModels).setOnClickListener { showModelsDialog() }
        serverToggle.setOnClickListener { onToggleServer() }
        findViewById<Button>(R.id.addProfile).setOnClickListener { addProfile() }
        phase = if (ServerState.running) ServerPhase.RUNNING else ServerPhase.STOPPED
        updateDashboard()
    }

    override fun onResume() {
        super.onResume()
        refreshHandler.removeCallbacks(refreshTask)
        refreshHandler.post(refreshTask)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshTask)
        super.onPause()
    }

    override fun onDestroy() {
        modelTester.shutdownNow()
        super.onDestroy()
    }

    private fun refreshAccountLog() {
        if (!::accountLog.isInitialized) return
        val events = ServerState.recentAccountEvents()
        val signature = events.joinToString("|") { "${it.time}:${it.account}:${it.stage}:${it.detail}" }
        if (signature == logSignature) return
        logSignature = signature
        accountLog.text = if (events.isEmpty()) {
            getString(R.string.account_log_empty)
        } else {
            events.joinToString("\n") { "${it.time}  ${it.account}  ${it.stage}" }
        }
        accountLogScroll.post { accountLogScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyToClipboard(label: String, value: String, messageRes: Int) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        notify(getString(messageRes))
    }

    private fun showModelsDialog() {
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }
        val scroll = ScrollView(this).apply { addView(rows) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.models_title)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        PromptBuilder.BASE_MODELS.forEach { base ->
            rows.addView(TextView(this).apply {
                text = base
                textSize = 16f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(0, 12, 0, 4)
            })
            PromptBuilder.EFFORT_LEVELS.forEach { effort ->
                val model = "$base-$effort"
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, 4, 0, 8)
                }
                val controls = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val name = TextView(this).apply {
                    text = model
                    textSize = 13f
                    typeface = Typeface.MONOSPACE
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val copy = Button(this).apply {
                    text = getString(R.string.copy)
                    minWidth = 0
                    setOnClickListener { copyToClipboard("Model", model, R.string.model_copied) }
                }
                val test = Button(this).apply {
                    id = View.generateViewId()
                    text = getString(R.string.test)
                    minWidth = 0
                    setOnClickListener { testModel(model, row, dialog, this) }
                }
                controls.addView(name)
                controls.addView(copy)
                controls.addView(test)
                row.addView(controls)
                rows.addView(row)
            }
        }
        dialog.show()
    }

    private fun testModel(model: String, row: LinearLayout, dialog: AlertDialog, button: Button) {
        val status = TextView(this).apply {
            text = "Requesting…"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_pending))
            textSize = 12f
        }
        if (row.childCount > 1) row.removeViewAt(1)
        row.addView(status)
        button.isEnabled = false
        modelTester.execute {
            val result = runCatching {
                val target = PromptBuilder.resolveModel(model)
                app.browserBridge.warm(app.profiles.all())
                ChatRouter(app.profiles, app.browserBridge).complete(
                    "Reply with OK.",
                    target.alias,
                    target.claudeModel,
                    target.effort,
                )
            }
            runOnUiThread {
                if (dialog.isShowing) {
                    val success = result.getOrNull()
                    if (success != null) {
                        val reported = success.responseModel
                        val matches = reported == null || reported == success.claudeModel
                        status.text = if (reported == null) {
                            "Sent: ${success.claudeModel} · response model not reported"
                        } else {
                            "Response model: $reported${if (matches) "" else " · mismatch"}"
                        }
                        status.setTextColor(
                            ContextCompat.getColor(
                                this,
                                when {
                                    reported != null && !matches -> R.color.status_error
                                    reported == null -> R.color.status_pending
                                    else -> R.color.status_running
                                },
                            ),
                        )
                    } else {
                        status.text = "Failed: ${result.exceptionOrNull()?.message ?: "request failed"}"
                        status.setTextColor(ContextCompat.getColor(this, R.color.status_error))
                    }
                    button.isEnabled = true
                }
            }
        }
    }

    private fun refreshProfiles() {
        if (!::adapter.isInitialized) return
        val profiles = app.profiles.all()
        emptyProfiles.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
        val signature = profiles.joinToString("|") { profile ->
            "${profile.id}:${profile.name}:${profile.email}:${profile.claudeLoggedIn}:${profile.enabled}:${app.browserBridge.status(profile.id).loginVerified}:${profileStatus(profile)}"
        }
        if (signature == profileSignature) return
        profileSignature = signature
        adapter.submit(profiles)
    }

    private fun updateDashboard() {
        if (!::serverState.isInitialized) return
        // The hidden Claude page is the authority on login state. If it has
        // verified a different state, correct the saved flag so the dashboard
        // and routing stop showing a stale value.
        syncLoginFromBridges()
        val profiles = app.profiles.all()
        val active = profiles.count { it.claudeLoggedIn && it.enabled }
        val ready = profiles.count { it.enabled && app.browserBridge.status(it.id).connected }

        serverState.text = when (phase) {
            ServerPhase.STOPPED -> "Server stopped"
            ServerPhase.STARTING -> "Starting server…"
            ServerPhase.RUNNING -> "Server running"
            ServerPhase.STOPPING -> "Stopping server…"
        }
        statusIndicator.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                when (phase) {
                    ServerPhase.RUNNING -> R.color.status_running
                    ServerPhase.STARTING, ServerPhase.STOPPING -> R.color.status_pending
                    ServerPhase.STOPPED -> R.color.status_stopped
                },
            ),
        )

        serverToggle.text = when (phase) {
            ServerPhase.STOPPED -> getString(R.string.start_server)
            ServerPhase.STARTING -> getString(R.string.starting_server)
            ServerPhase.RUNNING -> getString(R.string.stop_server)
            ServerPhase.STOPPING -> getString(R.string.stopping_server)
        }
        serverToggle.isEnabled = phase == ServerPhase.STOPPED || phase == ServerPhase.RUNNING
        serverToggle.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                if (phase == ServerPhase.RUNNING) R.color.button_stop else R.color.button_start,
            ),
        )

        profileCount.text = profiles.size.toString()
        loginCount.text = active.toString()
        readyCount.text = ready.toString()
        requestStats.text = buildString {
            append("${ServerState.successRequests.get()} ok · ")
            append("${ServerState.failedRequests.get()} failed · ")
            append("next account #${ServerState.rotationIndex.get() + 1}")
        }

        val error = ServerState.lastError
        if (error.isNullOrBlank()) {
            serverError.visibility = View.GONE
        } else {
            serverError.text = error
            serverError.visibility = View.VISIBLE
        }
    }

    private fun syncLoginFromBridges() {
        for (profile in app.profiles.all()) {
            val bridge = app.browserBridge.status(profile.id)
            if (bridge.connected && bridge.loginVerified && bridge.signedIn != profile.claudeLoggedIn) {
                app.profiles.setClaudeLoginStatus(profile.id, bridge.signedIn)
            }
        }
    }

    /** Moves the dashboard between stopped, starting, running and stopping. */
    private fun syncServerPhase() {
        val running = ServerState.running
        val elapsed = SystemClock.elapsedRealtime() - phaseChangedAt
        when (phase) {
            ServerPhase.STARTING -> when {
                running -> changePhase(ServerPhase.RUNNING, "API server running")
                ServerState.lastError != null ->
                    changePhase(ServerPhase.STOPPED, ServerState.lastError)
                elapsed > START_TIMEOUT_MS -> changePhase(
                    ServerPhase.STOPPED,
                    "Server did not start. Port ${ServerState.PORT} may be busy.",
                )
            }
            ServerPhase.STOPPING -> when {
                !running -> changePhase(ServerPhase.STOPPED, "API server stopped")
                elapsed > STOP_TIMEOUT_MS -> changePhase(ServerPhase.RUNNING, "Server is still running")
            }
            ServerPhase.RUNNING -> if (!running) changePhase(ServerPhase.STOPPED)
            ServerPhase.STOPPED -> if (running) changePhase(ServerPhase.RUNNING)
        }
    }

    private fun changePhase(next: ServerPhase, message: String? = null) {
        phase = next
        phaseChangedAt = SystemClock.elapsedRealtime()
        updateDashboard()
        if (message != null) notify(message)
    }

    private fun setProfileEnabled(profile: Profile, enabled: Boolean) {
        app.profiles.setEnabled(profile.id, enabled)
        if (enabled) ServerState.clearCooldown(profile.id)
        refreshProfiles()
        updateDashboard()
        notify(if (enabled) "Account turned on" else "Account turned off")
    }

    private fun profileStatus(profile: Profile): String {
        if (!profile.enabled) {
            return if (profile.claudeLoggedIn) {
                "Off · not used by the API"
            } else {
                "Off · Claude not logged in"
            }
        }
        val bridge = app.browserBridge.status(profile.id)
        val cooldown = ServerState.cooldownRemaining(profile.id)
        return buildString {
            when {
                !profile.claudeLoggedIn && bridge.sessionStarted && !bridge.loginVerified ->
                    append("Claude: checking sign-in…")
                !profile.claudeLoggedIn -> append("Claude: not logged in")
                cooldown > 0 -> append("Claude: rate limited · ${cooldown / 1000}s left")
                bridge.connected && bridge.signedIn -> append("Claude: ready")
                bridge.sessionStarted && !bridge.signedIn -> append("Claude: page needs sign-in")
                bridge.sessionStarted -> append("Claude: starting browser page")
                else -> append("Claude: logged in · bridge idle")
            }
            bridge.error?.let { append(" · ${it.take(80)}") }
        }
    }

    private fun onToggleServer() {
        when (phase) {
            ServerPhase.STOPPED -> requestServerStart()
            ServerPhase.RUNNING -> stopApiService()
            ServerPhase.STARTING, ServerPhase.STOPPING -> Unit
        }
    }

    private fun requestServerStart() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startApiService()
        }
    }

    private fun startApiService() {
        if (phase != ServerPhase.STOPPED) return
        ServerState.lastError = null
        changePhase(ServerPhase.STARTING)
        notify("Starting API server…")
        try {
            ContextCompat.startForegroundService(this, Intent(this, ApiService::class.java))
        } catch (error: Exception) {
            ServerState.lastError = error.localizedMessage
            changePhase(ServerPhase.STOPPED)
            notify("Could not start the server: ${error.localizedMessage}")
        }
    }

    private fun stopApiService() {
        if (phase != ServerPhase.RUNNING) return
        changePhase(ServerPhase.STOPPING)
        notify("Stopping API server…")
        stopService(Intent(this, ApiService::class.java))
    }

    /** Small toast that always appears in the top-end corner of the screen. */
    private fun notify(message: String) = UiToast.show(this, message)

    private fun addProfile() {
        val input = EditText(this).apply {
            hint = getString(R.string.profile_name_hint)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Add browser profile")
            .setMessage("First sign in with Google. The Gmail address becomes the profile name. After that open Claude and sign in with the same Google account.")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val profile = app.profiles.create(input.text.toString())
                refreshProfiles()
                notify("Profile added")
                openProfile(profile, "https://accounts.google.com/")
            }
            .show()
    }

    private fun openProfile(profile: Profile, url: String? = null) {
        val target = url ?: when {
            profile.email == null -> "https://accounts.google.com/"
            !profile.claudeLoggedIn -> "https://claude.ai/new"
            else -> profile.lastUrl ?: "https://claude.ai/new"
        }
        val intent = Intent(this, BrowserActivity::class.java)
            .putExtra(BrowserActivity.EXTRA_PROFILE_ID, profile.id)
            .putExtra(BrowserActivity.EXTRA_INITIAL_URL, target)
        // Reuse the existing browser window so the current page survives.
        if (BrowserActivity.runningProfileId() != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        startActivity(intent)
    }

    private fun renameProfile(profile: Profile) {
        val input = EditText(this).apply {
            setSingleLine(true)
            setText(profile.name)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename profile")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    app.profiles.update(profile.copy(name = name))
                    refreshProfiles()
                    updateDashboard()
                    notify("Profile renamed")
                }
            }
            .show()
    }

    private fun confirmDeleteProfile(profile: Profile) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${profile.name}?")
            .setMessage("এই profile-এর browser login ও saved data মুছে যাবে।")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                app.browserBridge.closeProfile(profile.id)
                app.profiles.delete(profile.id)
                app.sessions.delete(profile.id)
                app.runtime.storageController.clearDataForSessionContext(profile.id)
                ServerState.clearCooldown(profile.id)
                refreshProfiles()
                updateDashboard()
                notify("Profile deleted")
            }
            .show()
    }

    companion object {
        private const val REFRESH_MS = 500L
        private const val START_TIMEOUT_MS = 20_000L
        private const val STOP_TIMEOUT_MS = 10_000L
    }
}

private class ProfileAdapter(
    private val status: (Profile) -> String,
    private val onOpen: (Profile) -> Unit,
    private val onRename: (Profile) -> Unit,
    private val onDelete: (Profile) -> Unit,
    private val onToggleEnabled: (Profile, Boolean) -> Unit,
) : RecyclerView.Adapter<ProfileAdapter.ProfileViewHolder>() {

    private var profiles: List<Profile> = emptyList()

    fun submit(items: List<Profile>) {
        val sameProfiles = items == profiles
        profiles = items
        if (sameProfiles) notifyItemRangeChanged(0, profiles.size) else notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): ProfileViewHolder {
        val view = android.view.LayoutInflater.from(parent.context)
            .inflate(R.layout.item_profile, parent, false)
        return ProfileViewHolder(view)
    }

    override fun onBindViewHolder(holder: ProfileViewHolder, position: Int) {
        holder.bind(profiles[position])
    }

    override fun getItemCount(): Int = profiles.size

    inner class ProfileViewHolder(view: android.view.View) : RecyclerView.ViewHolder(view) {
        fun bind(profile: Profile) {
            itemView.findViewById<TextView>(R.id.profileName).text = profile.email ?: profile.name
            itemView.findViewById<TextView>(R.id.profileState).text = status(profile)
            val toggle = itemView.findViewById<MaterialSwitch>(R.id.profileEnabled)
            // Binding runs on every refresh; drop the old listener before
            // restoring the saved state so it does not fire a false toggle.
            toggle.setOnCheckedChangeListener(null)
            toggle.isChecked = profile.enabled
            toggle.setOnCheckedChangeListener { _, checked -> onToggleEnabled(profile, checked) }
            itemView.findViewById<Button>(R.id.openProfile).setOnClickListener { onOpen(profile) }
            itemView.findViewById<Button>(R.id.renameProfile).setOnClickListener { onRename(profile) }
            itemView.findViewById<Button>(R.id.deleteProfile).setOnClickListener { onDelete(profile) }
        }
    }
}
