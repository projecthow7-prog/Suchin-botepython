package com.keepalive.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.keepalive.app.data.dao.BookmarkDao
import com.keepalive.app.data.dao.BrowserHistoryDao
import com.keepalive.app.data.dao.ExtractionLedgerDao
import com.keepalive.app.data.dao.FolderRuleDao
import com.keepalive.app.data.dao.GoogleLoginSiteDao
import com.keepalive.app.data.dao.SavedTabDao
import com.keepalive.app.data.entity.BookmarkEntity
import com.keepalive.app.data.entity.BrowserHistoryEntity
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.data.entity.GoogleLoginSiteEntity
import com.keepalive.app.data.entity.SavedTabEntity

@Database(
    entities = [
        BrowserHistoryEntity::class,
        BookmarkEntity::class,
        GoogleLoginSiteEntity::class,
        FolderRuleEntity::class,
        ExtractionLedgerEntity::class,
        SavedTabEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun browserHistoryDao(): BrowserHistoryDao
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun googleLoginSiteDao(): GoogleLoginSiteDao
    abstract fun folderRuleDao(): FolderRuleDao
    abstract fun extractionLedgerDao(): ExtractionLedgerDao
    abstract fun savedTabDao(): SavedTabDao

    suspend fun recordHistoryVisit(url: String, title: String, nowMs: Long = System.currentTimeMillis()) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank() || cleanUrl.startsWith("about:")) return
        val dao = browserHistoryDao()
        val existing = dao.findByUrl(cleanUrl)
        val updated = if (existing != null) {
            existing.copy(
                title = title.ifBlank { existing.title },
                visitedAt = nowMs,
                visitCount = existing.visitCount + 1
            )
        } else {
            BrowserHistoryEntity(
                url = cleanUrl,
                title = title.ifBlank { cleanUrl },
                visitedAt = nowMs,
                visitCount = 1
            )
        }
        dao.upsert(updated)
    }

    suspend fun recordGoogleLoginEvent(
        targetDomain: String,
        loginUrl: String,
        accountLabel: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cleanDomain = targetDomain.trim().lowercase()
        if (cleanDomain.isBlank()) return
        val cleanLabel = accountLabel.trim().ifBlank { "Google Account" }
        val dao = googleLoginSiteDao()
        val existing = dao.findByDomainAndAccount(cleanDomain, cleanLabel)
        val updated = if (existing != null) {
            existing.copy(
                loginUrl = loginUrl,
                lastLoginAt = nowMs,
                loginCount = existing.loginCount + 1
            )
        } else {
            GoogleLoginSiteEntity(
                targetDomain = cleanDomain,
                loginUrl = loginUrl,
                accountLabel = cleanLabel,
                lastLoginAt = nowMs,
                loginCount = 1
            )
        }
        dao.upsert(updated)
    }

    companion object {
        private const val DB_NAME = "keepalive_browser_extractor.db"

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }

        private fun buildDatabase(appContext: Context): AppDatabase {
            return Room.databaseBuilder(appContext, AppDatabase::class.java, DB_NAME)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .enableMultiInstanceInvalidation()
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
