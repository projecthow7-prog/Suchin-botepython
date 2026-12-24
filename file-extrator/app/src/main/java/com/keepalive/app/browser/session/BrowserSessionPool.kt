package com.keepalive.app.browser.session

import com.keepalive.app.data.entity.SavedTabEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class BrowserTabState(
    val tabId: String,
    val url: String = "https://www.google.com",
    val title: String = "New Tab",
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val keepAlive: Boolean = false,
    val desktopMode: Boolean = false,
    val jsHeartbeatEnabled: Boolean = false,
    val heartbeatIntervalSec: Int = 45,
    val lastHeartbeatMs: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("tabId", tabId)
        put("url", url)
        put("title", title)
        put("isLoading", isLoading)
        put("progress", progress)
        put("canGoBack", canGoBack)
        put("canGoForward", canGoForward)
        put("keepAlive", keepAlive)
        put("desktopMode", desktopMode)
        put("jsHeartbeatEnabled", jsHeartbeatEnabled)
        put("heartbeatIntervalSec", heartbeatIntervalSec)
        put("lastHeartbeatMs", lastHeartbeatMs)
        put("updatedAt", updatedAt)
    }

    fun toSavedEntity(isActive: Boolean): SavedTabEntity = SavedTabEntity(
        tabId = tabId,
        url = url,
        title = title,
        keepAlive = keepAlive,
        desktopMode = desktopMode,
        jsHeartbeatEnabled = jsHeartbeatEnabled,
        heartbeatIntervalSec = heartbeatIntervalSec,
        isActive = isActive,
        updatedAt = updatedAt
    )

    companion object {
        fun fromJson(obj: JSONObject): BrowserTabState = BrowserTabState(
            tabId = obj.optString("tabId", UUID.randomUUID().toString()),
            url = obj.optString("url", "https://www.google.com"),
            title = obj.optString("title", "New Tab"),
            isLoading = obj.optBoolean("isLoading", false),
            progress = obj.optInt("progress", 0),
            canGoBack = obj.optBoolean("canGoBack", false),
            canGoForward = obj.optBoolean("canGoForward", false),
            keepAlive = obj.optBoolean("keepAlive", false),
            desktopMode = obj.optBoolean("desktopMode", false),
            jsHeartbeatEnabled = obj.optBoolean("jsHeartbeatEnabled", false),
            heartbeatIntervalSec = obj.optInt("heartbeatIntervalSec", 45),
            lastHeartbeatMs = obj.optLong("lastHeartbeatMs", 0L),
            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
        )

        fun fromSavedEntity(entity: SavedTabEntity): BrowserTabState = BrowserTabState(
            tabId = entity.tabId,
            url = entity.url,
            title = entity.title,
            keepAlive = entity.keepAlive,
            desktopMode = entity.desktopMode,
            jsHeartbeatEnabled = entity.jsHeartbeatEnabled,
            heartbeatIntervalSec = entity.heartbeatIntervalSec,
            updatedAt = entity.updatedAt
        )
    }
}

interface ManagedBrowserSession {
    val tabId: String
    fun loadUrl(url: String)
    fun reload()
    fun stop()
    fun goBack()
    fun goForward()
    fun setDesktopMode(enabled: Boolean)
    fun setActive(active: Boolean)
    fun triggerHeartbeat()
    fun close()
}

data class SessionPoolSnapshot(
    val tabs: List<BrowserTabState> = emptyList(),
    val activeTabId: String? = null,
    val uiAttached: Boolean = false,
    val paused: Boolean = false
) {
    val keepAliveCount: Int
        get() = tabs.count { it.keepAlive }

    val activeTab: BrowserTabState?
        get() = tabs.firstOrNull { it.tabId == activeTabId }

    fun toJson(): String {
        val root = JSONObject()
        val arr = JSONArray()
        for (tab in tabs) {
            arr.put(tab.toJson())
        }
        root.put("tabs", arr)
        root.put("activeTabId", activeTabId ?: JSONObject.NULL)
        root.put("uiAttached", uiAttached)
        root.put("paused", paused)
        return root.toString()
    }

    companion object {
        fun fromJson(raw: String): SessionPoolSnapshot {
            if (raw.isBlank()) return SessionPoolSnapshot()
            return try {
                val root = JSONObject(raw)
                val arr = root.optJSONArray("tabs") ?: JSONArray()
                val tabs = buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        add(BrowserTabState.fromJson(obj))
                    }
                }
                val active = if (root.isNull("activeTabId")) null else root.optString("activeTabId", "")
                SessionPoolSnapshot(
                    tabs = tabs,
                    activeTabId = active?.ifBlank { null },
                    uiAttached = root.optBoolean("uiAttached", false),
                    paused = root.optBoolean("paused", false)
                )
            } catch (_: Exception) {
                SessionPoolSnapshot()
            }
        }
    }
}

class BrowserSessionPool(
    private val sessionFactory: (tabId: String, initialDesktopMode: Boolean) -> ManagedBrowserSession
) {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, ManagedBrowserSession>()
    private val tabStates = LinkedHashMap<String, BrowserTabState>()
    private var activeTabId: String? = null
    private var uiAttached: Boolean = false
    private var paused: Boolean = false

    private val _snapshot = MutableStateFlow(SessionPoolSnapshot())
    val snapshot: StateFlow<SessionPoolSnapshot> = _snapshot.asStateFlow()

    fun createTab(
        initialUrl: String = "https://www.google.com",
        keepAlive: Boolean = false,
        desktopMode: Boolean = false,
        jsHeartbeatEnabled: Boolean = false,
        select: Boolean = true,
        existingTabId: String? = null
    ): BrowserTabState {
        val tabId = existingTabId ?: UUID.randomUUID().toString()
        val normalizedUrl = normalizeUrl(initialUrl)
        val session = sessionFactory(tabId, desktopMode)
        val state = BrowserTabState(
            tabId = tabId,
            url = normalizedUrl,
            title = normalizedUrl,
            keepAlive = keepAlive,
            desktopMode = desktopMode,
            jsHeartbeatEnabled = jsHeartbeatEnabled,
            updatedAt = System.currentTimeMillis()
        )
        synchronized(lock) {
            sessions[tabId] = session
            tabStates[tabId] = state
            if (select || activeTabId == null) {
                activeTabId = tabId
            }
            applySessionActivityLocked()
        }
        session.loadUrl(normalizedUrl)
        publishSnapshot()
        return state
    }

    fun restoreTabs(savedTabs: List<SavedTabEntity>): Int {
        if (savedTabs.isEmpty()) return 0
        var restored = 0
        var activeId: String? = null
        for (saved in savedTabs) {
            val alreadyExists = synchronized(lock) { sessions.containsKey(saved.tabId) }
            if (alreadyExists) continue
            createTab(
                initialUrl = saved.url,
                keepAlive = saved.keepAlive,
                desktopMode = saved.desktopMode,
                jsHeartbeatEnabled = saved.jsHeartbeatEnabled,
                select = saved.isActive,
                existingTabId = saved.tabId
            )
            if (saved.isActive) {
                activeId = saved.tabId
            }
            restored++
        }
        if (activeId != null) {
            selectTab(activeId)
        }
        return restored
    }

    fun selectTab(tabId: String): Boolean {
        val found = synchronized(lock) {
            if (!tabStates.containsKey(tabId)) return false
            activeTabId = tabId
            applySessionActivityLocked()
            true
        }
        if (found) publishSnapshot()
        return found
    }

    fun closeTab(tabId: String): Boolean {
        val removedSession: ManagedBrowserSession?
        synchronized(lock) {
            removedSession = sessions.remove(tabId)
            tabStates.remove(tabId)
            if (activeTabId == tabId) {
                activeTabId = tabStates.keys.lastOrNull()
            }
            applySessionActivityLocked()
        }
        removedSession?.close()
        publishSnapshot()
        return removedSession != null
    }

    fun getSession(tabId: String): ManagedBrowserSession? = synchronized(lock) { sessions[tabId] }

    fun getActiveSession(): ManagedBrowserSession? = synchronized(lock) {
        activeTabId?.let { sessions[it] }
    }

    fun setUiAttached(attached: Boolean) {
        synchronized(lock) {
            uiAttached = attached
            applySessionActivityLocked()
        }
        publishSnapshot()
    }

    fun setPaused(isPaused: Boolean) {
        synchronized(lock) {
            paused = isPaused
            applySessionActivityLocked()
        }
        publishSnapshot()
    }

    fun setKeepAlive(tabId: String, enabled: Boolean): Boolean {
        val updated = synchronized(lock) {
            val current = tabStates[tabId] ?: return false
            tabStates[tabId] = current.copy(
                keepAlive = enabled,
                updatedAt = System.currentTimeMillis()
            )
            applySessionActivityLocked()
            true
        }
        if (updated) publishSnapshot()
        return updated
    }

    fun setDesktopMode(tabId: String, enabled: Boolean): Boolean {
        val session: ManagedBrowserSession?
        synchronized(lock) {
            val current = tabStates[tabId] ?: return false
            tabStates[tabId] = current.copy(
                desktopMode = enabled,
                updatedAt = System.currentTimeMillis()
            )
            session = sessions[tabId]
        }
        session?.setDesktopMode(enabled)
        publishSnapshot()
        return true
    }

    fun setJsHeartbeat(tabId: String, enabled: Boolean, intervalSec: Int = 45): Boolean {
        val clamped = intervalSec.coerceIn(10, 600)
        val updated = synchronized(lock) {
            val current = tabStates[tabId] ?: return false
            tabStates[tabId] = current.copy(
                jsHeartbeatEnabled = enabled,
                heartbeatIntervalSec = clamped,
                updatedAt = System.currentTimeMillis()
            )
            true
        }
        if (updated) publishSnapshot()
        return updated
    }

    fun updateTabMetadata(
        tabId: String,
        url: String? = null,
        title: String? = null,
        isLoading: Boolean? = null,
        progress: Int? = null,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null
    ) {
        val changed = synchronized(lock) {
            val current = tabStates[tabId] ?: return
            tabStates[tabId] = current.copy(
                url = url ?: current.url,
                title = title ?: current.title,
                isLoading = isLoading ?: current.isLoading,
                progress = progress ?: current.progress,
                canGoBack = canGoBack ?: current.canGoBack,
                canGoForward = canGoForward ?: current.canGoForward,
                updatedAt = System.currentTimeMillis()
            )
            true
        }
        if (changed) publishSnapshot()
    }

    fun runDueHeartbeats(nowMs: Long = System.currentTimeMillis()): Int {
        val dueSessions = mutableListOf<Pair<String, ManagedBrowserSession>>()
        synchronized(lock) {
            if (paused) return 0
            for ((tabId, state) in tabStates) {
                if (state.keepAlive && state.jsHeartbeatEnabled) {
                    val elapsedMs = nowMs - state.lastHeartbeatMs
                    if (elapsedMs >= state.heartbeatIntervalSec * 1000L) {
                        val session = sessions[tabId]
                        if (session != null) {
                            tabStates[tabId] = state.copy(lastHeartbeatMs = nowMs)
                            dueSessions.add(tabId to session)
                        }
                    }
                }
            }
        }
        for ((_, session) in dueSessions) {
            session.triggerHeartbeat()
        }
        if (dueSessions.isNotEmpty()) {
            publishSnapshot()
        }
        return dueSessions.size
    }

    fun toSavedEntities(): List<SavedTabEntity> = synchronized(lock) {
        tabStates.values.map { it.toSavedEntity(isActive = it.tabId == activeTabId) }
    }

    fun closeAll() {
        val allSessions: List<ManagedBrowserSession>
        synchronized(lock) {
            allSessions = sessions.values.toList()
            sessions.clear()
            tabStates.clear()
            activeTabId = null
        }
        for (session in allSessions) {
            session.close()
        }
        publishSnapshot()
    }

    /**
     * Keeps active UI tab and all keep-alive tabs active even when UI Activity is detached.
     * When paused, non-UI background sessions are suspended cleanly.
     */
    private fun applySessionActivityLocked() {
        for ((tabId, session) in sessions) {
            val state = tabStates[tabId] ?: continue
            val isForegroundUiTab = uiAttached && (tabId == activeTabId)
            val isBackgroundKeepAlive = !paused && state.keepAlive
            session.setActive(isForegroundUiTab || isBackgroundKeepAlive)
        }
    }

    private fun publishSnapshot() {
        val next = synchronized(lock) {
            SessionPoolSnapshot(
                tabs = tabStates.values.toList(),
                activeTabId = activeTabId,
                uiAttached = uiAttached,
                paused = paused
            )
        }
        _snapshot.value = next
    }

    companion object {
        fun normalizeUrl(input: String): String {
            val trimmed = input.trim()
            if (trimmed.isBlank()) return "https://www.google.com"
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("about:", ignoreCase = true)
            ) {
                return trimmed
            }
            val looksLikeHost = trimmed.contains('.') && !trimmed.contains(' ')
            return if (looksLikeHost) {
                "https://$trimmed"
            } else {
                val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
                "https://www.google.com/search?q=$encoded"
            }
        }
    }
}
