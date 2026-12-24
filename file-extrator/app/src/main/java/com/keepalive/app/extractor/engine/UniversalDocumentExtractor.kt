package com.keepalive.app.extractor.engine

import com.keepalive.app.data.entity.ExtractionStatus
import java.io.File
import java.util.Locale

class UniversalDocumentExtractor(
    private val pdfOcrExtractor: PdfOcrExtractor = PdfOcrExtractor()
) {

    fun extractToFile(
        sourceFile: File,
        outputFile: File,
        precomputedSha256: String? = null
    ): ExtractionOutcome {
        val startMs = System.currentTimeMillis()
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return ExtractionOutcome(
                status = ExtractionStatus.FAILED,
                outputFile = outputFile,
                durationMs = System.currentTimeMillis() - startMs,
                errorCode = "FILE_NOT_FOUND",
                errorMessage = "Source file does not exist: ${sourceFile.absolutePath}"
            )
        }

        val sha256 = precomputedSha256 ?: runCatching {
            AtomicTextWriter.computeSha256(sourceFile)
        }.getOrDefault("")

        val ext = SupportedFormats.extensionOf(sourceFile).lowercase(Locale.ROOT)

        return try {
            val (rawText, pageCount, ocrUsed) = routeByExtension(sourceFile, ext)
            val normalized = AtomicTextWriter.normalizeText(rawText)
            val writtenFile = AtomicTextWriter.writeAtomicUtf8(outputFile, normalized)
            ExtractionOutcome(
                status = ExtractionStatus.SUCCESS,
                text = normalized,
                outputFile = writtenFile,
                pageCount = pageCount,
                ocrUsed = ocrUsed,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        } catch (drm: DrmProtectedException) {
            ExtractionOutcome(
                status = ExtractionStatus.DRM_PROTECTED,
                outputFile = outputFile,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                errorCode = "DRM_PROTECTED",
                errorMessage = drm.message ?: "File is DRM-protected or encrypted"
            )
        } catch (corrupt: CorruptDocumentException) {
            ExtractionOutcome(
                status = ExtractionStatus.FAILED,
                outputFile = outputFile,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                errorCode = "CORRUPT_FILE",
                errorMessage = corrupt.message ?: "Document structure is corrupt or invalid"
            )
        } catch (ex: Exception) {
            ExtractionOutcome(
                status = ExtractionStatus.FAILED,
                outputFile = outputFile,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                errorCode = "EXTRACTION_ERROR",
                errorMessage = ex.message ?: ex.javaClass.simpleName
            )
        }
    }

    fun extractTextOnly(sourceFile: File): ExtractionOutcome {
        val startMs = System.currentTimeMillis()
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return ExtractionOutcome(
                status = ExtractionStatus.FAILED,
                durationMs = System.currentTimeMillis() - startMs,
                errorCode = "FILE_NOT_FOUND",
                errorMessage = "Source file does not exist: ${sourceFile.absolutePath}"
            )
        }

        val sha256 = runCatching { AtomicTextWriter.computeSha256(sourceFile) }.getOrDefault("")
        val ext = SupportedFormats.extensionOf(sourceFile).lowercase(Locale.ROOT)

        return try {
            val (rawText, pageCount, ocrUsed) = routeByExtension(sourceFile, ext)
            val normalized = AtomicTextWriter.normalizeText(rawText)
            ExtractionOutcome(
                status = ExtractionStatus.SUCCESS,
                text = normalized,
                pageCount = pageCount,
                ocrUsed = ocrUsed,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        } catch (drm: DrmProtectedException) {
            ExtractionOutcome(
                status = ExtractionStatus.DRM_PROTECTED,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                errorCode = "DRM_PROTECTED",
                errorMessage = drm.message ?: "File is DRM-protected or encrypted"
            )
        } catch (corrupt: CorruptDocumentException) {
            ExtractionOutcome(
                status = ExtractionStatus.FAILED,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                errorCode = "CORRUPT_FILE",
                errorMessage = corrupt.message ?: "Document structure is corrupt or invalid"
            )
        } catch (ex: Exception) {
            ExtractionOutcome(
                status = ExtractionStatus.FAILED,
                sha256 = sha256,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                errorCode = "EXTRACTION_ERROR",
                errorMessage = ex.message ?: ex.javaClass.simpleName
            )
        }
    }

    private fun routeByExtension(file: File, ext: String): Triple<String, Int, Boolean> {
        return when (ext) {
            in SupportedFormats.TIER1_ZIP_XML -> {
                val (text, pages) = ZipXmlDocumentExtractor.extract(file, ext)
                Triple(text, pages, false)
            }
            in SupportedFormats.TIER2_PDF -> {
                val res = pdfOcrExtractor.extractPdf(file)
                Triple(res.text, res.pageCount, res.ocrUsed)
            }
            in SupportedFormats.TIER3_IMAGE -> {
                val res = pdfOcrExtractor.extractImageOcr(file)
                Triple(res.text, res.pageCount, res.ocrUsed)
            }
            "rtf" -> {
                val (text, pages) = LegacyAndTextExtractor.extractRtf(file)
                Triple(text, pages, false)
            }
            "doc" -> {
                val (text, pages) = LegacyAndTextExtractor.extractDoc(file)
                Triple(text, pages, false)
            }
            "mobi", "azw", "azw3" -> {
                val (text, pages) = LegacyAndTextExtractor.extractMobiOrAzw3(file)
                Triple(text, pages, false)
            }
            in SupportedFormats.TIER5_TEXT_WEB_DATA -> {
                val (text, pages) = LegacyAndTextExtractor.extractTextWebData(file, ext)
                Triple(text, pages, false)
            }
            else -> throw CorruptDocumentException("UNSUPPORTED_FORMAT: .$ext")
        }
    }
}
