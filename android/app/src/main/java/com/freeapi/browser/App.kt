package com.freeapi.browser

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension

class App : Application() {

    lateinit var profiles: ProfileStore
        private set

    lateinit var sessions: SessionVault
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bridgeLock = Any()
    private val bridgeWaiters = mutableListOf<(WebExtension?) -> Unit>()
    private var bridgeRequested = false

    val browserBridge: BrowserSessionBridge by lazy { BrowserSessionBridge(this) }

    /** Stable local API key shown on the dashboard and checked by ApiServer. */
    val apiKey: String by lazy { ApiKeyStore(this).getOrCreate() }

    @Volatile
    private var bridgeExtension: WebExtension? = null

    /**
     * One Gecko runtime serves every profile. Sessions are isolated by the
     * per-profile context id, which partitions cookies and site storage.
     */
    val runtime: GeckoRuntime by lazy {
        GeckoRuntime.create(
            this,
            GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .consoleOutput(false)
                .build(),
        )
    }

    override fun onCreate() {
        super.onCreate()
        profiles = ProfileStore(this)
        sessions = SessionVault(this)
    }

    /**
     * The built-in extension reports the signed-in Google address and the
     * claude.ai sign-in state from inside the page. It runs in the isolated
     * content-script world, so the page itself cannot call into the app.
     */
    fun withAccountBridge(callback: (WebExtension?) -> Unit) {
        val current = bridgeExtension
        if (current != null) {
            mainHandler.post { callback(current) }
            return
        }

        var shouldInstall = false
        synchronized(bridgeLock) {
            val installed = bridgeExtension
            if (installed != null) {
                mainHandler.post { callback(installed) }
                return
            }
            bridgeWaiters.add(callback)
            if (!bridgeRequested) {
                bridgeRequested = true
                shouldInstall = true
            }
        }
        if (!shouldInstall) return

        runtime.webExtensionController
            .ensureBuiltIn(BRIDGE_LOCATION, BRIDGE_ID)
            .accept(
                { extension ->
                    val waiters = synchronized(bridgeLock) {
                        bridgeExtension = extension
                        bridgeRequested = false
                        bridgeWaiters.toList().also { bridgeWaiters.clear() }
                    }
                    android.util.Log.i("FreeapiBrowser", "Account bridge installed")
                    mainHandler.post { waiters.forEach { it(extension) } }
                },
                { error ->
                    val waiters = synchronized(bridgeLock) {
                        bridgeRequested = false
                        bridgeWaiters.toList().also { bridgeWaiters.clear() }
                    }
                    mainHandler.post { waiters.forEach { it(null) } }
                    android.util.Log.w("FreeapiBrowser", "Account bridge failed to install", error)
                },
            )
    }

    companion object {
        const val BRIDGE_ID = "account-bridge@freeapi.browser"
        private const val BRIDGE_LOCATION = "resource://android/assets/account-bridge/"
    }
}
