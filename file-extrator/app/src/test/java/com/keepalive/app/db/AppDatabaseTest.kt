package com.keepalive.app.db

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.data.entity.BookmarkEntity
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.data.entity.SavedTabEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppDatabaseTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun testHistoryBookmarksAndGoogleLoginDaos() = runBlocking {
        // History upsert & visitCount increment
        db.recordHistoryVisit("https://colab.research.google.com", "Google Colab", nowMs = 1000L)
        db.recordHistoryVisit("https://colab.research.google.com", "Colab Notebook", nowMs = 2000L)
        val history = db.browserHistoryDao().observeRecent(50).first()
        assertEquals(1, history.size)
        assertEquals("Colab Notebook", history.first().title)
        assertEquals(2, history.first().visitCount)
        assertEquals(2000L, history.first().visitedAt)

        // Bookmarks CRUD
        db.bookmarkDao().upsert(
            BookmarkEntity(
                url = "https://www.kaggle.com/code",
                title = "Kaggle Code",
                folder = "ML",
                createdAt = 1500L
            )
        )
        assertNotNull(db.bookmarkDao().findByUrl("https://www.kaggle.com/code"))
        db.bookmarkDao().deleteByUrl("https://www.kaggle.com/code")
        assertNull(db.bookmarkDao().findByUrl("https://www.kaggle.com/code"))

        // Google OAuth login site audit (metadata only, deduplicated by domain + accountLabel)
        db.recordGoogleLoginEvent(
            targetDomain = "kaggle.com",
            loginUrl = "https://accounts.google.com/o/oauth2/v2/auth",
            accountLabel = "dev@example.com",
            nowMs = 3000L
        )
        db.recordGoogleLoginEvent(
            targetDomain = "kaggle.com",
            loginUrl = "https://accounts.google.com/o/oauth2/v2/auth",
            accountLabel = "dev@example.com",
            nowMs = 4000L
        )
        val logins = db.googleLoginSiteDao().observeAll().first()
        assertEquals(1, logins.size)
        assertEquals("kaggle.com", logins.first().targetDomain)
        assertEquals("dev@example.com", logins.first().accountLabel)
        assertEquals(2, logins.first().loginCount)
    }

    @Test
    fun testFolderRulesExtractionLedgerAndSavedTabsDaos() = runBlocking {
        val ruleId = db.folderRuleDao().upsert(
            FolderRuleEntity(
                name = "Downloads to TXT",
                inputPath = "/storage/emulated/0/Download",
                outputPath = "/storage/emulated/0/Documents/TXT",
                recursive = true,
                overwriteExisting = true,
                enabled = true,
                createdAt = 1000L
            )
        )
        assertTrue(ruleId > 0L)
        assertEquals(1, db.folderRuleDao().getEnabledRules().size)

        db.folderRuleDao().setEnabled(ruleId, false)
        assertEquals(0, db.folderRuleDao().getEnabledRules().size)
        db.folderRuleDao().setEnabled(ruleId, true)

        // Extraction ledger insert, conflict replace, and failure query
        db.extractionLedgerDao().upsert(
            ExtractionLedgerEntity(
                ruleId = ruleId,
                sourcePath = "/storage/emulated/0/Download/report.pdf",
                outputPath = "/storage/emulated/0/Documents/TXT/report.txt",
                sha256 = "abc123",
                fileSize = 2048L,
                lastModified = 5000L,
                status = ExtractionStatus.SUCCESS,
                extractedAt = 6000L,
                durationMs = 45L,
                pageCount = 3,
                ocrUsed = false
            )
        )
        db.extractionLedgerDao().upsert(
            ExtractionLedgerEntity(
                ruleId = ruleId,
                sourcePath = "/storage/emulated/0/Download/drm.epub",
                outputPath = "",
                sha256 = "def456",
                fileSize = 4096L,
                lastModified = 5100L,
                status = ExtractionStatus.DRM_PROTECTED,
                errorMessage = "DRM_PROTECTED",
                extractedAt = 6100L
            )
        )
        val found = db.extractionLedgerDao().findByRuleAndSource(ruleId, "/storage/emulated/0/Download/report.pdf")
        assertNotNull(found)
        assertEquals("abc123", found?.sha256)
        assertEquals(1, db.extractionLedgerDao().observeFailures(50).first().size)

        // Saved tabs crash-safe persistence
        db.savedTabDao().upsert(
            SavedTabEntity(
                tabId = "tab-1",
                url = "https://colab.research.google.com",
                title = "Colab",
                keepAlive = true,
                desktopMode = true,
                jsHeartbeatEnabled = true,
                heartbeatIntervalSec = 30,
                isActive = true,
                updatedAt = 7000L
            )
        )
        val tabs = db.savedTabDao().getAll()
        assertEquals(1, tabs.size)
        assertTrue(tabs.first().keepAlive)
        assertTrue(tabs.first().desktopMode)
    }
}
