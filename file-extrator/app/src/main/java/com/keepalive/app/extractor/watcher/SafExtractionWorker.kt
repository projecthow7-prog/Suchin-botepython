package com.keepalive.app.extractor.watcher

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.keepalive.app.data.db.AppDatabase
import com.keepalive.app.data.entity.ExtractionLedgerEntity
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.data.entity.FolderRuleEntity
import com.keepalive.app.extractor.engine.AtomicTextWriter
import com.keepalive.app.extractor.engine.SupportedFormats
import com.keepalive.app.extractor.engine.UniversalDocumentExtractor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

class SafExtractionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val database = AppDatabase.getInstance(appContext)
    private val extractor = UniversalDocumentExtractor()

    override suspend fun doWork(): Result {
        val targetRuleId = inputData.getLong(KEY_RULE_ID, -1L)
        val rules = if (targetRuleId > 0L) {
            listOfNotNull(database.folderRuleDao().getById(targetRuleId))
        } else {
            database.folderRuleDao().getEnabledRules()
        }

        var extracted = 0
        var skipped = 0
        var failed = 0

        for (rule in rules) {
            if (!rule.enabled) continue
            val inputTreeUri = rule.inputTreeUri
            val outputTreeUri = rule.outputTreeUri
            if (!inputTreeUri.isNullOrBlank() && !outputTreeUri.isNullOrBlank()) {
                val summary = processSafRule(rule, Uri.parse(inputTreeUri), Uri.parse(outputTreeUri))
                extracted += summary.extracted
                skipped += summary.skipped
                failed += summary.failed + summary.drmProtected
            } else if (rule.inputPath.isNotBlank() && rule.outputPath.isNotBlank()) {
                val engine = FolderWatcherEngine(
                    extractor = extractor,
                    ledgerStore = RoomExtractionLedgerStore(database.extractionLedgerDao())
                )
                val summary = engine.scanRule(rule, waitForStability = false)
                extracted += summary.extracted
                skipped += summary.skipped
                failed += summary.failed + summary.drmProtected
                engine.shutdown()
            }
        }

        val output = Data.Builder()
            .putInt(KEY_EXTRACTED_COUNT, extracted)
            .putInt(KEY_SKIPPED_COUNT, skipped)
            .putInt(KEY_FAILED_COUNT, failed)
            .build()

        return Result.success(output)
    }

    private suspend fun processSafRule(
        rule: FolderRuleEntity,
        inputTreeUri: Uri,
        outputTreeUri: Uri
    ): FolderScanSummary {
        val inputRoot = DocumentFile.fromTreeUri(applicationContext, inputTreeUri)
            ?: return FolderScanSummary(failed = 1)
        val outputRoot = DocumentFile.fromTreeUri(applicationContext, outputTreeUri)
            ?: return FolderScanSummary(failed = 1)

        val stageDir = File(applicationContext.cacheDir, "saf_stage_${rule.id}").apply { mkdirs() }
        var scanned = 0
        var extracted = 0
        var skipped = 0
        var drm = 0
        var failed = 0

        try {
            val candidates = mutableListOf<Pair<DocumentFile, List<String>>>()
            collectSafDocuments(inputRoot, emptyList(), rule.recursive, candidates)

            for ((doc, relFolders) in candidates) {
                val name = doc.name ?: continue
                scanned++
                val uriStr = doc.uri.toString()
                val fileSize = doc.length()
                val lastMod = doc.lastModified()
                val targetFolder = resolveOrCreateSubdir(outputRoot, relFolders)
                if (targetFolder == null) {
                    failed++
                    continue
                }

                val txtName = txtOutputName(name)
                val existingOut = targetFolder.findFile(txtName)

                val stagedInput = File(stageDir, "in_${System.nanoTime()}_${sanitizeFileName(name)}")
                val stagedOutput = File(stageDir, "out_${System.nanoTime()}_$txtName")

                try {
                    val sha256 = copyUriToFileAndHash(doc.uri, stagedInput)
                    if (sha256.isEmpty()) {
                        failed++
                        continue
                    }

                    val ledgerDao = database.extractionLedgerDao()
                    val existingLedger = ledgerDao.findByRuleAndSource(rule.id, uriStr)
                    val isUnchanged = existingLedger != null &&
                        existingLedger.status == ExtractionStatus.SUCCESS &&
                        existingLedger.sha256 == sha256 &&
                        existingLedger.fileSize == fileSize &&
                        existingOut != null

                    if (isUnchanged) {
                        skipped++
                        continue
                    }

                    if (!rule.overwriteExisting && existingOut != null) {
                        ledgerDao.upsert(
                            ExtractionLedgerEntity(
                                id = existingLedger?.id ?: 0L,
                                ruleId = rule.id,
                                sourcePath = uriStr,
                                outputPath = existingOut.uri.toString(),
                                sha256 = sha256,
                                fileSize = fileSize,
                                lastModified = lastMod,
                                status = ExtractionStatus.SKIPPED,
                                errorMessage = "Output exists and overwrite is disabled",
                                extractedAt = System.currentTimeMillis()
                            )
                        )
                        skipped++
                        continue
                    }

                    val outcome = extractor.extractToFile(
                        sourceFile = stagedInput,
                        outputFile = stagedOutput,
                        precomputedSha256 = sha256
                    )

                    var finalOutputUri = existingOut?.uri?.toString().orEmpty()
                    var finalStatus = outcome.status
                    var finalError = outcome.errorMessage

                    if (outcome.status == ExtractionStatus.SUCCESS && stagedOutput.exists()) {
                        val writtenDoc = writeSafAtomic(targetFolder, txtName, stagedOutput, existingOut)
                        if (writtenDoc != null) {
                            finalOutputUri = writtenDoc.uri.toString()
                        } else {
                            finalStatus = ExtractionStatus.FAILED
                            finalError = "Failed writing extracted text to SAF destination"
                        }
                    }

                    ledgerDao.upsert(
                        ExtractionLedgerEntity(
                            id = existingLedger?.id ?: 0L,
                            ruleId = rule.id,
                            sourcePath = uriStr,
                            outputPath = finalOutputUri,
                            sha256 = outcome.sha256.ifEmpty { sha256 },
                            fileSize = fileSize,
                            lastModified = lastMod,
                            status = finalStatus,
                            errorMessage = finalError,
                            extractedAt = System.currentTimeMillis(),
                            durationMs = outcome.durationMs,
                            pageCount = outcome.pageCount,
                            ocrUsed = outcome.ocrUsed
                        )
                    )

                    when (finalStatus) {
                        ExtractionStatus.SUCCESS -> extracted++
                        ExtractionStatus.SKIPPED -> skipped++
                        ExtractionStatus.DRM_PROTECTED -> drm++
                        else -> failed++
                    }
                } finally {
                    if (stagedInput.exists()) stagedInput.delete()
                    if (stagedOutput.exists()) stagedOutput.delete()
                }
            }
        } finally {
            stageDir.deleteRecursively()
        }

        return FolderScanSummary(
            scanned = scanned,
            extracted = extracted,
            skipped = skipped,
            drmProtected = drm,
            failed = failed
        )
    }

    private fun collectSafDocuments(
        dir: DocumentFile,
        relPath: List<String>,
        recursive: Boolean,
        out: MutableList<Pair<DocumentFile, List<String>>>
    ) {
        val children = dir.listFiles()
        children.sortBy { it.name?.lowercase(Locale.ROOT).orEmpty() }
        for (child in children) {
            val name = child.name ?: continue
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                if (recursive) {
                    collectSafDocuments(child, relPath + name, true, out)
                }
            } else if (child.isFile) {
                val ext = SupportedFormats.extensionOf(name)
                if (ext in SupportedFormats.ALL_SUPPORTED) {
                    out.add(child to relPath)
                }
            }
        }
    }

    private fun resolveOrCreateSubdir(root: DocumentFile, relFolders: List<String>): DocumentFile? {
        var current: DocumentFile = root
        for (segment in relFolders) {
            val existing = current.findFile(segment)
            current = if (existing != null && existing.isDirectory) {
                existing
            } else {
                current.createDirectory(segment) ?: return null
            }
        }
        return current
    }

    private fun copyUriToFileAndHash(uri: Uri, dest: File): String {
        val input = applicationContext.contentResolver.openInputStream(uri) ?: return ""
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        return BufferedInputStream(input).use { bis ->
            FileOutputStream(dest, false).use { fos ->
                BufferedOutputStream(fos, 16 * 1024).use { bos ->
                    while (true) {
                        val read = bis.read(buf)
                        if (read <= 0) break
                        digest.update(buf, 0, read)
                        bos.write(buf, 0, read)
                    }
                    bos.flush()
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private fun writeSafAtomic(
        targetFolder: DocumentFile,
        finalName: String,
        stagedOutput: File,
        existingOut: DocumentFile?
    ): DocumentFile? {
        val tmpName = ".$finalName.tmp"
        targetFolder.findFile(tmpName)?.delete()
        val tmpDoc = targetFolder.createFile("text/plain", tmpName) ?: return null

        val copied = runCatching {
            val outStream = applicationContext.contentResolver.openOutputStream(tmpDoc.uri, "wt")
                ?: return@runCatching false
            BufferedOutputStream(outStream, 16 * 1024).use { bos ->
                FileInputStream(stagedOutput).use { fis ->
                    fis.copyTo(bos, 16 * 1024)
                }
                bos.flush()
            }
            true
        }.getOrDefault(false)

        if (!copied) {
            tmpDoc.delete()
            return null
        }

        existingOut?.delete()
        val renamed = runCatching { tmpDoc.renameTo(finalName) }.getOrDefault(false)
        if (renamed) {
            return targetFolder.findFile(finalName) ?: tmpDoc
        }

        // Fallback for document providers that disallow renameTo across hidden tmp prefix
        val directDoc = targetFolder.createFile("text/plain", finalName)
        if (directDoc == null) {
            tmpDoc.delete()
            return null
        }
        val directCopied = runCatching {
            val outStream = applicationContext.contentResolver.openOutputStream(directDoc.uri, "wt")
                ?: return@runCatching false
            BufferedOutputStream(outStream, 16 * 1024).use { bos ->
                FileInputStream(stagedOutput).use { fis ->
                    fis.copyTo(bos, 16 * 1024)
                }
                bos.flush()
            }
            true
        }.getOrDefault(false)
        tmpDoc.delete()
        if (!directCopied) {
            directDoc.delete()
            return null
        }
        return directDoc
    }

    private fun txtOutputName(sourceName: String): String {
        val lower = sourceName.lowercase(Locale.ROOT)
        val base = if (lower.endsWith(".fb2.zip")) {
            sourceName.dropLast(8)
        } else {
            val dot = sourceName.lastIndexOf('.')
            if (dot > 0) sourceName.substring(0, dot) else sourceName
        }
        return "$base.txt"
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
    }

    companion object {
        const val KEY_RULE_ID = "rule_id"
        const val KEY_EXTRACTED_COUNT = "extracted_count"
        const val KEY_SKIPPED_COUNT = "skipped_count"
        const val KEY_FAILED_COUNT = "failed_count"

        private const val PERIODIC_WORK_NAME = "keepalive_saf_folder_extraction"
        private const val ONE_TIME_WORK_NAME = "keepalive_saf_folder_extraction_now"

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SafExtractionWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun enqueueImmediate(context: Context, ruleId: Long = -1L) {
            val data = Data.Builder()
                .putLong(KEY_RULE_ID, ruleId)
                .build()
            val request = OneTimeWorkRequestBuilder<SafExtractionWorker>()
                .setInputData(data)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                ONE_TIME_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
