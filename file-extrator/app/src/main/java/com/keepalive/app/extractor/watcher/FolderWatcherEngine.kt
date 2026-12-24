package com.keepalive.app.extractor.watcher

import android.os.Build
import android.os.FileObserver
import com.keepalive.app.data.dao.ExtractionLedgerDao
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.extractor.engine.AtomicTextWriter
import com.keepalive.app.extractor.engine.ExtractionOutcome
import com.keepalive.app.extractor.engine.SupportedFormats
import com.keepalive.app.extractor.engine.UniversalDocumentExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

interface ExtractionLedgerStore {
    suspend fun findByRuleAndSource(ruleId: Long, sourcePath: String): ExtractionLedgerEntity?
    suspend fun upsert(entry: ExtractionLedgerEntity): Long
}

class RoomExtractionLedgerStore(private val dao: ExtractionLedgerDao) : ExtractionLedgerStore {
    override suspend fun findByRuleAndSource(ruleId: Long, sourcePath: String): ExtractionLedgerEntity? {
        return dao.findByRuleAndSource(ruleId, sourcePath)
    }

    override suspend fun upsert(entry: ExtractionLedgerEntity): Long {
        return dao.upsert(entry)
    }
}

data class FolderScanSummary(
    val scanned: Int = 0,
    val extracted: Int = 0,
    val skipped: Int = 0,
    val drmProtected: Int = 0,
    val failed: Int = 0
)

data class FolderWatcherState(
    val watching: Boolean = false,
    val paused: Boolean = false,
    val activeRuleCount: Int = 0,
    val queueSize: Int = 0,
    val currentFile: String = "",
    val processedCount: Int = 0,
    val skippedCount: Int = 0,
    val drmCount: Int = 0,
    val failedCount: Int = 0,
    val lastError: String = ""
) {
    fun toJson(): String = JSONObject().apply {
        put("watching", watching)
        put("paused", paused)
        put("activeRuleCount", activeRuleCount)
        put("queueSize", queueSize)
        put("currentFile", currentFile)
        put("processedCount", processedCount)
        put("skippedCount", skippedCount)
        put("drmCount", drmCount)
        put("failedCount", failedCount)
        put("lastError", lastError)
    }.toString()

    companion object {
        fun fromJson(raw: String): FolderWatcherState {
            if (raw.isBlank()) return FolderWatcherState()
            return try {
                val obj = JSONObject(raw)
                FolderWatcherState(
                    watching = obj.optBoolean("watching", false),
                    paused = obj.optBoolean("paused", false),
                    activeRuleCount = obj.optInt("activeRuleCount", 0),
                    queueSize = obj.optInt("queueSize", 0),
                    currentFile = obj.optString("currentFile", ""),
                    processedCount = obj.optInt("processedCount", 0),
                    skippedCount = obj.optInt("skippedCount", 0),
                    drmCount = obj.optInt("drmCount", 0),
                    failedCount = obj.optInt("failedCount", 0),
                    lastError = obj.optString("lastError", "")
                )
            } catch (_: Exception) {
                FolderWatcherState()
            }
        }
    }
}

class FileStabilityGate(
    private val pollIntervalMs: Long = 250L,
    private val stableChecksRequired: Int = 2,
    private val maxWaitMs: Long = 5_000L
) {
    suspend fun awaitStable(file: File): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastSize = -1L
        var lastModified = -1L
        var stableCount = 0

        while (System.currentTimeMillis() <= deadline) {
            if (!file.exists() || !file.isFile) {
                return false
            }
            val size = file.length()
            val mod = file.lastModified()
            if (size == lastSize && mod == lastModified) {
                stableCount++
                if (stableCount >= stableChecksRequired) {
                    return true
                }
            } else {
                lastSize = size
                lastModified = mod
                stableCount = 1
            }
            delay(pollIntervalMs)
        }
        return file.exists() && file.isFile
    }
}

class FolderWatcherEngine(
    private val extractor: UniversalDocumentExtractor,
    private val ledgerStore: ExtractionLedgerStore,
    private val stabilityGate: FileStabilityGate = FileStabilityGate(),
    private val debounceMs: Long = 350L
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val observers = ConcurrentHashMap<String, FileObserver>()
    private val activeRules = ConcurrentHashMap<Long, FolderRuleEntity>()
    private val pendingJobs = ConcurrentHashMap<String, Job>()
    private val fileLocks = ConcurrentHashMap<String, Mutex>()

    private val _state = MutableStateFlow(FolderWatcherState())
    val state: StateFlow<FolderWatcherState> = _state.asStateFlow()

    @Volatile
    private var paused: Boolean = false

    fun setPaused(isPaused: Boolean) {
        paused = isPaused
        _state.update { it.copy(paused = isPaused) }
    }

    fun startWatching(rules: List<FolderRuleEntity>) {
        stopWatching()
        var validRuleCount = 0
        for (rule in rules) {
            if (!rule.enabled || rule.inputPath.isBlank() || rule.outputPath.isBlank()) continue
            val inputDir = File(rule.inputPath)
            if (!inputDir.exists() || !inputDir.isDirectory) continue
            activeRules[rule.id] = rule
            registerObserversRecursive(rule, inputDir)
            validRuleCount++
        }
        _state.update {
            it.copy(
                watching = validRuleCount > 0,
                activeRuleCount = validRuleCount
            )
        }
    }

    fun stopWatching() {
        pendingJobs.values.forEach { it.cancel() }
        pendingJobs.clear()
        observers.values.forEach { observer ->
            runCatching { observer.stopWatching() }
        }
        observers.clear()
        activeRules.clear()
        _state.update {
            it.copy(
                watching = false,
                activeRuleCount = 0,
                queueSize = 0,
                currentFile = ""
            )
        }
    }

    fun shutdown() {
        stopWatching()
        scope.cancel()
    }

    suspend fun scanAllRules(rules: List<FolderRuleEntity>, waitForStability: Boolean = false): FolderScanSummary {
        var total = FolderScanSummary()
        for (rule in rules) {
            if (!rule.enabled || rule.inputPath.isBlank() || rule.outputPath.isBlank()) continue
            val summary = scanRule(rule, waitForStability = waitForStability)
            total = FolderScanSummary(
                scanned = total.scanned + summary.scanned,
                extracted = total.extracted + summary.extracted,
                skipped = total.skipped + summary.skipped,
                drmProtected = total.drmProtected + summary.drmProtected,
                failed = total.failed + summary.failed
            )
        }
        return total
    }

    suspend fun scanRule(rule: FolderRuleEntity, waitForStability: Boolean = false): FolderScanSummary {
        val inputDir = File(rule.inputPath)
        val outputDir = File(rule.outputPath)
        if (!inputDir.exists() || !inputDir.isDirectory) {
            _state.update { it.copy(lastError = "Input folder missing: ${rule.inputPath}") }
            return FolderScanSummary(failed = 1)
        }
        if (!outputDir.exists()) {
            outputDir.mkdirs()
        }

        val canonicalInput = inputDir.canonicalFile
        val canonicalOutput = outputDir.canonicalFile
        val candidates = collectCandidateFiles(canonicalInput, canonicalOutput, rule.recursive)

        var extracted = 0
        var skipped = 0
        var drm = 0
        var failed = 0

        for (file in candidates) {
            if (paused) break
            val outcome = processSingleFile(
                rule = rule,
                sourceFile = file,
                rootInputDir = canonicalInput,
                waitForStability = waitForStability
            )
            when (outcome.status) {
                ExtractionStatus.SUCCESS -> extracted++
                ExtractionStatus.SKIPPED -> skipped++
                ExtractionStatus.DRM_PROTECTED -> drm++
                ExtractionStatus.FAILED -> failed++
            }
        }

        return FolderScanSummary(
            scanned = candidates.size,
            extracted = extracted,
            skipped = skipped,
            drmProtected = drm,
            failed = failed
        )
    }

    suspend fun processSingleFile(
        rule: FolderRuleEntity,
        sourceFile: File,
        rootInputDir: File,
        waitForStability: Boolean = true
    ): ExtractionOutcome {
        val canonicalInput = rootInputDir.canonicalFile
        val canonicalOutput = File(rule.outputPath).canonicalFile

        if (!sourceFile.exists() || !sourceFile.isFile) {
            return ExtractionOutcome(
                status = ExtractionStatus.SKIPPED,
                errorMessage = "File disappeared before processing"
            )
        }

        if (isIgnoredTempFile(sourceFile) || !SupportedFormats.isSupported(sourceFile)) {
            return ExtractionOutcome(status = ExtractionStatus.SKIPPED)
        }

        val canonicalSource = sourceFile.canonicalFile
        if (isInsideDirectory(canonicalSource, canonicalOutput) && canonicalOutput != canonicalInput) {
            return ExtractionOutcome(status = ExtractionStatus.SKIPPED)
        }

        if (!rule.recursive && canonicalSource.parentFile != canonicalInput) {
            return ExtractionOutcome(status = ExtractionStatus.SKIPPED)
        }

        val mutex = fileLocks.computeIfAbsent("${rule.id}:${canonicalSource.path}") { Mutex() }
        return mutex.withLock {
            if (waitForStability && !stabilityGate.awaitStable(canonicalSource)) {
                return@withLock ExtractionOutcome(
                    status = ExtractionStatus.SKIPPED,
                    errorMessage = "File unstable or removed"
                )
            }

            _state.update { it.copy(currentFile = canonicalSource.name) }

            val fileSize = canonicalSource.length()
            val lastModified = canonicalSource.lastModified()
            val sha256 = runCatching { AtomicTextWriter.computeSha256(canonicalSource) }.getOrDefault("")
            val outputFile = SupportedFormats.outputTxtFileFor(
                sourceFile = canonicalSource,
                outputDir = canonicalOutput,
                sourceRootDir = if (rule.recursive) canonicalInput else null
            )

            val existing = ledgerStore.findByRuleAndSource(rule.id, canonicalSource.path)
            val alreadyProcessedIdentical = existing != null &&
                existing.status == ExtractionStatus.SUCCESS &&
                sha256.isNotEmpty() &&
                existing.sha256 == sha256 &&
                existing.fileSize == fileSize &&
                outputFile.exists()

            if (alreadyProcessedIdentical) {
                _state.update {
                    it.copy(
                        skippedCount = it.skippedCount + 1,
                        currentFile = ""
                    )
                }
                return@withLock AtomicTextWriter.skippedResult(sha256, outputFile, 0L)
            }

            if (!rule.overwriteExisting && outputFile.exists()) {
                ledgerStore.upsert(
                    ExtractionLedgerEntity(
                        id = existing?.id ?: 0L,
                        ruleId = rule.id,
                        sourcePath = canonicalSource.path,
                        outputPath = outputFile.path,
                        sha256 = sha256,
                        fileSize = fileSize,
                        lastModified = lastModified,
                        status = ExtractionStatus.SKIPPED,
                        errorMessage = "Output exists and overwrite is disabled",
                        extractedAt = System.currentTimeMillis()
                    )
                )
                _state.update {
                    it.copy(
                        skippedCount = it.skippedCount + 1,
                        currentFile = ""
                    )
                }
                return@withLock AtomicTextWriter.skippedResult(sha256, outputFile, 0L)
            }

            val outcome = extractor.extractToFile(
                sourceFile = canonicalSource,
                outputFile = outputFile,
                precomputedSha256 = sha256.ifEmpty { null }
            )

            ledgerStore.upsert(
                ExtractionLedgerEntity(
                    id = existing?.id ?: 0L,
                    ruleId = rule.id,
                    sourcePath = canonicalSource.path,
                    outputPath = outputFile.path,
                    sha256 = outcome.sha256.ifEmpty { sha256 },
                    fileSize = fileSize,
                    lastModified = lastModified,
                    status = outcome.status,
                    errorMessage = outcome.errorMessage,
                    extractedAt = System.currentTimeMillis(),
                    durationMs = outcome.durationMs,
                    pageCount = outcome.pageCount,
                    ocrUsed = outcome.ocrUsed
                )
            )

            _state.update { prev ->
                when (outcome.status) {
                    ExtractionStatus.SUCCESS -> prev.copy(
                        processedCount = prev.processedCount + 1,
                        currentFile = ""
                    )
                    ExtractionStatus.SKIPPED -> prev.copy(
                        skippedCount = prev.skippedCount + 1,
                        currentFile = ""
                    )
                    ExtractionStatus.DRM_PROTECTED -> prev.copy(
                        drmCount = prev.drmCount + 1,
                        lastError = "${canonicalSource.name}: ${outcome.errorMessage.orEmpty()}",
                        currentFile = ""
                    )
                    else -> prev.copy(
                        failedCount = prev.failedCount + 1,
                        lastError = "${canonicalSource.name}: ${outcome.errorMessage.orEmpty()}",
                        currentFile = ""
                    )
                }
            }

            outcome
        }
    }

    private fun registerObserversRecursive(rule: FolderRuleEntity, dir: File) {
        val canonicalDir = runCatching { dir.canonicalFile }.getOrDefault(dir)
        val key = "${rule.id}:${canonicalDir.path}"
        if (observers.containsKey(key)) return

        val canonicalOutput = runCatching { File(rule.outputPath).canonicalFile }.getOrNull()
        val canonicalInput = runCatching { File(rule.inputPath).canonicalFile }.getOrDefault(canonicalDir)
        if (canonicalOutput != null && canonicalOutput != canonicalInput && isInsideDirectory(canonicalDir, canonicalOutput)) {
            return
        }

        val mask = FileObserver.CLOSE_WRITE or
            FileObserver.MOVED_TO or
            FileObserver.CREATE or
            FileObserver.MODIFY

        val observer = createCompatFileObserver(canonicalDir, mask) { event, relativePath ->
            if (relativePath.isNullOrBlank()) return@createCompatFileObserver
            val target = File(canonicalDir, relativePath)
            val isDirEvent = (event and IN_ISDIR) != 0 || target.isDirectory
            if (isDirEvent && rule.recursive) {
                if ((event and (FileObserver.CREATE or FileObserver.MOVED_TO)) != 0) {
                    registerObserversRecursive(rule, target)
                }
                return@createCompatFileObserver
            }
            if (isIgnoredTempFile(target) || !SupportedFormats.isSupported(target)) {
                return@createCompatFileObserver
            }
            enqueueDebounced(rule, target)
        }

        observer.startWatching()
        observers[key] = observer

        if (rule.recursive) {
            canonicalDir.listFiles()?.forEach { child ->
                if (child.isDirectory && !child.name.startsWith(".")) {
                    registerObserversRecursive(rule, child)
                }
            }
        }
    }

    private fun enqueueDebounced(rule: FolderRuleEntity, file: File) {
        val jobKey = "${rule.id}:${file.absolutePath}"
        pendingJobs.remove(jobKey)?.cancel()
        val job = scope.launch {
            delay(debounceMs)
            if (paused) {
                pendingJobs.remove(jobKey)
                _state.update { it.copy(queueSize = pendingJobs.size) }
                return@launch
            }
            try {
                processSingleFile(
                    rule = rule,
                    sourceFile = file,
                    rootInputDir = File(rule.inputPath),
                    waitForStability = true
                )
            } finally {
                pendingJobs.remove(jobKey)
                _state.update { it.copy(queueSize = pendingJobs.size) }
            }
        }
        pendingJobs[jobKey] = job
        _state.update { it.copy(queueSize = pendingJobs.size) }
    }

    private fun collectCandidateFiles(inputDir: File, outputDir: File, recursive: Boolean): List<File> {
        val results = mutableListOf<File>()
        val protectOutputSubtree = outputDir != inputDir && isInsideDirectory(outputDir, inputDir)

        fun walk(dir: File) {
            val entries = dir.listFiles() ?: return
            entries.sortBy { it.name.lowercase(Locale.ROOT) }
            for (entry in entries) {
                if (entry.isDirectory) {
                    if (entry.name.startsWith(".")) continue
                    if (protectOutputSubtree && entry.canonicalFile == outputDir) continue
                    if (recursive) walk(entry)
                } else if (entry.isFile && !isIgnoredTempFile(entry) && SupportedFormats.isSupported(entry)) {
                    results.add(entry)
                }
            }
        }

        walk(inputDir)
        return results
    }

    private fun isIgnoredTempFile(file: File): Boolean {
        val name = file.name.lowercase(Locale.ROOT)
        return (name.startsWith(".") && name.endsWith(".tmp")) ||
            name.endsWith(".part") ||
            name.endsWith(".crdownload") ||
            name.endsWith(".tmp")
    }

    private fun isInsideDirectory(candidate: File, parentDir: File): Boolean {
        val cPath = runCatching { candidate.canonicalFile.toPath() }.getOrNull() ?: return false
        val pPath = runCatching { parentDir.canonicalFile.toPath() }.getOrNull() ?: return false
        return cPath.startsWith(pPath)
    }

    private fun createCompatFileObserver(
        dir: File,
        mask: Int,
        onEventCallback: (event: Int, path: String?) -> Unit
    ): FileObserver {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    onEventCallback(event, path)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    onEventCallback(event, path)
                }
            }
        }
    }

    companion object {
        private const val IN_ISDIR = 0x40000000
    }
}
