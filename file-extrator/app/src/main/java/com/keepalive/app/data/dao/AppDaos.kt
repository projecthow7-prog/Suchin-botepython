package com.keepalive.app.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.keepalive.app.data.entity.BookmarkEntity
import com.keepalive.app.data.entity.BrowserHistoryEntity
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.data.entity.GoogleLoginSiteEntity
import com.keepalive.app.data.entity.SavedTabEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BrowserHistoryDao {
    @Query("SELECT * FROM history ORDER BY visitedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<BrowserHistoryEntity>>

    @Query("SELECT * FROM history WHERE url = :url LIMIT 1")
    suspend fun findByUrl(url: String): BrowserHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: BrowserHistoryEntity): Long

    @Query("DELETE FROM history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM history")
    suspend fun clearAll()
}

@Dao
interface BookmarkDao {
    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE url = :url LIMIT 1")
    suspend fun findByUrl(url: String): BookmarkEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bookmark: BookmarkEntity): Long

    @Query("DELETE FROM bookmarks WHERE url = :url")
    suspend fun deleteByUrl(url: String)

    @Delete
    suspend fun delete(bookmark: BookmarkEntity)
}

@Dao
interface GoogleLoginSiteDao {
    @Query("SELECT * FROM google_login_sites ORDER BY lastLoginAt DESC")
    fun observeAll(): Flow<List<GoogleLoginSiteEntity>>

    @Query("SELECT * FROM google_login_sites WHERE targetDomain = :domain AND accountLabel = :accountLabel LIMIT 1")
    suspend fun findByDomainAndAccount(domain: String, accountLabel: String): GoogleLoginSiteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: GoogleLoginSiteEntity): Long

    @Query("DELETE FROM google_login_sites WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM google_login_sites")
    suspend fun clearAll()
}

@Dao
interface FolderRuleDao {
    @Query("SELECT * FROM folder_rules ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<FolderRuleEntity>>

    @Query("SELECT * FROM folder_rules WHERE enabled = 1 ORDER BY createdAt ASC")
    suspend fun getEnabledRules(): List<FolderRuleEntity>

    @Query("SELECT * FROM folder_rules WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): FolderRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: FolderRuleEntity): Long

    @Update
    suspend fun update(rule: FolderRuleEntity)

    @Query("UPDATE folder_rules SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM folder_rules WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface ExtractionLedgerDao {
    @Query("SELECT * FROM extraction_ledger ORDER BY extractedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 300): Flow<List<ExtractionLedgerEntity>>

    @Query("SELECT * FROM extraction_ledger WHERE ruleId = :ruleId AND sourcePath = :sourcePath LIMIT 1")
    suspend fun findByRuleAndSource(ruleId: Long, sourcePath: String): ExtractionLedgerEntity?

    @Query("SELECT * FROM extraction_ledger WHERE status = 'FAILED' OR status = 'DRM_PROTECTED' ORDER BY extractedAt DESC LIMIT :limit")
    fun observeFailures(limit: Int = 100): Flow<List<ExtractionLedgerEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ExtractionLedgerEntity): Long

    @Query("DELETE FROM extraction_ledger WHERE ruleId = :ruleId")
    suspend fun deleteByRuleId(ruleId: Long)

    @Query("DELETE FROM extraction_ledger")
    suspend fun clearAll()
}

@Dao
interface SavedTabDao {
    @Query("SELECT * FROM saved_tabs ORDER BY updatedAt ASC")
    suspend fun getAll(): List<SavedTabEntity>

    @Query("SELECT * FROM saved_tabs ORDER BY updatedAt ASC")
    fun observeAll(): Flow<List<SavedTabEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(tab: SavedTabEntity)

    @Query("DELETE FROM saved_tabs WHERE tabId = :tabId")
    suspend fun deleteById(tabId: String)

    @Query("DELETE FROM saved_tabs")
    suspend fun clearAll()
}
