package com.keepalive.app.extractor.service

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.keepalive.app.KeepAliveApplication
import com.keepalive.app.R
import com.keepalive.app.browser.service.BatteryOptimizationHelper
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.extractor.engine.UniversalDocumentExtractor
import com.keepalive.app.extractor.watcher.FolderWatcherEngine
import com.keepalive.app.extractor.watcher.FolderWatcherState
import com.keepalive.app.extractor.watcher.RoomExtractionLedgerStore
import com.keepalive.app.extractor.watcher.SafExtractionWorker
import com.keepalive.app.ipc.ExtractorIpc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArraySet

class FolderWatcherService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var database: AppDatabase
    private lateinit var watcherEngine: FolderWatcherEngine
    private val clients = CopyOnWriteArraySet<Messenger>()

    private var rulesJob: Job? = null
    private var statusJob: Job? = null

    @Volatile
    private var cachedRules: List<FolderRuleEntity> = emptyList()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            handleIpcMessage(msg)
        }
    }
    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(applicationContext)
        watcherEngine = FolderWatcherEngine(
            extractor = UniversalDocumentExtractor(),
            ledgerStore = RoomExtractionLedgerStore(database.extractionLedgerDao())
        )

        startForegroundWithNotification(watcherEngine.state.value)
        observeWatcherStatus()
        observeRules()
    }

    private fun observeWatcherStatus() {
        statusJob?.cancel()
        statusJob = serviceScope.launch {
            watcherEngine.state.collect { state ->
                updateNotification(state)
                broadcastStatus(state)
            }
        }
    }

    private fun observeRules() {
        rulesJob?.cancel()
        rulesJob = serviceScope.launch {
            database.folderRuleDao().observeAll().collect { rules ->
                cachedRules = rules.filter { it.enabled }
                applyRules(cachedRules)
            }
        }
    }

    private fun applyRules(enabledRules: List<FolderRuleEntity>) {
        val hasAllFiles = BatteryOptimizationHelper.hasAllFilesAccess()
        val directRules = if (hasAllFiles) {
            enabledRules.filter { it.inputPath.isNotBlank() && it.outputPath.isNotBlank() }
        } else {
            emptyList()
        }
        val safRules = enabledRules.filter {
            (!it.inputTreeUri.isNullOrBlank() && !it.outputTreeUri.isNullOrBlank()) || !hasAllFiles
        }

        if (directRules.isNotEmpty()) {
            watcherEngine.startWatching(directRules)
        } else {
            watcherEngine.stopWatching()
        }

        if (safRules.isNotEmpty()) {
            SafExtractionWorker.schedulePeriodic(applicationContext)
        }
    }

    private fun triggerScanAll() {
        serviceScope.launch {
            val rules = database.folderRuleDao().getEnabledRules()
            val hasAllFiles = BatteryOptimizationHelper.hasAllFilesAccess()
            val directRules = if (hasAllFiles) {
                rules.filter { it.inputPath.isNotBlank() && it.outputPath.isNotBlank() }
            } else {
                emptyList()
            }
            val needsSaf = rules.any {
                (!it.inputTreeUri.isNullOrBlank() && !it.outputTreeUri.isNullOrBlank()) || !hasAllFiles
            }

            if (directRules.isNotEmpty()) {
                watcherEngine.scanAllRules(directRules, waitForStability = false)
            }
            if (needsSaf) {
                SafExtractionWorker.enqueueImmediate(applicationContext)
            }
        }
    }

    private fun triggerScanRule(ruleId: Long) {
        serviceScope.launch {
            val rule = database.folderRuleDao().getById(ruleId) ?: return@launch
            val hasAllFiles = BatteryOptimizationHelper.hasAllFilesAccess()
            if (hasAllFiles && rule.inputPath.isNotBlank() && rule.outputPath.isNotBlank()) {
                watcherEngine.scanRule(rule, waitForStability = false)
            } else if (!rule.inputTreeUri.isNullOrBlank() && !rule.outputTreeUri.isNullOrBlank()) {
                SafExtractionWorker.enqueueImmediate(applicationContext, ruleId)
            } else {
                SafExtractionWorker.enqueueImmediate(applicationContext, ruleId)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> watcherEngine.setPaused(true)
            ACTION_RESUME -> watcherEngine.setPaused(false)
            ACTION_SCAN_NOW -> triggerScanAll()
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForegroundWithNotification(watcherEngine.state.value)
                serviceScope.launch {
                    val rules = database.folderRuleDao().getEnabledRules()
                    cachedRules = rules
                    applyRules(rules)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onDestroy() {
        rulesJob?.cancel()
        statusJob?.cancel()
        watcherEngine.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleIpcMessage(msg: Message) {
        val bundle = msg.data
        when (msg.what) {
            ExtractorIpc.MSG_REGISTER_CLIENT -> {
                msg.replyTo?.let { client ->
                    clients.add(client)
                    sendStatusToClient(client, watcherEngine.state.value)
                }
            }
            ExtractorIpc.MSG_UNREGISTER_CLIENT -> {
                msg.replyTo?.let { clients.remove(it) }
            }
            ExtractorIpc.MSG_RELOAD_RULES -> {
                serviceScope.launch {
                    val rules = database.folderRuleDao().getEnabledRules()
                    cachedRules = rules
                    applyRules(rules)
                }
            }
            ExtractorIpc.MSG_SCAN_ALL_NOW -> triggerScanAll()
            ExtractorIpc.MSG_SCAN_RULE_NOW -> {
                val ruleId = bundle.getLong(ExtractorIpc.KEY_RULE_ID, -1L)
                if (ruleId > 0L) triggerScanRule(ruleId)
            }
            ExtractorIpc.MSG_SET_PAUSED -> {
                watcherEngine.setPaused(bundle.getBoolean(ExtractorIpc.KEY_BOOL, false))
            }
            ExtractorIpc.MSG_REQUEST_STATUS -> {
                msg.replyTo?.let { sendStatusToClient(it, watcherEngine.state.value) }
            }
        }
    }

    private fun broadcastStatus(state: FolderWatcherState) {
        val dead = mutableListOf<Messenger>()
        for (client in clients) {
            if (!sendStatusToClient(client, state)) {
                dead.add(client)
            }
        }
        clients.removeAll(dead.toSet())
    }

    private fun sendStatusToClient(client: Messenger, state: FolderWatcherState): Boolean {
        return try {
            client.send(
                ExtractorIpc.buildMessage(ExtractorIpc.EVENT_STATUS) {
                    putString(ExtractorIpc.KEY_STATUS_JSON, state.toJson())
                }
            )
            true
        } catch (_: RemoteException) {
            false
        }
    }

    private fun startForegroundWithNotification(state: FolderWatcherState) {
        val notification = buildNotification(state)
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

    private fun updateNotification(state: FolderWatcherState) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun buildNotification(state: FolderWatcherState): Notification {
        val launchIntent = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                setPackage(packageName)
                addCategory(Intent.CATEGORY_LAUNCHER)
            }).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val openIntent = PendingIntent.getActivity(
            this,
            200,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            201,
            Intent(this, FolderWatcherService::class.java).apply {
                action = if (state.paused) ACTION_RESUME else ACTION_PAUSE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            202,
            Intent(this, FolderWatcherService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = when {
            state.paused -> "Paused • ${state.processedCount} extracted"
            state.currentFile.isNotBlank() -> "Extracting: ${state.currentFile}"
            state.watching -> "Watching ${state.activeRuleCount} folder rule(s) • ${state.processedCount} done"
            else -> "Idle • SAF/WorkManager ready"
        }

        return NotificationCompat.Builder(this, KeepAliveApplication.CHANNEL_EXTRACTOR_WATCHER)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle("Folder-to-TXT Extractor")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                0,
                getString(if (state.paused) R.string.action_resume else R.string.action_pause),
                toggleIntent
            )
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 7002

        const val ACTION_START = "com.keepalive.app.extractor.ACTION_START"
        const val ACTION_PAUSE = "com.keepalive.app.extractor.ACTION_PAUSE"
        const val ACTION_RESUME = "com.keepalive.app.extractor.ACTION_RESUME"
        const val ACTION_SCAN_NOW = "com.keepalive.app.extractor.ACTION_SCAN_NOW"
        const val ACTION_STOP = "com.keepalive.app.extractor.ACTION_STOP"

        fun startIntent(context: Context): Intent {
            return Intent(context, FolderWatcherService::class.java).apply {
                action = ACTION_START
            }
        }
    }
}
