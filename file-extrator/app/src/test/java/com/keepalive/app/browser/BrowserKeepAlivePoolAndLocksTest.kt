package com.keepalive.app.browser

import android.app.Application
import com.keepalive.app.browser.service.KeepAliveLockManager
import com.keepalive.app.browser.service.SystemLockDriver
import com.keepalive.app.browser.session.BrowserSessionPool
import com.keepalive.app.browser.session.ManagedBrowserSession
import com.keepalive.app.browser.session.SessionPoolSnapshot
import com.keepalive.app.data.entity.SavedTabEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeManagedSession(
    override val tabId: String,
    var desktopModeState: Boolean
) : ManagedBrowserSession {
    var lastUrl: String = ""
    var activeState: Boolean = false
    var isClosed: Boolean = false
    var heartbeatCount: Int = 0
    var reloadCount: Int = 0

    override fun loadUrl(url: String) {
        lastUrl = url
    }

    override fun reload() {
        reloadCount++
    }

    override fun stop() = Unit
    override fun goBack() = Unit
    override fun goForward() = Unit

    override fun setDesktopMode(enabled: Boolean) {
        desktopModeState = enabled
    }

    override fun setActive(active: Boolean) {
        activeState = active
    }

    override fun triggerHeartbeat() {
        heartbeatCount++
    }

    override fun close() {
        isClosed = true
        activeState = false
    }
}

private class FakeLockDriver : SystemLockDriver {
    override var isWakeLockHeld: Boolean = false
        private set
    override var isWifiLockHeld: Boolean = false
        private set

    var wakeAcquires: Int = 0
    var wakeReleases: Int = 0
    var wifiAcquires: Int = 0
    var wifiReleases: Int = 0

    override fun acquireWakeLock() {
        isWakeLockHeld = true
        wakeAcquires++
    }

    override fun releaseWakeLock() {
        isWakeLockHeld = false
        wakeReleases++
    }

    override fun acquireWifiLock() {
        isWifiLockHeld = true
        wifiAcquires++
    }

    override fun releaseWifiLock() {
        isWifiLockHeld = false
        wifiReleases++
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserKeepAlivePoolAndLocksTest {

    @Test
    fun testSessionPoolSurvivesUiDetachAndExecutesHeartbeats() {
        val created = LinkedHashMap<String, FakeManagedSession>()
        val pool = BrowserSessionPool { tabId, desktop ->
            FakeManagedSession(tabId, desktop).also { created[tabId] = it }
        }

        pool.setUiAttached(true)
        val colabTab = pool.createTab(
            initialUrl = "colab.research.google.com",
            keepAlive = true,
            desktopMode = true,
            jsHeartbeatEnabled = true
        )
        val newsTab = pool.createTab(
            initialUrl = "https://example.com/news",
            keepAlive = false,
            desktopMode = false,
            jsHeartbeatEnabled = false
        )

        val colabSession = created.getValue(colabTab.tabId)
        val newsSession = created.getValue(newsTab.tabId)

        assertEquals("https://colab.research.google.com", colabSession.lastUrl)
        assertTrue(colabSession.activeState)
        assertTrue(newsSession.activeState) // active foreground UI tab

        // UI Activity swiped away / detached:
        // keep-alive Colab tab stays active, non-pinned news tab suspends
        pool.setUiAttached(false)
        assertTrue("Pinned tab must stay active after UI detach", colabSession.activeState)
        assertFalse("Non-pinned tab should suspend after UI detach", newsSession.activeState)

        // JS heartbeat runs only for keep-alive + heartbeat-enabled tabs
        val firedFirst = pool.runDueHeartbeats(nowMs = 100_000L)
        assertEquals(1, firedFirst)
        assertEquals(1, colabSession.heartbeatCount)
        assertEquals(0, newsSession.heartbeatCount)

        // Calling again within interval does not double-fire
        assertEquals(0, pool.runDueHeartbeats(nowMs = 110_000L))

        // Calling after 45s fires again
        assertEquals(1, pool.runDueHeartbeats(nowMs = 150_000L))
        assertEquals(2, colabSession.heartbeatCount)

        // Pausing daemon suspends background keep-alive sessions and heartbeats
        pool.setPaused(true)
        assertFalse(colabSession.activeState)
        assertEquals(0, pool.runDueHeartbeats(nowMs = 250_000L))

        // Resuming restores keep-alive session activity
        pool.setPaused(false)
        assertTrue(colabSession.activeState)

        // Snapshot JSON round-trip & crash-safe tab restore
        val serialized = pool.snapshot.value.toJson()
        val parsed = SessionPoolSnapshot.fromJson(serialized)
        assertEquals(2, parsed.tabs.size)
        assertEquals(1, parsed.keepAliveCount)

        val restoredPool = BrowserSessionPool { tabId, desktop -> FakeManagedSession(tabId, desktop) }
        val saved = listOf(
            SavedTabEntity(
                tabId = "saved-1",
                url = "https://www.kaggle.com/code",
                title = "Kaggle",
                keepAlive = true,
                desktopMode = true,
                jsHeartbeatEnabled = true,
                heartbeatIntervalSec = 30,
                isActive = true,
                updatedAt = 5000L
            )
        )
        assertEquals(1, restoredPool.restoreTabs(saved))
        assertEquals("saved-1", restoredPool.snapshot.value.activeTabId)
        assertEquals(1, restoredPool.snapshot.value.keepAliveCount)

        pool.closeAll()
        assertTrue(colabSession.isClosed)
        assertTrue(newsSession.isClosed)
    }

    @Test
    fun testKeepAliveLockManagerLifecycle() {
        val driver = FakeLockDriver()
        val manager = KeepAliveLockManager(driver)

        // 0 keep-alive tabs -> no locks held
        manager.syncState(keepAliveTabCount = 0, paused = false)
        assertFalse(manager.isHoldingLocks)
        assertFalse(driver.isWakeLockHeld)
        assertFalse(driver.isWifiLockHeld)

        // 1 keep-alive tab -> acquires both WakeLock and WifiLock once
        manager.syncState(keepAliveTabCount = 1, paused = false)
        assertTrue(manager.isHoldingLocks)
        assertTrue(driver.isWakeLockHeld)
        assertTrue(driver.isWifiLockHeld)
        assertEquals(1, driver.wakeAcquires)
        assertEquals(1, driver.wifiAcquires)

        // Increasing to 2 tabs does not re-acquire redundantly
        manager.syncState(keepAliveTabCount = 2, paused = false)
        assertEquals(1, driver.wakeAcquires)
        assertEquals(1, driver.wifiAcquires)

        // Pausing releases both locks immediately
        manager.syncState(keepAliveTabCount = 2, paused = true)
        assertFalse(manager.isHoldingLocks)
        assertFalse(driver.isWakeLockHeld)
        assertFalse(driver.isWifiLockHeld)
        assertEquals(1, driver.wakeReleases)
        assertEquals(1, driver.wifiReleases)

        // Resuming re-acquires both locks
        manager.syncState(keepAliveTabCount = 2, paused = false)
        assertTrue(manager.isHoldingLocks)
        assertEquals(2, driver.wakeAcquires)

        // releaseAll cleans up unconditionally
        manager.releaseAll()
        assertFalse(manager.isHoldingLocks)
        assertFalse(driver.isWakeLockHeld)
        assertFalse(driver.isWifiLockHeld)
    }
}
