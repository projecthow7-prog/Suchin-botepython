package com.keepalive.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.keepalive.app.browser.service.BatteryOptimizationHelper
import com.keepalive.app.browser.service.BrowserKeepAliveService
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.extractor.service.FolderWatcherService
import com.keepalive.app.ipc.BrowserIpc
import com.keepalive.app.ipc.ExtractorIpc
import com.keepalive.app.ui.browser.BrowserScreen
import com.keepalive.app.ui.extractor.ExtractorScreen
import com.keepalive.app.ui.history.HistoryAuthScreen
import com.keepalive.app.ui.theme.KeepAliveAppTheme
import com.keepalive.app.ui.viewmodel.BrowserViewModel
import com.keepalive.app.ui.viewmodel.ExtractorViewModel
import com.keepalive.app.ui.viewmodel.HistoryAuthViewModel
import com.keepalive.app.ui.viewmodel.MessengerBrowserDaemonClient
import com.keepalive.app.ui.viewmodel.MessengerExtractorDaemonClient
import com.keepalive.app.ui.viewmodel.RoomBookmarkStore
import com.keepalive.app.ui.viewmodel.RoomExtractorRepository
import com.keepalive.app.ui.viewmodel.RoomHistoryAuthRepository

class MainActivity : ComponentActivity() {

    private lateinit var browserViewModel: BrowserViewModel
    private lateinit var extractorViewModel: ExtractorViewModel
    private lateinit var historyAuthViewModel: HistoryAuthViewModel

    private var browserBound = false
    private var extractorBound = false
    private var batteryIgnoredState = mutableStateOf(true)

    private val browserReplyMessenger = Messenger(
        object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    BrowserIpc.EVENT_SNAPSHOT -> {
                        val json = msg.data.getString(BrowserIpc.KEY_SNAPSHOT_JSON).orEmpty()
                        browserViewModel.onDaemonSnapshotJson(json)
                    }
                    BrowserIpc.EVENT_NETWORK_LOGS -> {
                        val json = msg.data.getString(BrowserIpc.KEY_LOGS_JSON).orEmpty()
                        browserViewModel.onDaemonNetworkLogsJson(json)
                    }
                }
            }
        }
    )

    private val extractorReplyMessenger = Messenger(
        object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (msg.what == ExtractorIpc.EVENT_STATUS) {
                    val json = msg.data.getString(ExtractorIpc.KEY_STATUS_JSON).orEmpty()
                    extractorViewModel.onDaemonStatusJson(json)
                }
            }
        }
    )

    private val browserServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            browserBound = true
            val client = MessengerBrowserDaemonClient(Messenger(service))
            browserViewModel.attachDaemon(client, browserReplyMessenger)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            browserBound = false
            browserViewModel.detachDaemon()
        }
    }

    private val extractorServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            extractorBound = true
            val client = MessengerExtractorDaemonClient(Messenger(service))
            extractorViewModel.attachDaemon(client, extractorReplyMessenger)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            extractorBound = false
            extractorViewModel.detachDaemon()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startAndBindDaemons()
    }

    private val safInputPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            persistTreePermission(uri)
            extractorViewModel.setDraftSafInputTree(uri.toString())
        }
    }

    private val safOutputPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            persistTreePermission(uri)
            extractorViewModel.setDraftSafOutputTree(uri.toString())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val database = AppDatabase.getInstance(applicationContext)
        initViewModels(database)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !BatteryOptimizationHelper.hasNotificationPermission(this)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startAndBindDaemons()
        }

        setContent {
            KeepAliveAppTheme {
                val browserState by browserViewModel.uiState.collectAsStateWithLifecycle()
                val extractorState by extractorViewModel.uiState.collectAsStateWithLifecycle()
                val historyState by historyAuthViewModel.uiState.collectAsStateWithLifecycle()
                var selectedNav by remember { mutableIntStateOf(0) }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    contentWindowInsets = WindowInsets.safeDrawing,
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedNav == 0,
                                onClick = { selectedNav = 0 },
                                icon = { Icon(Icons.Default.Language, contentDescription = null) },
                                label = { Text("Browser") }
                            )
                            NavigationBarItem(
                                selected = selectedNav == 1,
                                onClick = { selectedNav = 1 },
                                icon = { Icon(Icons.Default.FolderCopy, contentDescription = null) },
                                label = { Text("Extractor") }
                            )
                            NavigationBarItem(
                                selected = selectedNav == 2,
                                onClick = { selectedNav = 2 },
                                icon = { Icon(Icons.Default.History, contentDescription = null) },
                                label = { Text("Audit") }
                            )
                        }
                    }
                ) { innerPadding ->
                    when (selectedNav) {
                        0 -> BrowserScreen(
                            uiState = browserState,
                            viewModel = browserViewModel,
                            isBatteryOptimizationIgnored = batteryIgnoredState.value,
                            onRequestIgnoreBatteryOptimizations = {
                                runCatching {
                                    startActivity(BatteryOptimizationHelper.createIgnoreBatteryOptimizationsIntent(this))
                                }
                            },
                            modifier = Modifier.padding(innerPadding)
                        )
                        1 -> ExtractorScreen(
                            uiState = extractorState,
                            viewModel = extractorViewModel,
                            onRequestAllFilesAccess = {
                                runCatching {
                                    startActivity(BatteryOptimizationHelper.createAllFilesAccessIntent(this))
                                }
                            },
                            onPickSafInputFolder = { safInputPicker.launch(null) },
                            onPickSafOutputFolder = { safOutputPicker.launch(null) },
                            modifier = Modifier.padding(innerPadding)
                        )
                        else -> HistoryAuthScreen(
                            uiState = historyState,
                            viewModel = historyAuthViewModel,
                            onOpenUrlInBrowser = { url ->
                                browserViewModel.openUrl(url, newTab = false)
                                selectedNav = 0
                            },
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        batteryIgnoredState.value = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
        extractorViewModel.updateAllFilesAccess(BatteryOptimizationHelper.hasAllFilesAccess())
    }

    override fun onDestroy() {
        if (browserBound) {
            browserViewModel.detachDaemon()
            runCatching { unbindService(browserServiceConnection) }
            browserBound = false
        }
        if (extractorBound) {
            extractorViewModel.detachDaemon()
            runCatching { unbindService(extractorServiceConnection) }
            extractorBound = false
        }
        super.onDestroy()
    }

    private fun initViewModels(database: AppDatabase) {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return when {
                    modelClass.isAssignableFrom(BrowserViewModel::class.java) -> {
                        BrowserViewModel(RoomBookmarkStore(database)) as T
                    }
                    modelClass.isAssignableFrom(ExtractorViewModel::class.java) -> {
                        ExtractorViewModel(RoomExtractorRepository(database)) as T
                    }
                    modelClass.isAssignableFrom(HistoryAuthViewModel::class.java) -> {
                        HistoryAuthViewModel(RoomHistoryAuthRepository(database)) as T
                    }
                    else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        }

        val provider = ViewModelProvider(this, factory)
        browserViewModel = provider[BrowserViewModel::class.java]
        extractorViewModel = provider[ExtractorViewModel::class.java]
        historyAuthViewModel = provider[HistoryAuthViewModel::class.java]
    }

    private fun startAndBindDaemons() {
        val browserIntent = BrowserKeepAliveService.startIntent(this)
        ContextCompat.startForegroundService(this, browserIntent)
        bindService(browserIntent, browserServiceConnection, Context.BIND_AUTO_CREATE)

        val extractorIntent = FolderWatcherService.startIntent(this)
        ContextCompat.startForegroundService(this, extractorIntent)
        bindService(extractorIntent, extractorServiceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun persistTreePermission(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            contentResolver.takePersistableUriPermission(uri, flags)
        }
    }
}
