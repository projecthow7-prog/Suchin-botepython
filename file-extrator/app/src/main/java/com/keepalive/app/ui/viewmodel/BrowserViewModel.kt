package com.keepalive.app.ui.viewmodel

import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.keepalive.app.browser.inspector.NetworkLogEntry
import com.keepalive.app.browser.inspector.NetworkLogRingBuffer
import com.keepalive.app.browser.session.BrowserSessionPool
import com.keepalive.app.browser.session.BrowserTabState
import com.keepalive.app.browser.session.SessionPoolSnapshot
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.data.entity.BookmarkEntity
import com.keepalive.app.ipc.BrowserIpc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

interface BrowserDaemonClient {
    fun send(message: Message): Boolean
}

class MessengerBrowserDaemonClient(
    private val serviceMessenger: Messenger
) : BrowserDaemonClient {
    override fun send(message: Message): Boolean {
        return try {
            serviceMessenger.send(message)
            true
        } catch (_: RemoteException) {
            false
        }
    }
}

interface BookmarkStore {
    suspend fun findByUrl(url: String): BookmarkEntity?
    suspend fun upsert(bookmark: BookmarkEntity)
    suspend fun deleteByUrl(url: String)
}

class RoomBookmarkStore(private val database: AppDatabase) : BookmarkStore {
    override suspend fun findByUrl(url: String): BookmarkEntity? =
        database.bookmarkDao().findByUrl(url)

    override suspend fun upsert(bookmark: BookmarkEntity) {
        database.bookmarkDao().upsert(bookmark)
    }

    override suspend fun deleteByUrl(url: String) {
        database.bookmarkDao().deleteByUrl(url)
    }
}

data class BrowserUiState(
    val serviceConnected: Boolean = false,
    val tabs: List<BrowserTabState> = emptyList(),
    val activeTabId: String? = null,
    val addressBarInput: String = "https://www.google.com",
    val paused: Boolean = false,
    val networkLogs: List<NetworkLogEntry> = emptyList(),
    val networkFilter: String = "",
    val networkDrawerOpen: Boolean = false,
    val tabSheetOpen: Boolean = false,
    val findInPageVisible: Boolean = false,
    val findQuery: String = "",
    val activeTabBookmarked: Boolean = false,
    val statusBanner: String = ""
) {
    val activeTab: BrowserTabState?
        get() = tabs.firstOrNull { it.tabId == activeTabId }

    val keepAliveCount: Int
        get() = tabs.count { it.keepAlive }

    val filteredNetworkLogs: List<NetworkLogEntry>
        get() {
            val q = networkFilter.trim().lowercase()
            if (q.isEmpty()) return networkLogs
            return networkLogs.filter {
                it.url.lowercase().contains(q) ||
                    it.method.lowercase().contains(q) ||
                    it.resourceType.lowercase().contains(q) ||
                    it.statusCode.toString().contains(q) ||
                    it.error.lowercase().contains(q)
            }
        }
}

class BrowserViewModel(
    private val bookmarkStore: BookmarkStore? = null
) : ViewModel() {

    private var daemonClient: BrowserDaemonClient? = null
    private var replyMessenger: Messenger? = null

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    fun attachDaemon(client: BrowserDaemonClient, replyTo: Messenger?) {
        daemonClient = client
        replyMessenger = replyTo
        _uiState.update { it.copy(serviceConnected = true, statusBanner = "Connected to :browser_daemon") }
        client.send(BrowserIpc.buildMessage(BrowserIpc.MSG_REGISTER_CLIENT, replyTo))
        client.send(BrowserIpc.buildMessage(BrowserIpc.MSG_SET_UI_ATTACHED) {
            putBoolean(BrowserIpc.KEY_BOOL, true)
        })
    }

    fun detachDaemon() {
        val client = daemonClient
        val reply = replyMessenger
        if (client != null) {
            client.send(BrowserIpc.buildMessage(BrowserIpc.MSG_SET_UI_ATTACHED) {
                putBoolean(BrowserIpc.KEY_BOOL, false)
            })
            client.send(BrowserIpc.buildMessage(BrowserIpc.MSG_UNREGISTER_CLIENT, reply))
        }
        daemonClient = null
        replyMessenger = null
        _uiState.update { it.copy(serviceConnected = false) }
    }

    fun onDaemonSnapshotJson(rawJson: String) {
        val snapshot = SessionPoolSnapshot.fromJson(rawJson)
        val activeUrl = snapshot.activeTab?.url
        _uiState.update { current ->
            val shouldUpdateAddress = !activeUrl.isNullOrBlank() &&
                current.activeTabId != snapshot.activeTabId
            current.copy(
                tabs = snapshot.tabs,
                activeTabId = snapshot.activeTabId,
                paused = snapshot.paused,
                addressBarInput = if (shouldUpdateAddress) activeUrl!! else current.addressBarInput
            )
        }
        refreshBookmarkStatus(activeUrl)
    }

    fun onDaemonNetworkLogsJson(rawJson: String) {
        val logs = NetworkLogRingBuffer.deserializeList(rawJson)
        _uiState.update { it.copy(networkLogs = logs) }
    }

    fun onAddressInputChange(value: String) {
        _uiState.update { it.copy(addressBarInput = value) }
    }

    fun submitAddress() {
        val normalized = BrowserSessionPool.normalizeUrl(_uiState.value.addressBarInput)
        val tabId = _uiState.value.activeTabId
        _uiState.update { it.copy(addressBarInput = normalized) }
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_LOAD_URL) {
                if (!tabId.isNullOrBlank()) putString(BrowserIpc.KEY_TAB_ID, tabId)
                putString(BrowserIpc.KEY_URL, normalized)
            }
        )
    }

    fun openUrl(url: String, newTab: Boolean = false, keepAlive: Boolean = false) {
        val normalized = BrowserSessionPool.normalizeUrl(url)
        _uiState.update { it.copy(addressBarInput = normalized, tabSheetOpen = false) }
        if (newTab || _uiState.value.activeTabId == null) {
            daemonClient?.send(
                BrowserIpc.buildMessage(BrowserIpc.MSG_CREATE_TAB) {
                    putString(BrowserIpc.KEY_URL, normalized)
                    putBoolean(BrowserIpc.KEY_BOOL, keepAlive)
                }
            )
        } else {
            val tabId = _uiState.value.activeTabId
            daemonClient?.send(
                BrowserIpc.buildMessage(BrowserIpc.MSG_LOAD_URL) {
                    if (!tabId.isNullOrBlank()) putString(BrowserIpc.KEY_TAB_ID, tabId)
                    putString(BrowserIpc.KEY_URL, normalized)
                }
            )
        }
    }

    fun createNewTab(url: String = "https://www.google.com", keepAlive: Boolean = false) {
        openUrl(url = url, newTab = true, keepAlive = keepAlive)
    }

    fun selectTab(tabId: String) {
        val selected = _uiState.value.tabs.firstOrNull { it.tabId == tabId }
        _uiState.update {
            it.copy(
                activeTabId = tabId,
                addressBarInput = selected?.url ?: it.addressBarInput,
                tabSheetOpen = false
            )
        }
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_SELECT_TAB) {
                putString(BrowserIpc.KEY_TAB_ID, tabId)
            }
        )
        refreshBookmarkStatus(selected?.url)
    }

    fun closeTab(tabId: String) {
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_CLOSE_TAB) {
                putString(BrowserIpc.KEY_TAB_ID, tabId)
            }
        )
    }

    fun navigateAction(action: String) {
        val tabId = _uiState.value.activeTabId
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_NAV_ACTION) {
                if (!tabId.isNullOrBlank()) putString(BrowserIpc.KEY_TAB_ID, tabId)
                putString(BrowserIpc.KEY_ACTION, action)
            }
        )
    }

    fun toggleKeepAlive(tabId: String, enabled: Boolean) {
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_SET_KEEP_ALIVE) {
                putString(BrowserIpc.KEY_TAB_ID, tabId)
                putBoolean(BrowserIpc.KEY_BOOL, enabled)
            }
        )
        _uiState.update {
            it.copy(
                statusBanner = if (enabled) "Keep-Alive pinned for background execution" else "Keep-Alive disabled for tab"
            )
        }
    }

    fun toggleDesktopMode(tabId: String, enabled: Boolean) {
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_SET_DESKTOP_MODE) {
                putString(BrowserIpc.KEY_TAB_ID, tabId)
                putBoolean(BrowserIpc.KEY_BOOL, enabled)
            }
        )
    }

    fun toggleJsHeartbeat(tabId: String, enabled: Boolean, intervalSec: Int = 45) {
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_SET_JS_HEARTBEAT) {
                putString(BrowserIpc.KEY_TAB_ID, tabId)
                putBoolean(BrowserIpc.KEY_BOOL, enabled)
                putInt(BrowserIpc.KEY_INT, intervalSec.coerceIn(10, 600))
            }
        )
    }

    fun togglePaused(paused: Boolean) {
        daemonClient?.send(
            BrowserIpc.buildMessage(BrowserIpc.MSG_SET_PAUSED) {
                putBoolean(BrowserIpc.KEY_BOOL, paused)
            }
        )
    }

    fun setNetworkDrawerOpen(open: Boolean) {
        _uiState.update { it.copy(networkDrawerOpen = open) }
    }

    fun setNetworkFilter(query: String) {
        _uiState.update { it.copy(networkFilter = query) }
    }

    fun clearNetworkLogs() {
        _uiState.update { it.copy(networkLogs = emptyList()) }
        daemonClient?.send(BrowserIpc.buildMessage(BrowserIpc.MSG_CLEAR_NETWORK_LOGS))
    }

    fun setTabSheetOpen(open: Boolean) {
        _uiState.update { it.copy(tabSheetOpen = open) }
    }

    fun setFindInPageVisible(visible: Boolean) {
        _uiState.update { it.copy(findInPageVisible = visible, findQuery = if (visible) it.findQuery else "") }
    }

    fun setFindQuery(query: String) {
        _uiState.update { it.copy(findQuery = query) }
    }

    fun toggleActiveTabBookmark() {
        val store = bookmarkStore ?: return
        val active = _uiState.value.activeTab ?: return
        viewModelScope.launch {
            val existing = store.findByUrl(active.url)
            if (existing != null) {
                store.deleteByUrl(active.url)
                _uiState.update { it.copy(activeTabBookmarked = false, statusBanner = "Bookmark removed") }
            } else {
                store.upsert(
                    BookmarkEntity(
                        url = active.url,
                        title = active.title.ifBlank { active.url },
                        createdAt = System.currentTimeMillis()
                    )
                )
                _uiState.update { it.copy(activeTabBookmarked = true, statusBanner = "Bookmark saved") }
            }
        }
    }

    private fun refreshBookmarkStatus(url: String?) {
        val store = bookmarkStore ?: return
        if (url.isNullOrBlank()) {
            _uiState.update { it.copy(activeTabBookmarked = false) }
            return
        }
        viewModelScope.launch {
            val exists = store.findByUrl(url) != null
            _uiState.update { it.copy(activeTabBookmarked = exists) }
        }
    }
}
