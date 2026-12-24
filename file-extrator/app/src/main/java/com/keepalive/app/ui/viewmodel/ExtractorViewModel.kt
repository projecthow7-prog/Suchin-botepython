package com.keepalive.app.ui.viewmodel

import android.os.Environment
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.extractor.watcher.FolderWatcherState
import com.keepalive.app.ipc.ExtractorIpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

interface ExtractorDaemonClient {
    fun send(message: Message): Boolean
}

class MessengerExtractorDaemonClient(
    private val serviceMessenger: Messenger
) : ExtractorDaemonClient {
    override fun send(message: Message): Boolean {
        return try {
            serviceMessenger.send(message)
            true
        } catch (_: RemoteException) {
            false
        }
    }
}

interface ExtractorRepository {
    fun observeRules(): Flow<List<FolderRuleEntity>>
    fun observeLedger(limit: Int = 300): Flow<List<ExtractionLedgerEntity>>
    fun observeFailures(limit: Int = 100): Flow<List<ExtractionLedgerEntity>>
    suspend fun upsertRule(rule: FolderRuleEntity): Long
    suspend fun setRuleEnabled(id: Long, enabled: Boolean)
    suspend fun deleteRule(id: Long)
    suspend fun clearLedger()
}

class RoomExtractorRepository(private val database: AppDatabase) : ExtractorRepository {
    override fun observeRules(): Flow<List<FolderRuleEntity>> = database.folderRuleDao().observeAll()
    override fun observeLedger(limit: Int): Flow<List<ExtractionLedgerEntity>> =
        database.extractionLedgerDao().observeRecent(limit)
    override fun observeFailures(limit: Int): Flow<List<ExtractionLedgerEntity>> =
        database.extractionLedgerDao().observeFailures(limit)

    override suspend fun upsertRule(rule: FolderRuleEntity): Long = database.folderRuleDao().upsert(rule)
    override suspend fun setRuleEnabled(id: Long, enabled: Boolean) =
        database.folderRuleDao().setEnabled(id, enabled)

    override suspend fun deleteRule(id: Long) {
        database.extractionLedgerDao().deleteByRuleId(id)
        database.folderRuleDao().deleteById(id)
    }

    override suspend fun clearLedger() = database.extractionLedgerDao().clearAll()
}

data class FileBrowserItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long
)

data class ExtractorUiState(
    val serviceConnected: Boolean = false,
    val watcherState: FolderWatcherState = FolderWatcherState(),
    val rules: List<FolderRuleEntity> = emptyList(),
    val ledgerEntries: List<ExtractionLedgerEntity> = emptyList(),
    val failureEntries: List<ExtractionLedgerEntity> = emptyList(),
    val currentBrowsePath: String = "",
    val browserItems: List<FileBrowserItem> = emptyList(),
    val draftRuleName: String = "",
    val draftInputPath: String = "",
    val draftOutputPath: String = "",
    val draftInputTreeUri: String? = null,
    val draftOutputTreeUri: String? = null,
    val draftRecursive: Boolean = true,
    val draftOverwrite: Boolean = true,
    val hasAllFilesAccess: Boolean = false,
    val statusMessage: String = ""
)

class ExtractorViewModel(
    private val repository: ExtractorRepository,
    initialBrowseDir: String = runCatching {
        Environment.getExternalStorageDirectory().absolutePath
    }.getOrDefault("/")
) : ViewModel() {

    private var daemonClient: ExtractorDaemonClient? = null
    private var replyMessenger: Messenger? = null

    private val _uiState = MutableStateFlow(
        ExtractorUiState(currentBrowsePath = initialBrowseDir)
    )
    val uiState: StateFlow<ExtractorUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.observeRules().collect { rules ->
                _uiState.update { it.copy(rules = rules) }
            }
        }
        viewModelScope.launch {
            repository.observeLedger(300).collect { ledger ->
                _uiState.update { it.copy(ledgerEntries = ledger) }
            }
        }
        viewModelScope.launch {
            repository.observeFailures(100).collect { failures ->
                _uiState.update { it.copy(failureEntries = failures) }
            }
        }
        browseDirectory(initialBrowseDir)
    }

    fun attachDaemon(client: ExtractorDaemonClient, replyTo: Messenger?) {
        daemonClient = client
        replyMessenger = replyTo
        _uiState.update { it.copy(serviceConnected = true) }
        client.send(ExtractorIpc.buildMessage(ExtractorIpc.MSG_REGISTER_CLIENT, replyTo))
    }

    fun detachDaemon() {
        val client = daemonClient
        val reply = replyMessenger
        if (client != null) {
            client.send(ExtractorIpc.buildMessage(ExtractorIpc.MSG_UNREGISTER_CLIENT, reply))
        }
        daemonClient = null
        replyMessenger = null
        _uiState.update { it.copy(serviceConnected = false) }
    }

    fun onDaemonStatusJson(rawJson: String) {
        val state = FolderWatcherState.fromJson(rawJson)
        _uiState.update { it.copy(watcherState = state) }
    }

    fun updateAllFilesAccess(granted: Boolean) {
        _uiState.update { it.copy(hasAllFilesAccess = granted) }
    }

    fun browseDirectory(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) {
                _uiState.update {
                    it.copy(
                        currentBrowsePath = path,
                        browserItems = emptyList(),
                        statusMessage = "Cannot open directory: $path"
                    )
                }
                return@launch
            }
            val rawChildren = dir.listFiles().orEmpty()
            val items = rawChildren
                .filter { !it.name.startsWith(".") }
                .sortedWith(
                    compareByDescending<File> { it.isDirectory }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
                .map { f ->
                    FileBrowserItem(
                        name = f.name,
                        path = f.absolutePath,
                        isDirectory = f.isDirectory,
                        sizeBytes = if (f.isFile) f.length() else 0L,
                        lastModified = f.lastModified()
                    )
                }
            _uiState.update {
                it.copy(
                    currentBrowsePath = dir.absolutePath,
                    browserItems = items
                )
            }
        }
    }

    fun navigateUpDirectory() {
        val current = File(_uiState.value.currentBrowsePath)
        val parent = current.parentFile ?: return
        browseDirectory(parent.absolutePath)
    }

    fun setDraftRuleName(name: String) {
        _uiState.update { it.copy(draftRuleName = name) }
    }

    fun setDraftInputPath(path: String) {
        _uiState.update {
            it.copy(
                draftInputPath = path,
                draftInputTreeUri = null,
                statusMessage = "Input folder set: $path"
            )
        }
    }

    fun setDraftOutputPath(path: String) {
        _uiState.update {
            it.copy(
                draftOutputPath = path,
                draftOutputTreeUri = null,
                statusMessage = "Output folder set: $path"
            )
        }
    }

    fun setDraftSafInputTree(uriString: String) {
        _uiState.update {
            it.copy(
                draftInputTreeUri = uriString,
                draftInputPath = uriString,
                statusMessage = "SAF Input folder selected"
            )
        }
    }

    fun setDraftSafOutputTree(uriString: String) {
        _uiState.update {
            it.copy(
                draftOutputTreeUri = uriString,
                draftOutputPath = uriString,
                statusMessage = "SAF Output folder selected"
            )
        }
    }

    fun setDraftRecursive(recursive: Boolean) {
        _uiState.update { it.copy(draftRecursive = recursive) }
    }

    fun setDraftOverwrite(overwrite: Boolean) {
        _uiState.update { it.copy(draftOverwrite = overwrite) }
    }

    fun saveDraftRule() {
        val state = _uiState.value
        val hasDirect = state.draftInputPath.isNotBlank() && state.draftOutputPath.isNotBlank()
        val hasSaf = !state.draftInputTreeUri.isNullOrBlank() && !state.draftOutputTreeUri.isNullOrBlank()
        if (!hasDirect && !hasSaf) {
            _uiState.update { it.copy(statusMessage = "Select both an Input Folder and an Output Folder first.") }
            return
        }

        val ruleName = state.draftRuleName.trim().ifBlank {
            val inLabel = File(state.draftInputPath).name.ifBlank { "Input" }
            val outLabel = File(state.draftOutputPath).name.ifBlank { "Output" }
            "$inLabel ->$outLabel"
        }

        viewModelScope.launch {
            repository.upsertRule(
                FolderRuleEntity(
                    name = ruleName,
                    inputPath = if (hasSaf) "" else state.draftInputPath.trim(),
                    outputPath = if (hasSaf) "" else state.draftOutputPath.trim(),
                    inputTreeUri = state.draftInputTreeUri,
                    outputTreeUri = state.draftOutputTreeUri,
                    recursive = state.draftRecursive,
                    overwriteExisting = state.draftOverwrite,
                    enabled = true,
                    createdAt = System.currentTimeMillis()
                )
            )
            _uiState.update {
                it.copy(
                    draftRuleName = "",
                    statusMessage = "Folder rule saved: $ruleName"
                )
            }
            daemonClient?.send(ExtractorIpc.buildMessage(ExtractorIpc.MSG_RELOAD_RULES))
        }
    }

    fun toggleRuleEnabled(ruleId: Long, enabled: Boolean) {
        viewModelScope.launch {
            repository.setRuleEnabled(ruleId, enabled)
            daemonClient?.send(ExtractorIpc.buildMessage(ExtractorIpc.MSG_RELOAD_RULES))
        }
    }

    fun deleteRule(ruleId: Long) {
        viewModelScope.launch {
            repository.deleteRule(ruleId)
            daemonClient?.send(ExtractorIpc.buildMessage(ExtractorIpc.MSG_RELOAD_RULES))
        }
    }

    fun scanAllNow() {
        daemonClient?.send(ExtractorIpc.buildMessage(ExtractorIpc.MSG_SCAN_ALL_NOW))
        _uiState.update { it.copy(statusMessage = "Triggered full scan across active folder rules") }
    }

    fun scanRuleNow(ruleId: Long) {
        daemonClient?.send(
            ExtractorIpc.buildMessage(ExtractorIpc.MSG_SCAN_RULE_NOW) {
                putLong(ExtractorIpc.KEY_RULE_ID, ruleId)
            }
        )
    }

    fun setWatcherPaused(paused: Boolean) {
        daemonClient?.send(
            ExtractorIpc.buildMessage(ExtractorIpc.MSG_SET_PAUSED) {
                putBoolean(ExtractorIpc.KEY_BOOL, paused)
            }
        )
    }

    fun clearLedger() {
        viewModelScope.launch {
            repository.clearLedger()
            _uiState.update { it.copy(statusMessage = "Extraction ledger cleared") }
        }
    }
}
