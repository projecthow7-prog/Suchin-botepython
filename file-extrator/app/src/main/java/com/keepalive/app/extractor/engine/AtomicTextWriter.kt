package com.keepalive.app.extractor.engine

import com.keepalive.app.data.entity.ExtractionStatus
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

data class ExtractionOutcome(
    val status: String,
    val text: String = "",
    val outputFile: File? = null,
    val pageCount: Int = 0,
    val ocrUsed: Boolean = false,
    val sha256: String = "",
    val durationMs: Long = 0L,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

class DrmProtectedException(message: String) : Exception(message)

class CorruptDocumentException(message: String, cause: Throwable? = null) : Exception(message, cause)

object SupportedFormats {
    val TIER1_ZIP_XML = setOf("docx", "xlsx", "pptx", "odt", "ods", "odp", "epub", "fb2")
    val TIER2_PDF = setOf("pdf")
    val TIER3_IMAGE = setOf("jpg", "jpeg", "png", "webp")
    val TIER4_LEGACY_EBOOK = setOf("rtf", "doc", "mobi", "azw", "azw3")
    val TIER5_TEXT_WEB_DATA = setOf(
        "txt", "html", "htm", "xhtml", "xml", "md", "markdown",
        "csv", "tsv", "json", "yaml", "yml", "log",
        "kt", "kts", "java", "py", "js", "jsx", "ts", "tsx",
        "c", "cc", "cpp", "h", "hpp", "cs", "go", "rs",
        "sql", "sh", "bash", "css", "scss", "ini", "toml",
        "properties", "gradle", "rb", "php", "swift", "r", "svg"
    )

    val ALL_SUPPORTED: Set<String> =
        TIER1_ZIP_XML + TIER2_PDF + TIER3_IMAGE + TIER4_LEGACY_EBOOK + TIER5_TEXT_WEB_DATA

    fun extensionOf(file: File): String = extensionOf(file.name)

    fun extensionOf(fileName: String): String {
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower.endsWith(".fb2.zip")) return "fb2"
        val dot = lower.lastIndexOf('.')
        return if (dot >= 0 && dot < lower.length - 1) lower.substring(dot + 1) else ""
    }

    fun isSupported(file: File): Boolean {
        if (!file.isFile) return false
        if (file.name.startsWith(".") && file.name.endsWith(".tmp")) return false
        return extensionOf(file) in ALL_SUPPORTED
    }

    fun outputTxtFileFor(sourceFile: File, outputDir: File, sourceRootDir: File? = null): File {
        val targetDir = if (sourceRootDir != null) {
            val rootPath = sourceRootDir.canonicalFile.toPath()
            val parentPath = sourceFile.canonicalFile.parentFile?.toPath() ?: rootPath
            val relParent = if (parentPath.startsWith(rootPath)) rootPath.relativize(parentPath) else null
            if (relParent != null && relParent.toString().isNotEmpty()) {
                File(outputDir, relParent.toString())
            } else {
                outputDir
            }
        } else {
            outputDir
        }
        val baseName = if (sourceFile.name.lowercase(Locale.ROOT).endsWith(".fb2.zip")) {
            sourceFile.name.dropLast(8)
        } else {
            sourceFile.nameWithoutExtension.ifBlank { sourceFile.name }
        }
        return File(targetDir, "$baseName.txt")
    }
}

object AtomicTextWriter {

    private const val HASH_BUFFER_SIZE = 16 * 1024

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(HASH_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        val bytes = digest.digest()
        val hex = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_DIGITS[v ushr 4])
            hex.append(HEX_DIGITS[v and 0x0F])
        }
        return hex.toString()
    }

    /**
     * Writes UTF-8 content to `.filename.txt.tmp` in target directory, flushes & fsyncs,
     * then atomically renames to `filename.txt`.
     */
    fun writeAtomicUtf8(targetFile: File, content: String): File {
        val parent = targetFile.parentFile ?: throw IllegalArgumentException("Target has no parent dir: $targetFile")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Cannot create output directory: ${parent.absolutePath}")
        }

        val tmpFile = File(parent, ".${targetFile.name}.tmp")
        val encoded = content.toByteArray(Charsets.UTF_8)

        try {
            FileOutputStream(tmpFile, false).use { fos ->
                val bos = BufferedOutputStream(fos, 16 * 1024)
                bos.write(encoded)
                bos.flush()
                fos.flush()
                fos.fd.sync()
            }

            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            return targetFile
        } catch (ex: Exception) {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
            throw ex
        }
    }

    fun detectCharsetAndDecode(bytes: ByteArray): Pair<String, Charset> {
        if (bytes.isEmpty()) return "" to Charsets.UTF_8

        // BOM checks
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8) to Charsets.UTF_8
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() &&
            bytes[2] == 0x00.toByte() &&
            bytes[3] == 0x00.toByte()
        ) {
            val cs = Charset.forName("UTF-32LE")
            return String(bytes, 4, bytes.size - 4, cs) to cs
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x00.toByte() &&
            bytes[2] == 0xFE.toByte() &&
            bytes[3] == 0xFF.toByte()
        ) {
            val cs = Charset.forName("UTF-32BE")
            return String(bytes, 4, bytes.size - 4, cs) to cs
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE) to Charsets.UTF_16LE
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE) to Charsets.UTF_16BE
        }

        // Strict UTF-8 check
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decodedUtf8 = runCatching { utf8Decoder.decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
        if (decodedUtf8 != null) {
            return decodedUtf8 to Charsets.UTF_8
        }

        // Heuristic for BOM-less UTF-16
        val sampleLen = minOf(bytes.size, 512)
        var evenNulls = 0
        var oddNulls = 0
        for (i in 0 until sampleLen) {
            if (bytes[i] == 0.toByte()) {
                if (i % 2 == 0) evenNulls++ else oddNulls++
            }
        }
        val pairs = (sampleLen / 2).coerceAtLeast(1)
        if (oddNulls.toDouble() / pairs > 0.35) {
            return String(bytes, Charsets.UTF_16LE) to Charsets.UTF_16LE
        }
        if (evenNulls.toDouble() / pairs > 0.35) {
            return String(bytes, Charsets.UTF_16BE) to Charsets.UTF_16BE
        }

        // Fallback to Windows-1252, then ISO-8859-1
        val cp1252 = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
        return String(bytes, cp1252) to cp1252
    }

    fun normalizeText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var i = 0
        var consecutiveNewlines = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch == '\r' -> {
                    if (i + 1 < raw.length && raw[i + 1] == '\n') i++
                    consecutiveNewlines++
                    if (consecutiveNewlines <= 2) sb.append('\n')
                }
                ch == '\n' -> {
                    consecutiveNewlines++
                    if (consecutiveNewlines <= 2) sb.append('\n')
                }
                ch == '\t' -> {
                    consecutiveNewlines = 0
                    sb.append('\t')
                }
                ch == '\u0000' -> {
                    // Drop NUL bytes
                }
                ch.code < 0x20 -> {
                    // Drop non-printable ASCII control chars
                }
                ch == '\uFEFF' -> {
                    // Drop stray BOM
                }
                else -> {
                    consecutiveNewlines = 0
                    sb.append(ch)
                }
            }
            i++
        }
        return sb.toString().trim()
    }

    fun skippedResult(sha256: String, outputFile: File, durationMs: Long): ExtractionOutcome =
        ExtractionOutcome(
            status = ExtractionStatus.SKIPPED,
            outputFile = outputFile,
            sha256 = sha256,
            durationMs = durationMs
        )

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
}
