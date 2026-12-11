package com.freeapi.browser

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import java.lang.ref.WeakReference
import java.net.URLEncoder

class BrowserActivity : AppCompatActivity() {

    private val app: App
        get() = application as App

    private lateinit var profile: Profile
    private lateinit var geckoView: GeckoView
    private lateinit var urlBar: EditText
    private lateinit var reloadButton: ImageButton
    private lateinit var profileBadge: TextView
    private lateinit var progress: ProgressBar
    private lateinit var backButton: ImageButton
    private lateinit var forwardButton: ImageButton
    private lateinit var popupWindow: View
    private lateinit var popupView: GeckoView
    private lateinit var popupTitle: TextView
    private lateinit var popupProgress: ProgressBar

    private var session: GeckoSession? = null
    private var popupSession: GeckoSession? = null
    private var accountBridge: WebExtension? = null
    private var canGoBack = false
    private var canGoForward = false
    private var loading = false
    private var currentUrl: String? = null
    private var lastReportedEmail: String? = null
    private var loadErrorShown = false
    private var pendingAndroidPermission: GeckoSession.PermissionDelegate.Callback? = null

    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        pendingAndroidPermission?.let { callback ->
            if (results.values.all { it }) callback.grant() else callback.reject()
        }
        pendingAndroidPermission = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        val loaded = profileId?.let(app.profiles::get) ?: run {
            finish()
            return
        }
        profile = loaded
        lastReportedEmail = profile.email
        app.profiles.touch(profile.id)
        current = WeakReference(this)

        geckoView = findViewById(R.id.geckoView)
        urlBar = findViewById(R.id.urlBar)
        reloadButton = findViewById(R.id.reload)
        profileBadge = findViewById(R.id.profileBadge)
        progress = findViewById(R.id.progress)
        backButton = findViewById(R.id.back)
        forwardButton = findViewById(R.id.forward)
        popupWindow = findViewById(R.id.popupWindow)
        popupView = findViewById(R.id.popupView)
        popupTitle = findViewById(R.id.popupTitle)
        popupProgress = findViewById(R.id.popupProgress)

        bindToolbar()
        updateBackForward()
        onBackPressedDispatcher.addCallback(this) { handleBack() }
        openSession(intent.getStringExtra(EXTRA_INITIAL_URL))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val requestedId = intent.getStringExtra(EXTRA_PROFILE_ID) ?: return
        val requested = app.profiles.get(requestedId) ?: return
        if (requested.id == profile.id) {
            // Same profile: reuse the session, but honour a new target URL.
            intent.getStringExtra(EXTRA_INITIAL_URL)?.let { url ->
                if (url != currentUrl) load(url)
            }
            return
        }
        switchToProfile(requested)
        intent.getStringExtra(EXTRA_INITIAL_URL)?.let { load(it) }
    }

    private fun bindToolbar() {
        backButton.setOnClickListener { if (canGoBack) session?.goBack() }
        forwardButton.setOnClickListener { if (canGoForward) session?.goForward() }
        reloadButton.setOnClickListener {
            val active = session ?: return@setOnClickListener
            if (loading) active.stop() else active.reload()
        }
        findViewById<ImageButton>(R.id.home).setOnClickListener { openDashboard() }
        findViewById<ImageButton>(R.id.popupClose).setOnClickListener { closePopup() }
        findViewById<ImageButton>(R.id.more).setOnClickListener { showMenu(it) }
        findViewById<ImageButton>(R.id.tabs).setOnClickListener { showTabs() }
        profileBadge.setOnClickListener { showTabs() }

        urlBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                urlBar.setText(currentUrl ?: "")
                urlBar.selectAll()
            } else {
                urlBar.setText(displayUrl(currentUrl))
            }
        }
        urlBar.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromAddressBar()
                true
            } else {
                false
            }
        }
    }

    private fun openSession(initialUrl: String?) {
        closePopup()
        session?.let { old ->
            geckoView.releaseSession()
            old.close()
        }

        val settings = GeckoSessionSettings.Builder()
            .contextId(profile.id)
            .allowJavascript(true)
            .build()
        val created = GeckoSession(settings)
        attachDelegates(created)
        created.open(app.runtime)
        geckoView.setSession(created)
        session = created

        val startUrl = initialUrl
            ?: profile.lastUrl
            ?: "https://www.google.com/"
        currentUrl = startUrl
        urlBar.setText(displayUrl(startUrl))
        updateProfileBadge()
        connectAccountBridge(startUrl)
    }

    private fun switchToProfile(next: Profile) {
        profile = next
        app.profiles.touch(profile.id)
        lastReportedEmail = profile.email
        canGoBack = false
        canGoForward = false
        currentUrl = null
        updateBackForward()
        openSession(null)
    }

    private fun attachDelegates(created: GeckoSession, isPopup: Boolean = false) {
        created.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, value: Boolean) {
                if (isPopup) return
                canGoBack = value
                updateBackForward()
            }

            override fun onCanGoForward(session: GeckoSession, value: Boolean) {
                if (isPopup) return
                canGoForward = value
                updateBackForward()
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                if (isFinishing) return null
                if (popupSession != null) closePopup()

                val popup = GeckoSession(session.settings)
                attachDelegates(popup, isPopup = true)
                popupSession = popup
                popupView.setSession(popup)
                popupTitle.text = uri.takeIf { it.isNotBlank() }?.let { Uri.parse(it).host }
                    ?: getString(R.string.popup_title)
                popupProgress.visibility = View.VISIBLE
                popupWindow.visibility = View.VISIBLE
                android.util.Log.i(TAG, "Opening popup session for ${popupTitle.text}")
                return GeckoResult.fromValue(popup)
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                val current = url ?: return
                if (!isPopup) {
                    currentUrl = current
                    if (!urlBar.hasFocus()) urlBar.setText(displayUrl(current))
                    app.profiles.setLastUrl(profile.id, current)
                } else {
                    popupTitle.text = Uri.parse(current).host ?: current
                }
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: org.mozilla.geckoview.WebRequestError,
            ): GeckoResult<String>? {
                android.util.Log.w(TAG, "Load failed for $uri: ${error.code}")
                if (!isPopup) showLoadError(uri)
                return null
            }
        }
        created.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onProgressChange(session: GeckoSession, value: Int) {
                if (isPopup) popupProgress.progress = value else progress.progress = value
            }

            override fun onPageStart(session: GeckoSession, url: String) {
                if (isPopup) {
                    popupProgress.visibility = View.VISIBLE
                } else {
                    loading = true
                    progress.visibility = View.VISIBLE
                    updateReloadButton()
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (isPopup) {
                    popupProgress.visibility = View.GONE
                } else {
                    loading = false
                    progress.visibility = View.GONE
                    updateReloadButton()
                }
            }
        }
        created.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, pageTitle: String?) {
                if (isPopup) {
                    popupTitle.text = pageTitle?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.popup_title)
                } else {
                    title = pageTitle?.takeIf { it.isNotBlank() } ?: profile.name
                }
            }

            override fun onCloseRequest(session: GeckoSession) {
                if (isPopup && session === popupSession) closePopup()
            }
        }
        created.permissionDelegate = contentPermissionDelegate
        accountBridge?.let { extension ->
            created.webExtensionController.setMessageDelegate(extension, bridgeDelegate, NATIVE_APP)
        }
    }

    /**
     * Site permissions shared by the main session and any popup session.
     * Storage, autoplay and DRM are granted silently; notifications and tracking
     * exceptions are denied silently. Only location and unknown permissions
     * ask the user. GeckoView remembers the decision per site.
     */
    private val contentPermissionDelegate = object : GeckoSession.PermissionDelegate {
        override fun onAndroidPermissionsRequest(
            session: GeckoSession,
            permissions: Array<out String>?,
            callback: GeckoSession.PermissionDelegate.Callback,
        ) {
            requestWebsitePermissions(permissions ?: emptyArray(), callback)
        }

        override fun onContentPermissionRequest(
            session: GeckoSession,
            permission: GeckoSession.PermissionDelegate.ContentPermission,
        ): GeckoResult<Int> {
            val allowed = GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
            val denied = GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
            val result = GeckoResult<Int>()
            val silent = when (permission.permission) {
                GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE,
                GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS,
                GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
                GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE -> allowed

                GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION,
                GeckoSession.PermissionDelegate.PERMISSION_TRACKING -> denied
                else -> null
            }
            if (silent != null) {
                result.complete(silent)
                return result
            }
            if (permission.value == allowed) {
                result.complete(allowed)
                return result
            }
            runOnUiThread {
                AlertDialog.Builder(this@BrowserActivity)
                    .setTitle(getString(R.string.permission_title))
                    .setMessage(
                        getString(
                            R.string.permission_message,
                            permission.uri,
                            permissionLabel(permission.permission),
                        ),
                    )
                    .setNegativeButton(R.string.block) { _, _ -> result.complete(denied) }
                    .setPositiveButton(R.string.allow) { _, _ -> result.complete(allowed) }
                    .setOnCancelListener { result.complete(denied) }
                    .show()
            }
            return result
        }

        override fun onMediaPermissionRequest(
            session: GeckoSession,
            uri: String,
            video: Array<GeckoSession.PermissionDelegate.MediaSource>?,
            audio: Array<GeckoSession.PermissionDelegate.MediaSource>?,
            callback: GeckoSession.PermissionDelegate.MediaCallback,
        ) {
            val runtimePermissions = buildList {
                if (!video.isNullOrEmpty()) add(Manifest.permission.CAMERA)
                if (!audio.isNullOrEmpty()) add(Manifest.permission.RECORD_AUDIO)
            }
            if (runtimePermissions.isEmpty()) {
                callback.reject()
                return
            }
            val missing = runtimePermissions.filter {
                ContextCompat.checkSelfPermission(this@BrowserActivity, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                permissionRequest.launch(missing.toTypedArray())
                callback.reject()
                UiToast.show(this@BrowserActivity, "Grant the Android permission, then reload the page.")
                return
            }
            AlertDialog.Builder(this@BrowserActivity)
                .setTitle(getString(R.string.media_title))
                .setMessage(getString(R.string.media_message, uri))
                .setNegativeButton(R.string.block) { _, _ -> callback.reject() }
                .setPositiveButton(R.string.allow) { _, _ ->
                    callback.grant(video?.firstOrNull(), audio?.firstOrNull())
                }
                .setOnCancelListener { callback.reject() }
                .show()
        }
    }

    private fun load(url: String) {
        val active = session
        if (active == null) {
            openSession(url)
        } else {
            active.loadUri(url)
        }
    }

    /** Replaces the current session, which also recovers a wedged page. */
    private fun restartSession(url: String?) {
        val target = url ?: currentUrl ?: return
        openSession(target)
    }

    private fun showLoadError(failedUrl: String?) {
        runOnUiThread {
            if (isFinishing || loadErrorShown) return@runOnUiThread
            loadErrorShown = true
            AlertDialog.Builder(this@BrowserActivity)
                .setTitle(R.string.page_load_failed)
                .setMessage("Check the connection and retry. Restarting the page also clears a page that stopped responding.")
                .setPositiveButton(R.string.retry) { _, _ -> restartSession(failedUrl) }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { loadErrorShown = false }
                .show()
        }
    }

    private fun navigateFromAddressBar() {
        val raw = urlBar.text.toString().trim()
        if (raw.isBlank()) return
        val target = when {
            raw.startsWith("https://", true) || raw.startsWith("http://", true) -> raw
            raw.contains('.') && !raw.contains(' ') -> "https://$raw"
            else -> "https://www.google.com/search?q=${URLEncoder.encode(raw, "UTF-8")}"
        }
        load(target)
        urlBar.clearFocus()
        hideKeyboard()
    }

    private fun hideKeyboard() {
        val manager = getSystemService(InputMethodManager::class.java)
        manager?.hideSoftInputFromWindow(urlBar.windowToken, 0)
    }

    private fun connectAccountBridge(initialUrl: String) {
        app.withAccountBridge { extension ->
            if (isFinishing) return@withAccountBridge
            if (extension != null) {
                accountBridge = extension
                session?.webExtensionController?.setMessageDelegate(extension, bridgeDelegate, NATIVE_APP)
                popupSession?.webExtensionController?.setMessageDelegate(extension, bridgeDelegate, NATIVE_APP)
            }
            // Do not start navigation until the built-in extension is ready;
            // otherwise its identity content script can miss the first page.
            load(initialUrl)
        }
    }

    private fun closePopup() {
        popupSession?.let { popup ->
            popupView.releaseSession()
            popup.close()
        }
        popupSession = null
        popupWindow.visibility = View.GONE
    }

    private val bridgeDelegate = object : WebExtension.MessageDelegate {
        override fun onMessage(
            nativeApp: String,
            message: Any,
            sender: WebExtension.MessageSender,
        ): GeckoResult<Any>? {
            if (sender.session !== session && sender.session !== popupSession) return null
            if (!sender.isTopLevel) return null
            val payload = message as? JSONObject ?: return null
            if (payload.optString("type") != "identity") return null

            val host = payload.optString("host")
            val trustedHost = host == "accounts.google.com" ||
                host == "claude.ai" ||
                host.endsWith(".claude.ai")
            if (!trustedHost) return null

            val email = payload.optString("email").takeIf { it.contains('@') }
            val claudeLoggedIn = payload.optBoolean("claudeLoggedIn")
            val loginVerified = payload.optBoolean("loginVerified")
            val isClaudeHost = host == "claude.ai" || host.endsWith(".claude.ai")
            val googleIdentity = host == "accounts.google.com" && email != null
            val confirmedSignedIn = isClaudeHost && claudeLoggedIn
            // Only a verified API answer may clear the saved login. Markup based
            // guesses are ignored here, otherwise a half-loaded page clears it.
            val confirmedSignedOut = isClaudeHost && loginVerified && !claudeLoggedIn
            val profileId = profile.id
            val newEmail = email != null && email != lastReportedEmail

            if (googleIdentity || confirmedSignedIn || confirmedSignedOut) {
                val wasLoggedIn = profile.claudeLoggedIn
                runOnUiThread {
                    if (confirmedSignedOut) {
                        app.profiles.setClaudeLoginStatus(profileId, false)
                    } else {
                        app.profiles.setIdentity(
                            profileId,
                            email = if (googleIdentity) email else profile.email,
                            claudeLoggedIn = confirmedSignedIn,
                        )
                    }
                    profile = app.profiles.get(profileId) ?: profile
                    if (googleIdentity && newEmail) {
                        lastReportedEmail = email
                        updateProfileBadge()
                        UiToast.show(
                            this@BrowserActivity,
                            "Google account saved: $email",
                        )
                    }
                    if (confirmedSignedIn) {
                        ServerState.clearCooldown(profileId)
                    }
                    if (confirmedSignedIn && !wasLoggedIn) {
                        UiToast.show(this@BrowserActivity, getString(R.string.login_detected))
                        if (ServerState.running) app.browserBridge.warm(listOf(profile))
                    }
                    if (confirmedSignedOut && wasLoggedIn) {
                        UiToast.show(this@BrowserActivity, getString(R.string.login_lost))
                    }
                }
            }
            return null
        }
    }

    private fun updateProfileBadge() {
        val label = profile.email ?: profile.name
        profileBadge.text = label.trim().take(1).uppercase().ifBlank { "?" }
        profileBadge.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                if (profile.claudeLoggedIn) R.color.status_running else R.color.button_start,
            ),
        )
    }

    private fun updateReloadButton() {
        reloadButton.setImageResource(if (loading) R.drawable.ic_close else R.drawable.ic_refresh)
        reloadButton.contentDescription =
            getString(if (loading) R.string.stop_loading else R.string.reload_page)
    }

    private fun updateBackForward() {
        backButton.alpha = if (canGoBack) 1f else 0.35f
        forwardButton.alpha = if (canGoForward) 1f else 0.35f
    }

    private fun displayUrl(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val uri = Uri.parse(url)
        val host = uri.host ?: return url
        return host.removePrefix("www.")
    }

    private fun openDashboard() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menuInflater.inflate(R.menu.browser_menu, menu)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.menuReload -> {
                        session?.reload()
                        true
                    }
                    R.id.menuRestart -> {
                        restartSession(currentUrl)
                        true
                    }
                    R.id.menuClaude -> {
                        load("https://claude.ai/new")
                        true
                    }
                    R.id.menuGoogle -> {
                        load("https://accounts.google.com/")
                        true
                    }
                    R.id.menuDashboard -> {
                        openDashboard()
                        true
                    }
                    R.id.menuClose -> {
                        finish()
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    private fun showTabs() {
        val profiles = app.profiles.all()
        if (profiles.isEmpty()) {
            UiToast.show(this, "No profiles yet")
            return
        }
        val labels = profiles.map { profile ->
            val name = profile.email ?: profile.name
            if (profile.id == this.profile.id) "$name (this tab)" else name
        }.toTypedArray()
        val currentIndex = profiles.indexOfFirst { it.id == profile.id }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.tabs)
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                dialog.dismiss()
                val selected = profiles.getOrNull(which) ?: return@setSingleChoiceItems
                if (selected.id != profile.id) switchToProfile(selected)
            }
            .setNeutralButton(R.string.new_tab) { _, _ -> load("https://claude.ai/new") }
            .setNegativeButton(R.string.close_window) { _, _ -> finish() }
            .show()
    }

    private fun requestWebsitePermissions(
        requested: Array<out String>,
        callback: GeckoSession.PermissionDelegate.Callback,
    ) {
        val allowed = setOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val permissions = requested.filter { it in allowed }.distinct()
        if (permissions.isEmpty()) {
            callback.reject()
            return
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            callback.grant()
            return
        }
        if (pendingAndroidPermission != null) {
            callback.reject()
            return
        }
        pendingAndroidPermission = callback
        permissionRequest.launch(missing.toTypedArray())
    }

    private fun permissionLabel(type: Int): String = when (type) {
        GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "your location"
        GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "notifications"
        GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> "persistent storage"
        GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> "protected media"
        else -> "additional access"
    }

    @Suppress("DEPRECATION")
    private fun handleBack() {
        if (popupWindow.visibility == View.VISIBLE) {
            closePopup()
        } else if (canGoBack) {
            session?.goBack()
        } else {
            openDashboard()
        }
    }

    override fun onDestroy() {
        closePopup()
        session?.let { active ->
            geckoView.releaseSession()
            active.close()
        }
        session = null
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_INITIAL_URL = "initial_url"
        private const val NATIVE_APP = "browser"
        private const val TAG = "FreeapiBrowser"

        @Volatile
        private var current: WeakReference<BrowserActivity>? = null

        fun runningProfileId(): String? = current?.get()?.let { activity ->
            if (activity.isFinishing || !activity.isReady()) null else activity.profile.id
        }
    }

    private fun isReady(): Boolean = this::profile.isInitialized
}
