package com.keepalive.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.data.entity.BookmarkEntity
import com.keepalive.app.data.entity.BrowserHistoryEntity
import com.keepalive.app.data.entity.GoogleLoginSiteEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

interface HistoryAuthRepository {
    fun observeHistory(limit: Int = 200): Flow<List<BrowserHistoryEntity>>
    fun observeBookmarks(): Flow<List<BookmarkEntity>>
    fun observeGoogleLoginSites(): Flow<List<GoogleLoginSiteEntity>>
    suspend fun deleteHistoryItem(id: Long)
    suspend fun clearHistory()
    suspend fun deleteBookmarkByUrl(url: String)
    suspend fun deleteGoogleLoginSite(id: Long)
    suspend fun clearGoogleLoginSites()
}

class RoomHistoryAuthRepository(private val database: AppDatabase) : HistoryAuthRepository {
    override fun observeHistory(limit: Int): Flow<List<BrowserHistoryEntity>> =
        database.browserHistoryDao().observeRecent(limit)

    override fun observeBookmarks(): Flow<List<BookmarkEntity>> =
        database.bookmarkDao().observeAll()

    override fun observeGoogleLoginSites(): Flow<List<GoogleLoginSiteEntity>> =
        database.googleLoginSiteDao().observeAll()

    override suspend fun deleteHistoryItem(id: Long) = database.browserHistoryDao().deleteById(id)
    override suspend fun clearHistory() = database.browserHistoryDao().clearAll()
    override suspend fun deleteBookmarkByUrl(url: String) = database.bookmarkDao().deleteByUrl(url)
    override suspend fun deleteGoogleLoginSite(id: Long) = database.googleLoginSiteDao().deleteById(id)
    override suspend fun clearGoogleLoginSites() = database.googleLoginSiteDao().clearAll()
}

enum class HistoryAuthTab {
    HISTORY,
    BOOKMARKS,
    GOOGLE_LOGINS
}

data class HistoryAuthUiState(
    val selectedTab: HistoryAuthTab = HistoryAuthTab.GOOGLE_LOGINS,
    val searchQuery: String = "",
    val history: List<BrowserHistoryEntity> = emptyList(),
    val bookmarks: List<BookmarkEntity> = emptyList(),
    val googleLoginSites: List<GoogleLoginSiteEntity> = emptyList()
) {
    val filteredHistory: List<BrowserHistoryEntity>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return history
            return history.filter {
                it.title.lowercase().contains(q) || it.url.lowercase().contains(q)
            }
        }

    val filteredBookmarks: List<BookmarkEntity>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return bookmarks
            return bookmarks.filter {
                it.title.lowercase().contains(q) ||
                    it.url.lowercase().contains(q) ||
                    it.folder.lowercase().contains(q)
            }
        }

    val filteredGoogleLogins: List<GoogleLoginSiteEntity>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return googleLoginSites
            return googleLoginSites.filter {
                it.targetDomain.lowercase().contains(q) ||
                    it.accountLabel.lowercase().contains(q) ||
                    it.loginUrl.lowercase().contains(q)
            }
        }
}

class HistoryAuthViewModel(
    private val repository: HistoryAuthRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(HistoryAuthUiState())
    val uiState: StateFlow<HistoryAuthUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.observeHistory(200).collect { items ->
                _uiState.update { it.copy(history = items) }
            }
        }
        viewModelScope.launch {
            repository.observeBookmarks().collect { items ->
                _uiState.update { it.copy(bookmarks = items) }
            }
        }
        viewModelScope.launch {
            repository.observeGoogleLoginSites().collect { items ->
                _uiState.update { it.copy(googleLoginSites = items) }
            }
        }
    }

    fun selectTab(tab: HistoryAuthTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun deleteHistoryItem(id: Long) {
        viewModelScope.launch { repository.deleteHistoryItem(id) }
    }

    fun clearHistory() {
        viewModelScope.launch { repository.clearHistory() }
    }

    fun deleteBookmark(url: String) {
        viewModelScope.launch { repository.deleteBookmarkByUrl(url) }
    }

    fun deleteGoogleLoginSite(id: Long) {
        viewModelScope.launch { repository.deleteGoogleLoginSite(id) }
    }

    fun clearGoogleLoginSites() {
        viewModelScope.launch { repository.clearGoogleLoginSites() }
    }
}
