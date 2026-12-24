package com.keepalive.app.extractor.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

interface OcrTextRecognizer {
    fun recognizeBitmap(bitmap: Bitmap): String
    fun close()
}

class MlKitOcrTextRecognizer : OcrTextRecognizer {

    private val latinRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val devanagariRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    override fun recognizeBitmap(bitmap: Bitmap): String {
        val image = InputImage.fromBitmap(bitmap, 0)
        val latinText = runCatching {
            Tasks.await(latinRecognizer.process(image), OCR_TIMEOUT_SEC, TimeUnit.SECONDS).text
        }.getOrDefault("").trim()

        val shouldTryDevanagari = latinText.length < 24 || containsLikelyGarbledNonLatin(latinText)
        if (!shouldTryDevanagari) {
            return latinText
        }

        val devanagariText = runCatching {
            Tasks.await(devanagariRecognizer.process(image), OCR_TIMEOUT_SEC, TimeUnit.SECONDS).text
        }.getOrDefault("").trim()

        return when {
            devanagariText.isBlank() -> latinText
            latinText.isBlank() -> devanagariText
            hasDevanagariScript(devanagariText) && devanagariText.length >= latinText.length / 2 -> devanagariText
            devanagariText.length > latinText.length -> devanagariText
            else -> latinText
        }
    }

    override fun close() {
        runCatching { latinRecognizer.close() }
        runCatching { devanagariRecognizer.close() }
    }

    private fun hasDevanagariScript(text: String): Boolean {
        return text.any { it in '\u0900'..'\u097F' }
    }

    private fun containsLikelyGarbledNonLatin(text: String): Boolean {
        if (text.isEmpty()) return false
        val weird = text.count { it == '\uFFFD' || it == '|' || it == '~' }
        return weird.toFloat() / text.length.toFloat() > 0.15f
    }

    companion object {
        private const val OCR_TIMEOUT_SEC = 30L
    }
}

data class PdfExtractionResult(
    val text: String,
    val pageCount: Int,
    val ocrUsed: Boolean
)

class PdfOcrExtractor(
    private val ocrFactory: () -> OcrTextRecognizer = { MlKitOcrTextRecognizer() }
) {

    fun extractPdf(file: File): PdfExtractionResult {
        if (!hasPdfMagic(file)) {
            throw CorruptDocumentException("Invalid PDF header in ${file.name}")
        }

        val document = try {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
        } catch (e: InvalidPasswordException) {
            throw DrmProtectedException("Password-protected or encrypted PDF: ${file.name}")
        } catch (e: Exception) {
            val msg = e.message.orEmpty().lowercase()
            if (msg.contains("password") || msg.contains("encrypt") || msg.contains("decrypt")) {
                throw DrmProtectedException("Encrypted PDF: ${file.name}")
            }
            throw CorruptDocumentException("Corrupt PDF ${file.name}: ${e.message}", e)
        }

        var ocrRecognizer: OcrTextRecognizer? = null
        var pdfRenderer: PdfRenderer? = null
        var pfd: ParcelFileDescriptor? = null
        var ocrUsed = false

        try {
            if (document.isEncrypted) {
                // Attempt empty-password decrypt; fail cleanly as DRM if truly locked
                val unlocked = runCatching {
                    document.isAllSecurityToBeRemoved = true
                    true
                }.getOrDefault(false)
                if (!unlocked) {
                    throw DrmProtectedException("Encrypted PDF requires password: ${file.name}")
                }
            }

            val totalPages = document.numberOfPages
            if (totalPages <= 0) {
                throw CorruptDocumentException("PDF contains zero pages: ${file.name}")
            }

            val stripper = PDFTextStripper().apply {
                sortByPosition = true
            }
            val output = StringBuilder()

            for (pageIndex in 0 until totalPages) {
                val pageNum = pageIndex + 1
                stripper.startPage = pageNum
                stripper.endPage = pageNum

                var pageText = try {
                    AtomicTextWriter.normalizeText(stripper.getText(document))
                } catch (e: Exception) {
                    throw CorruptDocumentException("Failed extracting PDF page $pageNum: ${e.message}", e)
                }

                if (pageText.isBlank()) {
                    val ocrAttempt = runCatching {
                        if (pfd == null) {
                            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                            pdfRenderer = PdfRenderer(requireNotNull(pfd))
                        }
                        if (ocrRecognizer == null) {
                            ocrRecognizer = ocrFactory()
                        }
                        renderPageAndOcr(requireNotNull(pdfRenderer), pageIndex, requireNotNull(ocrRecognizer))
                    }.getOrDefault("")

                    if (ocrAttempt.isNotBlank()) {
                        pageText = AtomicTextWriter.normalizeText(ocrAttempt)
                        ocrUsed = true
                    }
                }

                if (pageText.isNotBlank()) {
                    if (output.isNotEmpty()) output.append("\n\n")
                    if (totalPages > 1) {
                        output.append("--- Page ").append(pageNum).append(" ---\n")
                    }
                    output.append(pageText)
                }
            }

            return PdfExtractionResult(
                text = AtomicTextWriter.normalizeText(output.toString()),
                pageCount = totalPages,
                ocrUsed = ocrUsed
            )
        } finally {
            runCatching { pdfRenderer?.close() }
            runCatching { pfd?.close() }
            runCatching { ocrRecognizer?.close() }
            runCatching { document.close() }
        }
    }

    fun extractImageOcr(file: File): PdfExtractionResult {
        if (!file.isFile || file.length() <= 0L) {
            throw CorruptDocumentException("Image file is empty or missing: ${file.name}")
        }
        val bitmap = decodeDownsampledBitmap(file, MAX_IMAGE_DIMENSION)
            ?: throw CorruptDocumentException("Unable to decode image: ${file.name}")

        val recognizer = ocrFactory()
        return try {
            val recognized = AtomicTextWriter.normalizeText(recognizer.recognizeBitmap(bitmap))
            PdfExtractionResult(
                text = recognized,
                pageCount = 1,
                ocrUsed = true
            )
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
            runCatching { recognizer.close() }
        }
    }

    private fun renderPageAndOcr(
        renderer: PdfRenderer,
        pageIndex: Int,
        recognizer: OcrTextRecognizer
    ): String {
        if (pageIndex < 0 || pageIndex >= renderer.pageCount) return ""
        val page = renderer.openPage(pageIndex)
        var bitmap: Bitmap? = null
        return try {
            val scale = (TARGET_RENDER_WIDTH_PX.toFloat() / page.width.coerceAtLeast(1)).coerceIn(1f, 2.5f)
            val width = (page.width * scale).toInt().coerceIn(1, MAX_IMAGE_DIMENSION)
            val height = (page.height * scale).toInt().coerceIn(1, MAX_IMAGE_DIMENSION)
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).drawColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            recognizer.recognizeBitmap(bitmap)
        } finally {
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
            page.close()
        }
    }

    private fun decodeDownsampledBitmap(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun hasPdfMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 5) return false
        val header = ByteArray(1024.coerceAtMost(file.length().toInt()))
        FileInputStream(file).use { input ->
            val read = input.read(header)
            if (read < 5) return false
            val text = String(header, 0, read, Charsets.ISO_8859_1)
            return text.contains("%PDF-")
        }
    }

    companion object {
        private const val TARGET_RENDER_WIDTH_PX = 1600
        private const val MAX_IMAGE_DIMENSION = 2400
    }
}
