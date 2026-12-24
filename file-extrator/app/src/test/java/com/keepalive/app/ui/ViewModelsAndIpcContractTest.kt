package com.keepalive.app.ui

import android.app.Application
import android.os.Message
import com.keepalive.app.browser.inspector.NetworkLogEntry
import com.keepalive.app.browser.inspector.NetworkLogRingBuffer
import com.keepalive.app.browser.session.BrowserTabState
import com.keepalive.app.browser.session.SessionPoolSnapshot
import com.keepalive.app.data.entity.BookmarkEntity
import com.keepalive.app.data.entity.BrowserHistoryEntity
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.data.entity.GoogleLoginSiteEntity
import com.keepalive.app.extractor.watcher.FolderWatcherState
import com.keepalive.app.ipc.BrowserIpc
import com.keepalive.app.ipc.ExtractorIpc
import com.keepalive.app.ui.viewmodel.BookmarkStore
import com.keepalive.app.ui.viewmodel.BrowserDaemonClient
import com.keepalive.app.ui.viewmodel.BrowserViewModel
import com.keepalive.app.ui.viewmodel.ExtractorDaemonClient
import com.keepalive.app.ui.viewmodel.ExtractorRepository
import com.keepalive.app.ui.viewmodel.ExtractorViewModel
import com.keepalive.app.ui.viewmodel.HistoryAuthRepository
import com.keepalive.app.ui.viewmodel.HistoryAuthTab
import com.keepalive.app.ui.viewmodel.HistoryAuthViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class RecordingBrowserClient : BrowserDaemonClient {
    val sentMessages = mutableListOf<Message>()
    override fun send(message: Message): Boolean {
        sentMessages.add(Message.obtain(message))
        return true
    }
}

private class RecordingExtractorClient : ExtractorDaemonClient {
    val sentMessages = mutableListOf<Message>()
    override fun send(message: Message): Boolean {
        sentMessages.add(Message.obtain(message))
        return true
    }
}

private class FakeBookmarkStore : BookmarkStore {
    private val map = LinkedHashMap<String, BookmarkEntity>()
    override suspend fun findByUrl(url: String): BookmarkEntity? = map[url]
    override suspend fun upsert(bookmark: BookmarkEntity) {
        map[bookmark.url] = bookmark
    }
    override suspend fun deleteByUrl(url: String) {
        map.remove(url)
    }
}

private class FakeExtractorRepository : ExtractorRepository {
    val rulesFlow = MutableStateFlow<List<FolderRuleEntity>>(emptyList())
    val ledgerFlow = MutableStateFlow<List<ExtractionLedgerEntity>>(emptyList())
    val failuresFlow = MutableStateFlow<List<ExtractionLedgerEntity>>(emptyList())
    private var nextId = 1L

    override fun observeRules(): Flow<List<FolderRuleEntity>> = rulesFlow
    override fun observeLedger(limit: Int): Flow<List<ExtractionLedgerEntity>> = ledgerFlow
    override fun observeFailures(limit: Int): Flow<List<ExtractionLedgerEntity>> = failuresFlow

    override suspend fun upsertRule(rule: FolderRuleEntity): Long {
        val id = if (rule.id > 0L) rule.id else nextId++
        val saved = rule.copy(id = id)
        rulesFlow.value = rulesFlow.value.filterNot { it.id == id } + saved
        return id
    }

    override suspend fun setRuleEnabled(id: Long, enabled: Boolean) {
        rulesFlow.value = rulesFlow.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
    }

    override suspend fun deleteRule(id: Long) {
        rulesFlow.value = rulesFlow.value.filterNot { it.id == id }
    }

    override suspend fun clearLedger() {
        ledgerFlow.value = emptyList()
        failuresFlow.value = emptyList()
    }
}

private class FakeHistoryAuthRepository : HistoryAuthRepository {
    val historyFlow = MutableStateFlow(
        listOf(
            BrowserHistoryEntity(1L, "https://colab.research.google.com", "Colab GPU", 1000L, 3),
            BrowserHistoryEntity(2L, "https://developer.android.com", "Android Docs", 2000L, 1)
        )
    )
    val bookmarksFlow = MutableStateFlow(
        listOf(
            BookmarkEntity(1L, "https://www.kaggle.com/code", "Kaggle Notebooks", "ML", 1500L)
        )
    )
    val loginsFlow = MutableStateFlow(
        listOf(
            GoogleLoginSiteEntity(1L, "kaggle.com", "https://accounts.google.com/o/oauth2/auth", "dev@gmail.com", 3000L, 2),
            GoogleLoginSiteEntity(2L, "github.com", "https://accounts.google.com/o/oauth2/auth", "dev@gmail.com", 4000L, 1)
        )
    )

    override fun observeHistory(limit: Int): Flow<List<BrowserHistoryEntity>> = historyFlow
    override fun observeBookmarks(): Flow<List<BookmarkEntity>> = bookmarksFlow
    override fun observeGoogleLoginSites(): Flow<List<GoogleLoginSiteEntity>> = loginsFlow

    override suspend fun deleteHistoryItem(id: Long) {
        historyFlow.value = historyFlow.value.filterNot { it.id == id }
    }

    override suspend fun clearHistory() {
        historyFlow.value = emptyList()
    }

    override suspend fun deleteBookmarkByUrl(url: String) {
        bookmarksFlow.value = bookmarksFlow.value.filterNot { it.url == url }
    }

    override suspend fun deleteGoogleLoginSite(id: Long) {
        loginsFlow.value = loginsFlow.value.filterNot { it.id == id }
    }

    override suspend fun clearGoogleLoginSites() {
        loginsFlow.value = emptyList()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ViewModelsAndIpcContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testBrowserViewModelAndIpcContract() = runTest {
        val client = RecordingBrowserClient()
        val vm = BrowserViewModel(FakeBookmarkStore())

        vm.attachDaemon(client, null)
        assertTrue(vm.uiState.value.serviceConnected)
        assertEquals(BrowserIpc.MSG_REGISTER_CLIENT, client.sentMessages[0].what)
        assertEquals(BrowserIpc.MSG_SET_UI_ATTACHED, client.sentMessages[1].what)
        assertTrue(client.sentMessages[1].data.getBoolean(BrowserIpc.KEY_BOOL))

        val snap = SessionPoolSnapshot(
            tabs = listOf(
                BrowserTabState(
                    tabId = "t1",
                    url = "https://colab.research.google.com",
                    title = "Colab",
                    keepAlive = true
                )
            ),
            activeTabId = "t1",
            uiAttached = true,
            paused = false
        )
        vm.onDaemonSnapshotJson(snap.toJson())
        assertEquals(1, vm.uiState.value.tabs.size)
        assertEquals(1, vm.uiState.value.keepAliveCount)
        assertEquals("https://colab.research.google.com", vm.uiState.value.addressBarInput)

        // Toggle bookmark
        vm.toggleActiveTabBookmark()
        assertTrue(vm.uiState.value.activeTabBookmarked)
        vm.toggleActiveTabBookmark()
        assertFalse(vm.uiState.value.activeTabBookmarked)

        // Network logs filtering
        val ring = NetworkLogRingBuffer(10)
        ring.add(NetworkLogEntry("1", "https://colab.research.google.com/api", "POST", "xhr", 200, 12, 120))
        ring.add(NetworkLogEntry("2", "https://cdn.example.com/app.js", "GET", "script", 404, 8, 0))
        vm.onDaemonNetworkLogsJson(ring.serializeRecent(10))
        assertEquals(2, vm.uiState.value.networkLogs.size)
        vm.setNetworkFilter("404")
        assertEquals(1, vm.uiState.value.filteredNetworkLogs.size)
        assertEquals("2", vm.uiState.value.filteredNetworkLogs.first().requestId)

        // Keep-alive toggle IPC message
        vm.toggleKeepAlive("t1", false)
        val lastMsg = client.sentMessages.last()
        assertEquals(BrowserIpc.MSG_SET_KEEP_ALIVE, lastMsg.what)
        assertEquals("t1", lastMsg.data.getString(BrowserIpc.KEY_TAB_ID))
        assertFalse(lastMsg.data.getBoolean(BrowserIpc.KEY_BOOL))

        vm.detachDaemon()
        assertFalse(vm.uiState.value.serviceConnected)
    }

    @Test
    fun testExtractorViewModelAndIpcContract() = runTest {
        val repo = FakeExtractorRepository()
        val client = RecordingExtractorClient()
        val rootDir = tempFolder.newFolder("browse_root")
        val inDir = tempFolder.newFolder("rule_in")
        val outDir = tempFolder.newFolder("rule_out")

        val vm = ExtractorViewModel(repo, initialBrowseDir = rootDir.absolutePath)
        vm.attachDaemon(client, null)
        assertTrue(vm.uiState.value.serviceConnected)
        assertEquals(ExtractorIpc.MSG_REGISTER_CLIENT, client.sentMessages.first().what)

        vm.setDraftRuleName("Work Docs")
        vm.setDraftInputPath(inDir.absolutePath)
        vm.setDraftOutputPath(outDir.absolutePath)
        vm.saveDraftRule()

        assertEquals(1, vm.uiState.value.rules.size)
        assertEquals("Work Docs", vm.uiState.value.rules.first().name)
        assertEquals(ExtractorIpc.MSG_RELOAD_RULES, client.sentMessages.last().what)

        // Daemon status JSON update
        val status = FolderWatcherState(
            watching = true,
            activeRuleCount = 1,
            processedCount = 7,
            skippedCount = 3,
            drmCount = 1,
            failedCount = 0
        )
        vm.onDaemonStatusJson(status.toJson())
        assertTrue(vm.uiState.value.watcherState.watching)
        assertEquals(7, vm.uiState.value.watcherState.processedCount)

        // Scan all IPC
        vm.scanAllNow()
        assertEquals(ExtractorIpc.MSG_SCAN_ALL_NOW, client.sentMessages.last().what)

        // Ledger failure count propagation
        repo.failuresFlow.value = listOf(
            ExtractionLedgerEntity(1L, 1L, "/a/locked.epub", "", "h", 10L, 10L, ExtractionStatus.DRM_PROTECTED, "DRM", 100L)
        )
        assertEquals(1, vm.uiState.value.failureEntries.size)
    }

    @Test
    fun testHistoryAuthViewModelFilteringAndDeletion() = runTest {
        val repo = FakeHistoryAuthRepository()
        val vm = HistoryAuthViewModel(repo)

        assertEquals(HistoryAuthTab.GOOGLE_LOGINS, vm.uiState.value.selectedTab)
        assertEquals(2, vm.uiState.value.filteredGoogleLogins.size)

        vm.setSearchQuery("kaggle")
        assertEquals(1, vm.uiState.value.filteredGoogleLogins.size)
        assertEquals("kaggle.com", vm.uiState.value.filteredGoogleLogins.first().targetDomain)
        assertEquals(1, vm.uiState.value.filteredBookmarks.size)
        assertEquals(0, vm.uiState.value.filteredHistory.size)

        vm.setSearchQuery("")
        vm.deleteGoogleLoginSite(1L)
        assertEquals(1, vm.uiState.value.googleLoginSites.size)

        vm.selectTab(HistoryAuthTab.HISTORY)
        vm.clearHistory()
        assertEquals(0, vm.uiState.value.history.size)
    }
}
