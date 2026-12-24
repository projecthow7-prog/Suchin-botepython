package com.keepalive.app.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "history",
    indices = [
        Index(value = ["url"], unique = true),
        Index(value = ["visitedAt"])
    ]
)
data class BrowserHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val url: String,
    val title: String,
    val visitedAt: Long,
    val visitCount: Int = 1
)

@Entity(
    tableName = "bookmarks",
    indices = [Index(value = ["url"], unique = true)]
)
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val url: String,
    val title: String,
    val folder: String = "Default",
    val createdAt: Long
)

@Entity(
    tableName = "google_login_sites",
    indices = [
        Index(value = ["targetDomain", "accountLabel"], unique = true),
        Index(value = ["lastLoginAt"])
    ]
)
data class GoogleLoginSiteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val targetDomain: String,
    val loginUrl: String,
    val accountLabel: String,
    val lastLoginAt: Long,
    val loginCount: Int = 1
)

@Entity(
    tableName = "folder_rules",
    indices = [Index(value = ["inputPath", "outputPath"], unique = true)]
)
data class FolderRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val inputPath: String,
    val outputPath: String,
    val inputTreeUri: String? = null,
    val outputTreeUri: String? = null,
    val recursive: Boolean = true,
    val overwriteExisting: Boolean = true,
    val enabled: Boolean = true,
    val createdAt: Long
)

object ExtractionStatus {
    const val SUCCESS = "SUCCESS"
    const val SKIPPED = "SKIPPED"
    const val DRM_PROTECTED = "DRM_PROTECTED"
    const val FAILED = "FAILED"
}

@Entity(
    tableName = "extraction_ledger",
    indices = [
        Index(value = ["ruleId", "sourcePath"], unique = true),
        Index(value = ["sha256"]),
        Index(value = ["extractedAt"])
    ]
)
data class ExtractionLedgerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val ruleId: Long,
    val sourcePath: String,
    val outputPath: String,
    val sha256: String,
    val fileSize: Long,
    val lastModified: Long,
    val status: String,
    val errorMessage: String? = null,
    val extractedAt: Long,
    val durationMs: Long = 0L,
    val pageCount: Int = 0,
    val ocrUsed: Boolean = false
)

@Entity(tableName = "saved_tabs")
data class SavedTabEntity(
    @PrimaryKey val tabId: String,
    val url: String,
    val title: String,
    val keepAlive: Boolean = false,
    val desktopMode: Boolean = false,
    val jsHeartbeatEnabled: Boolean = false,
    val heartbeatIntervalSec: Int = 45,
    val isActive: Boolean = false,
    val updatedAt: Long
)
