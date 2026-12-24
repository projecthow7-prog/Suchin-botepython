package com.keepalive.app.watcher

import android.app.Application
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.extractor.engine.UniversalDocumentExtractor
import com.keepalive.app.extractor.watcher.ExtractionLedgerStore
import com.keepalive.app.extractor.watcher.FileStabilityGate
import com.keepalive.app.extractor.watcher.FolderWatcherEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private class InMemoryLedgerStore : ExtractionLedgerStore {
    private val seq = AtomicLong(1L)
    private val map = ConcurrentHashMap<String, ExtractionLedgerEntity>()

    override suspend fun findByRuleAndSource(ruleId: Long, sourcePath: String): ExtractionLedgerEntity? {
        return map["$ruleId:$sourcePath"]
    }

    override suspend fun upsert(entry: ExtractionLedgerEntity): Long {
        val id = if (entry.id > 0L) entry.id else seq.getAndIncrement()
        val stored = entry.copy(id = id)
        map["${entry.ruleId}:${entry.sourcePath}"] = stored
        return id
    }

    fun allEntries(): List<ExtractionLedgerEntity> = map.values.toList()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FolderWatcherEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var inputDir: File
    private lateinit var outputDir: File
    private lateinit var ledgerStore: InMemoryLedgerStore
    private lateinit var engine: FolderWatcherEngine

    @Before
    fun setUp() {
        inputDir = tempFolder.newFolder("watched_in")
        outputDir = tempFolder.newFolder("watched_out")
        ledgerStore = InMemoryLedgerStore()
        engine = FolderWatcherEngine(
            extractor = UniversalDocumentExtractor(),
            ledgerStore = ledgerStore,
            stabilityGate = FileStabilityGate(pollIntervalMs = 20L, stableChecksRequired = 2, maxWaitMs = 500L),
            debounceMs = 50L
        )
    }

    @Test
    fun testAutoConvertDeduplicateModifyAndMirrorSubfolders() = runBlocking {
        val rule = FolderRuleEntity(
            id = 1L,
            name = "Docs -> TXT",
            inputPath = inputDir.absolutePath,
            outputPath = outputDir.absolutePath,
            recursive = true,
            overwriteExisting = true,
            enabled = true,
            createdAt = System.currentTimeMillis()
        )

        // 1. Drop initial root file and nested subfolder file
        val rootDoc = File(inputDir, "notes.md").apply {
            writeText("# Initial Notes\nVersion 1", Charsets.UTF_8)
        }
        val nestedDir = File(inputDir, "projects/alpha").apply { mkdirs() }
        val nestedHtml = File(nestedDir, "spec.html").apply {
            writeText("<html><body><h1>Alpha Spec</h1><p>Nested mirroring test</p></body></html>", Charsets.UTF_8)
        }

        val firstScan = engine.scanRule(rule, waitForStability = true)
        assertEquals(2, firstScan.scanned)
        assertEquals(2, firstScan.extracted)
        assertEquals(0, firstScan.skipped)

        val outRoot = File(outputDir, "notes.txt")
        val outNested = File(outputDir, "projects/alpha/spec.txt")
        assertTrue(outRoot.exists())
        assertTrue(outNested.exists())
        assertTrue(outRoot.readText(Charsets.UTF_8).contains("Version 1"))
        assertTrue(outNested.readText(Charsets.UTF_8).contains("Nested mirroring test"))

        // 2. Second scan with identical files -> SHA-256 ledger must skip both
        val secondScan = engine.scanRule(rule, waitForStability = false)
        assertEquals(2, secondScan.scanned)
        assertEquals(0, secondScan.extracted)
        assertEquals(2, secondScan.skipped)

        // 3. Modify rootDoc -> must re-extract and overwrite output
        rootDoc.writeText("# Initial Notes\nVersion 2 Updated Content", Charsets.UTF_8)
        val thirdScan = engine.scanRule(rule, waitForStability = true)
        assertEquals(2, thirdScan.scanned)
        assertEquals(1, thirdScan.extracted)
        assertEquals(1, thirdScan.skipped)
        assertTrue(outRoot.readText(Charsets.UTF_8).contains("Version 2 Updated Content"))

        // 4. Verify overwriteExisting = false skips modified file when output already exists
        val noOverwriteRule = rule.copy(overwriteExisting = false)
        nestedHtml.writeText("<html><body><p>Modified but overwrite disabled</p></body></html>", Charsets.UTF_8)
        val fourthScan = engine.scanRule(noOverwriteRule, waitForStability = false)
        assertEquals(0, fourthScan.extracted)
        assertEquals(2, fourthScan.skipped)
        assertTrue(outNested.readText(Charsets.UTF_8).contains("Nested mirroring test"))

        // 5. Verify ledger entries recorded SUCCESS cleanly
        val rootLedger = ledgerStore.findByRuleAndSource(rule.id, rootDoc.canonicalPath)
        assertEquals(ExtractionStatus.SUCCESS, rootLedger?.status)
        engine.shutdown()
    }
}
