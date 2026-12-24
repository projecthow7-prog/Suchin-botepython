package com.keepalive.app.browser.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.keepalive.app.KeepAliveApplication
import com.keepalive.app.R
import com.keepalive.app.browser.inspector.InspectorEvent
import com.keepalive.app.browser.inspector.InspectorMessageBridge
import com.keepalive.app.browser.inspector.NetworkLogRingBuffer
import com.keepalive.app.browser.session.BrowserSessionPool
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.ipc.BrowserIpc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

class BrowserKeepAliveService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var database: AppDatabase
    private lateinit var lockManager: KeepAliveLockManager
    private lateinit var sessionPool: BrowserSessionPool
    private val networkLogBuffer = NetworkLogRingBuffer(NetworkLogRingBuffer.DEFAULT_CAPACITY)
    private val clients = CopyOnWriteArraySet<Messenger>()

    private var geckoRuntime: GeckoRuntime? = null
    private var heartbeatJob: Job? = null
    private var snapshotCollectJob: Job? = null
    private var logsCollectJob: Job? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            handleIpcMessage(msg)
        }
    }
    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(applicationContext)
        lockManager = KeepAliveLockManager(AndroidSystemLockDriver(applicationContext))

        initGeckoRuntime()
        initSessionPool()
        startForegroundWithNotification(keepAliveCount = 0, paused = false)
        startStateObservers()
        startHeartbeatLoop()
        restoreSavedTabs()
    }

    private fun initGeckoRuntime() {
        val profileDir = File(filesDir, "gecko_daemon_profile").apply { mkdirs() }
        val settings = GeckoRuntimeSettings.Builder()
            .consoleOutput(false)
            .javaScriptEnabled(true)
            .remoteDebuggingEnabled(false)
            .arguments(arrayOf("-profile", profileDir.absolutePath))
            .build()

        geckoRuntime = GeckoRuntime.create(applicationContext, settings).also { runtime ->
            installInspectorWebExtension(runtime)
        }
    }

    private fun installInspectorWebExtension(runtime: GeckoRuntime) {
        runtime.webExtensionController
            .installBuiltIn("resource://android/assets/extensions/inspector/")
            .accept(
                { extension ->
                    if (extension != null) {
                        incomingHandler.post {
                            attachInspectorMessageDelegate(extension)
                        }
                    }
                },
                { error ->
                    Log.w(TAG, "Built-in inspector WebExtension install warning", error)
                }
            )
    }

    @SuppressLint("WrongThread")
    private fun attachInspectorMessageDelegate(extension: WebExtension) {
        extension.setMessageDelegate(
            object : WebExtension.MessageDelegate {
                override fun onMessage(
                    nativeApp: String,
                    message: Any,
                    sender: WebExtension.MessageSender
                ): GeckoResult<Any>? {
                    when (val event = InspectorMessageBridge.parseMessage(message)) {
                        is InspectorEvent.Network -> {
                            networkLogBuffer.add(event.entry)
                        }
                        is InspectorEvent.GoogleOAuth -> {
                            serviceScope.launch {
                                database.recordGoogleLoginEvent(
                                    targetDomain = event.event.targetDomain,
                                    loginUrl = event.event.loginUrl,
                                    accountLabel = event.event.accountLabel,
                                    nowMs = event.event.timestampMs
                                )
                            }
                        }
                        InspectorEvent.Ignored -> Unit
                    }
                    return null
                }
            },
            NATIVE_APP_ID
        )
    }

    private fun initSessionPool() {
        sessionPool = BrowserSessionPool { tabId, desktopMode ->
            val runtime = requireNotNull(geckoRuntime) { "GeckoRuntime not initialized" }
            GeckoManagedSession(
                tabId = tabId,
                runtime = runtime,
                initialDesktopMode = desktopMode,
                onMetadataChanged = { url, title, loading, progress, back, forward ->
                    sessionPool.updateTabMetadata(
                        tabId = tabId,
                        url = url,
                        title = title,
                        isLoading = loading,
                        progress = progress,
                        canGoBack = back,
                        canGoForward = forward
                    )
                },
                onHistoryVisit = { visitedUrl, visitedTitle ->
                    serviceScope.launch {
                        database.recordHistoryVisit(visitedUrl, visitedTitle)
                    }
                },
                onGoogleOAuthDetected = { oauthEvent ->
                    serviceScope.launch {
                        database.recordGoogleLoginEvent(
                            targetDomain = oauthEvent.targetDomain,
                            loginUrl = oauthEvent.loginUrl,
                            accountLabel = oauthEvent.accountLabel,
                            nowMs = oauthEvent.timestampMs
                        )
                    }
                }
            )
        }
    }

    private fun startStateObservers() {
        snapshotCollectJob = serviceScope.launch {
            sessionPool.snapshot.collect { snap ->
                lockManager.syncState(snap.keepAliveCount, snap.paused)
                updateNotification(snap.keepAliveCount, snap.paused)
                persistTabs(snap.tabs.map { it.toSavedEntity(it.tabId == snap.activeTabId) })
                broadcastToClients(
                    BrowserIpc.EVENT_SNAPSHOT,
                    BrowserIpc.KEY_SNAPSHOT_JSON to snap.toJson()
                )
            }
        }

        logsCollectJob = serviceScope.launch {
            networkLogBuffer.entries.collect {
                broadcastToClients(
                    BrowserIpc.EVENT_NETWORK_LOGS,
                    BrowserIpc.KEY_LOGS_JSON to networkLogBuffer.serializeRecent(100)
                )
            }
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(HEARTBEAT_POLL_MS)
                sessionPool.runDueHeartbeats(System.currentTimeMillis())
            }
        }
    }

    private fun restoreSavedTabs() {
        serviceScope.launch {
            val saved = database.savedTabDao().getAll()
            Handler(Looper.getMainLooper()).post {
                if (saved.isNotEmpty()) {
                    sessionPool.restoreTabs(saved)
                } else if (sessionPool.snapshot.value.tabs.isEmpty()) {
                    sessionPool.createTab(initialUrl = "https://www.google.com", keepAlive = false)
                }
            }
        }
    }

    private suspend fun persistTabs(entities: List<com.keepalive.app.data.entity.SavedTabEntity>) {
        val dao = database.savedTabDao()
        dao.clearAll()
        for (entity in entities) {
            dao.upsert(entity)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> sessionPool.setPaused(true)
            ACTION_RESUME -> sessionPool.setPaused(false)
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val snap = sessionPool.snapshot.value
                startForegroundWithNotification(snap.keepAliveCount, snap.paused)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        // UI Activity swiped away: detach UI flag only, keep pinned GeckoSessions alive
        sessionPool.setUiAttached(false)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        snapshotCollectJob?.cancel()
        logsCollectJob?.cancel()
        lockManager.releaseAll()
        sessionPool.closeAll()
        geckoRuntime?.shutdown()
        geckoRuntime = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleIpcMessage(msg: Message) {
        val bundle = msg.data
        when (msg.what) {
            BrowserIpc.MSG_REGISTER_CLIENT -> {
                msg.replyTo?.let { client ->
                    clients.add(client)
                    sendToClient(
                        client,
                        BrowserIpc.EVENT_SNAPSHOT,
                        BrowserIpc.KEY_SNAPSHOT_JSON to sessionPool.snapshot.value.toJson()
                    )
                    sendToClient(
                        client,
                        BrowserIpc.EVENT_NETWORK_LOGS,
                        BrowserIpc.KEY_LOGS_JSON to networkLogBuffer.serializeRecent(100)
                    )
                }
            }
            BrowserIpc.MSG_UNREGISTER_CLIENT -> {
                msg.replyTo?.let { clients.remove(it) }
            }
            BrowserIpc.MSG_SET_UI_ATTACHED -> {
                sessionPool.setUiAttached(bundle.getBoolean(BrowserIpc.KEY_BOOL, false))
            }
            BrowserIpc.MSG_CREATE_TAB -> {
                val url = bundle.getString(BrowserIpc.KEY_URL, "https://www.google.com")
                val keepAlive = bundle.getBoolean(BrowserIpc.KEY_BOOL, false)
                sessionPool.createTab(initialUrl = url, keepAlive = keepAlive)
            }
            BrowserIpc.MSG_SELECT_TAB -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID).orEmpty()
                if (tabId.isNotBlank()) sessionPool.selectTab(tabId)
            }
            BrowserIpc.MSG_CLOSE_TAB -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID).orEmpty()
                if (tabId.isNotBlank()) sessionPool.closeTab(tabId)
            }
            BrowserIpc.MSG_LOAD_URL -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID)
                val url = BrowserSessionPool.normalizeUrl(bundle.getString(BrowserIpc.KEY_URL, ""))
                val session = if (tabId.isNullOrBlank()) {
                    sessionPool.getActiveSession()
                } else {
                    sessionPool.getSession(tabId)
                }
                session?.loadUrl(url)
            }
            BrowserIpc.MSG_NAV_ACTION -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID)
                val action = bundle.getString(BrowserIpc.KEY_ACTION, "")
                val session = if (tabId.isNullOrBlank()) {
                    sessionPool.getActiveSession()
                } else {
                    sessionPool.getSession(tabId)
                }
                when (action) {
                    BrowserIpc.NAV_BACK -> session?.goBack()
                    BrowserIpc.NAV_FORWARD -> session?.goForward()
                    BrowserIpc.NAV_RELOAD -> session?.reload()
                    BrowserIpc.NAV_STOP -> session?.stop()
                }
            }
            BrowserIpc.MSG_SET_KEEP_ALIVE -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID).orEmpty()
                val enabled = bundle.getBoolean(BrowserIpc.KEY_BOOL, false)
                if (tabId.isNotBlank()) sessionPool.setKeepAlive(tabId, enabled)
            }
            BrowserIpc.MSG_SET_DESKTOP_MODE -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID).orEmpty()
                val enabled = bundle.getBoolean(BrowserIpc.KEY_BOOL, false)
                if (tabId.isNotBlank()) sessionPool.setDesktopMode(tabId, enabled)
            }
            BrowserIpc.MSG_SET_JS_HEARTBEAT -> {
                val tabId = bundle.getString(BrowserIpc.KEY_TAB_ID).orEmpty()
                val enabled = bundle.getBoolean(BrowserIpc.KEY_BOOL, false)
                val interval = bundle.getInt(BrowserIpc.KEY_INT, 45)
                if (tabId.isNotBlank()) sessionPool.setJsHeartbeat(tabId, enabled, interval)
            }
            BrowserIpc.MSG_SET_PAUSED -> {
                sessionPool.setPaused(bundle.getBoolean(BrowserIpc.KEY_BOOL, false))
            }
            BrowserIpc.MSG_CLEAR_NETWORK_LOGS -> {
                networkLogBuffer.clear()
            }
            BrowserIpc.MSG_REQUEST_SNAPSHOT -> {
                msg.replyTo?.let { client ->
                    sendToClient(
                        client,
                        BrowserIpc.EVENT_SNAPSHOT,
                        BrowserIpc.KEY_SNAPSHOT_JSON to sessionPool.snapshot.value.toJson()
                    )
                }
            }
        }
    }

    private fun broadcastToClients(what: Int, payload: Pair<String, String>) {
        val deadClients = mutableListOf<Messenger>()
        for (client in clients) {
            if (!sendToClient(client, what, payload)) {
                deadClients.add(client)
            }
        }
        clients.removeAll(deadClients.toSet())
    }

    private fun sendToClient(client: Messenger, what: Int, payload: Pair<String, String>): Boolean {
        return try {
            client.send(
                BrowserIpc.buildMessage(what) {
                    putString(payload.first, payload.second)
                }
            )
            true
        } catch (_: RemoteException) {
            false
        }
    }

    private fun startForegroundWithNotification(keepAliveCount: Int, paused: Boolean) {
        val notification = buildNotification(keepAliveCount, paused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(keepAliveCount: Int, paused: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(keepAliveCount, paused))
    }

    private fun buildNotification(keepAliveCount: Int, paused: Boolean): Notification {
        val launchIntent = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                setPackage(packageName)
                addCategory(Intent.CATEGORY_LAUNCHER)
            }).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val openIntent = PendingIntent.getActivity(
            this,
            100,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleActionIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, BrowserKeepAliveService::class.java).apply {
                action = if (paused) ACTION_RESUME else ACTION_PAUSE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, BrowserKeepAliveService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusLine = when {
            paused -> "Paused ($keepAliveCount pinned tabs suspended)"
            keepAliveCount == 1 -> "1 keep-alive tab active in background"
            else -> "$keepAliveCount keep-alive tabs active in background"
        }

        return NotificationCompat.Builder(this, KeepAliveApplication.CHANNEL_BROWSER_KEEP_ALIVE)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("KeepAlive Browser Daemon")
            .setContentText(statusLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                0,
                getString(if (paused) R.string.action_resume else R.string.action_pause),
                toggleActionIntent
            )
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "BrowserKeepAliveService"
        private const val NATIVE_APP_ID = "keepalive_inspector"
        private const val NOTIFICATION_ID = 7001
        private const val HEARTBEAT_POLL_MS = 5_000L

        const val ACTION_START = "com.keepalive.app.browser.ACTION_START"
        const val ACTION_PAUSE = "com.keepalive.app.browser.ACTION_PAUSE"
        const val ACTION_RESUME = "com.keepalive.app.browser.ACTION_RESUME"
        const val ACTION_STOP = "com.keepalive.app.browser.ACTION_STOP"

        fun startIntent(context: Context): Intent {
            return Intent(context, BrowserKeepAliveService::class.java).apply {
                action = ACTION_START
            }
        }
    }
}
