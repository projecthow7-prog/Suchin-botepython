package com.keepalive.app.extractor.engine

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.Locale

object LegacyAndTextExtractor {

    private const val MAX_TEXT_FILE_BYTES = 32 * 1024 * 1024
    private const val MAX_DOC_BYTES = 24 * 1024 * 1024
    private const val MAX_MOBI_DECOMPRESSED_BYTES = 32 * 1024 * 1024

    private val OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
    )

    private val RTF_IGNORED_DESTINATIONS = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "object",
        "datastore", "themedata", "colorschememapping", "latentstyles",
        "header", "headerl", "headerr", "headerf", "footer", "footerl",
        "footerr", "footerf", "xmlnstbl", "listtable", "listoverridetable",
        "generator", "rsidtbl", "mmathPr", "pnseclvl", "pntxtb", "pntxta",
        "fldinst", "bkmkstart", "bkmkend"
    )

    private val CP1252: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)

    fun extractRtf(file: File): Pair<String, Int> {
        val out = StringBuilder()
        val groupStack = ArrayDeque<Pair<Boolean, Int>>() // (ignored, ucSkip)
        var ignoring = false
        var ucSkip = 1
        var starPending = false
        var skipChars = 0

        FileInputStream(file).use { fis ->
            InputStreamReader(BufferedInputStream(fis), Charsets.ISO_8859_1).use { reader ->
                var chInt = reader.read()
                while (chInt != -1) {
                    val ch = chInt.toChar()
                    if (skipChars > 0) {
                        if (ch == '\\') {
                            val peek = reader.read()
                            if (peek == '\''.code) {
                                reader.read()
                                reader.read()
                            } else if (peek != -1 && !peek.toChar().isLetter()) {
                                // escaped literal counts as 1 char
                            } else {
                                // push nothing back; stop skipping on control word
                                skipChars = 0
                                chInt = peek
                                continue
                            }
                        }
                        skipChars--
                        chInt = reader.read()
                        continue
                    }

                    when (ch) {
                        '{' -> {
                            groupStack.addLast(ignoring to ucSkip)
                            starPending = false
                        }
                        '}' -> {
                            if (groupStack.isNotEmpty()) {
                                val prev = groupStack.removeLast()
                                ignoring = prev.first
                                ucSkip = prev.second
                            }
                            starPending = false
                        }
                        '\\' -> {
                            val nextInt = reader.read()
                            if (nextInt == -1) break
                            val next = nextInt.toChar()
                            when {
                                next == '*' -> {
                                    starPending = true
                                    ignoring = true
                                }
                                next == '\'' -> {
                                    val h1 = reader.read()
                                    val h2 = reader.read()
                                    if (!ignoring && h1 != -1 && h2 != -1) {
                                        val byteVal = parseHexPair(h1.toChar(), h2.toChar())
                                        if (byteVal >= 0) {
                                            out.append(String(byteArrayOf(byteVal.toByte()), CP1252))
                                        }
                                    }
                                    starPending = false
                                }
                                next == '\\' || next == '{' || next == '}' -> {
                                    if (!ignoring) out.append(next)
                                    starPending = false
                                }
                                next == '~' -> {
                                    if (!ignoring) out.append(' ')
                                    starPending = false
                                }
                                next == '\n' || next == '\r' -> {
                                    if (!ignoring) out.append('\n')
                                    starPending = false
                                }
                                next == '_' -> {
                                    if (!ignoring) out.append('-')
                                    starPending = false
                                }
                                next == '-' -> {
                                    starPending = false
                                }
                                next.isLetter() -> {
                                    val wordBuf = StringBuilder().append(next)
                                    var cInt = reader.read()
                                    while (cInt != -1 && cInt.toChar().isLetter()) {
                                        wordBuf.append(cInt.toChar())
                                        cInt = reader.read()
                                    }
                                    val word = wordBuf.toString()

                                    var sign = 1
                                    var hasParam = false
                                    var paramVal = 0
                                    if (cInt == '-'.code) {
                                        sign = -1
                                        cInt = reader.read()
                                    }
                                    while (cInt != -1 && cInt.toChar().isDigit()) {
                                        hasParam = true
                                        paramVal = paramVal * 10 + (cInt.toChar() - '0')
                                        cInt = reader.read()
                                    }
                                    val param = if (hasParam) paramVal * sign else null

                                    // Delimiter space belongs to control word
                                    if (cInt != ' '.code && cInt != -1) {
                                        // Handle delimiter character immediately after emitting control word
                                        val trailingChar = cInt.toChar()
                                        handleRtfControlWord(
                                            word = word,
                                            param = param,
                                            ignoringRef = { ignoring },
                                            setIgnoring = { ignoring = it },
                                            ucSkipRef = { ucSkip },
                                            setUcSkip = { ucSkip = it },
                                            starPending = starPending,
                                            out = out,
                                            setSkipChars = { skipChars = it }
                                        )
                                        starPending = false
                                        chInt = trailingChar.code
                                        continue
                                    }

                                    handleRtfControlWord(
                                        word = word,
                                        param = param,
                                        ignoringRef = { ignoring },
                                        setIgnoring = { ignoring = it },
                                        ucSkipRef = { ucSkip },
                                        setUcSkip = { ucSkip = it },
                                        starPending = starPending,
                                        out = out,
                                        setSkipChars = { skipChars = it }
                                    )
                                    starPending = false
                                }
                                else -> {
                                    starPending = false
                                }
                            }
                        }
                        '\r', '\n' -> {
                            // Unescaped newlines in RTF source are formatting whitespace
                        }
                        else -> {
                            if (!ignoring) out.append(ch)
                            starPending = false
                        }
                    }
                    chInt = reader.read()
                }
            }
        }

        return AtomicTextWriter.normalizeText(out.toString()) to 1
    }

    private fun handleRtfControlWord(
        word: String,
        param: Int?,
        ignoringRef: () -> Boolean,
        setIgnoring: (Boolean) -> Unit,
        ucSkipRef: () -> Int,
        setUcSkip: (Int) -> Unit,
        starPending: Boolean,
        out: StringBuilder,
        setSkipChars: (Int) -> Unit
    ) {
        if (starPending || word in RTF_IGNORED_DESTINATIONS) {
            setIgnoring(true)
            return
        }
        when (word) {
            "uc" -> if (param != null && param >= 0) setUcSkip(param.coerceAtMost(10))
            "u" -> {
                if (param != null) {
                    if (!ignoringRef()) {
                        val codeUnit = if (param < 0) param + 65536 else param
                        if (codeUnit in 1..0xFFFF) {
                            out.append(codeUnit.toChar())
                        }
                    }
                    setSkipChars(ucSkipRef())
                }
            }
            "par", "line", "row" -> if (!ignoringRef()) out.append('\n')
            "tab", "cell" -> if (!ignoringRef()) out.append('\t')
            "emdash" -> if (!ignoringRef()) out.append('\u2014')
            "endash" -> if (!ignoringRef()) out.append('\u2013')
            "bullet" -> if (!ignoringRef()) out.append('\u2022')
            "lquote" -> if (!ignoringRef()) out.append('\u2018')
            "rquote" -> if (!ignoringRef()) out.append('\u2019')
            "ldblquote" -> if (!ignoringRef()) out.append('\u201C')
            "rdblquote" -> if (!ignoringRef()) out.append('\u201D')
            "page" -> if (!ignoringRef()) out.append("\n\n")
        }
    }

    fun extractDoc(file: File): Pair<String, Int> {
        if (!file.isFile || file.length() == 0L) {
            throw CorruptDocumentException("Empty .doc file: ${file.name}")
        }
        val head = readHeaderBytes(file, 16)
        val headText = String(head, Charsets.ISO_8859_1)
        if (headText.startsWith("{\\rtf")) {
            return extractRtf(file)
        }
        if (!startsWith(head, OLE2_MAGIC)) {
            val bytes = readBoundedFile(file, MAX_DOC_BYTES)
            val (decoded, _) = AtomicTextWriter.detectCharsetAndDecode(bytes)
            return AtomicTextWriter.normalizeText(decoded) to 1
        }

        val bytes = readBoundedFile(file, MAX_DOC_BYTES)
        val asciiScan = String(bytes, Charsets.ISO_8859_1)
        if (asciiScan.contains("E\u0000n\u0000c\u0000r\u0000y\u0000p\u0000t\u0000e\u0000d\u0000P\u0000a\u0000c\u0000k\u0000a\u0000g\u0000e") ||
            asciiScan.contains("EncryptedPackage")
        ) {
            throw DrmProtectedException("Encrypted OLE2 Word document: ${file.name}")
        }

        val utf16Runs = extractUtf16Runs(bytes)
        val asciiRuns = extractReadableAsciiRuns(bytes)
        val best = if (utf16Runs.length >= asciiRuns.length / 2 && utf16Runs.length >= 24) {
            utf16Runs
        } else {
            asciiRuns
        }
        val cleaned = AtomicTextWriter.normalizeText(best)
        if (cleaned.isBlank()) {
            throw CorruptDocumentException("No readable text found in legacy .doc file: ${file.name}")
        }
        return cleaned to 1
    }

    fun extractMobiOrAzw3(file: File): Pair<String, Int> {
        if (!file.isFile || file.length() < 100) {
            throw CorruptDocumentException("Truncated or invalid MOBI/AZW3 file: ${file.name}")
        }

        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(78)
            raf.readFully(header)

            val formatId = String(header, 60, 8, Charsets.ISO_8859_1)
            if (formatId != "BOOKMOBI" && formatId != "TEXtREAd") {
                throw CorruptDocumentException("Unrecognized PalmDB format signature '$formatId' in ${file.name}")
            }

            val numRecords = readUInt16BE(header, 76)
            if (numRecords < 2) {
                throw CorruptDocumentException("Invalid record count ($numRecords) in ${file.name}")
            }

            val offsets = LongArray(numRecords)
            val entryBuf = ByteArray(8)
            for (i in 0 until numRecords) {
                raf.readFully(entryBuf)
                offsets[i] = readUInt32BE(entryBuf, 0)
            }

            val fileLen = raf.length()
            val rec0Start = offsets[0]
            val rec0End = if (numRecords > 1) offsets[1] else fileLen
            if (rec0Start < 0 || rec0End <= rec0Start || rec0End > fileLen) {
                throw CorruptDocumentException("Corrupt record 0 bounds in ${file.name}")
            }

            val rec0 = ByteArray((rec0End - rec0Start).toInt().coerceAtMost(64 * 1024))
            raf.seek(rec0Start)
            raf.readFully(rec0)

            if (rec0.size < 16) {
                throw CorruptDocumentException("PalmDOC header too short in ${file.name}")
            }

            val compression = readUInt16BE(rec0, 0)
            val textRecordCount = readUInt16BE(rec0, 8)
            val encryptionType = readUInt16BE(rec0, 12)

            if (encryptionType != 0) {
                throw DrmProtectedException("DRM-protected e-book (encryptionType=$encryptionType): ${file.name}")
            }

            var encoding = Charsets.UTF_8
            if (formatId == "BOOKMOBI" && rec0.size >= 32) {
                val mobiMagic = String(rec0, 16, 4, Charsets.ISO_8859_1)
                if (mobiMagic == "MOBI") {
                    val codePage = readUInt32BE(rec0, 28)
                    encoding = if (codePage == 1252L) CP1252 else Charsets.UTF_8
                }
            }

            if (compression != 1 && compression != 2) {
                throw CorruptDocumentException("Unsupported MOBI compression scheme ($compression) in ${file.name}")
            }

            val maxRecIdx = textRecordCount.coerceAtMost(numRecords - 1)
            val rawTextStream = ByteArrayOutputStream()

            for (i in 1..maxRecIdx) {
                val start = offsets[i]
                val end = if (i + 1 < numRecords) offsets[i + 1] else fileLen
                if (start < 0 || end <= start || end > fileLen) continue
                val recLen = (end - start).toInt()
                if (recLen <= 0 || recLen > 1024 * 1024) continue

                val recBytes = ByteArray(recLen)
                raf.seek(start)
                raf.readFully(recBytes)

                val decodedChunk = if (compression == 1) {
                    recBytes
                } else {
                    decompressPalmDocLz77(recBytes)
                }

                if (rawTextStream.size() + decodedChunk.size > MAX_MOBI_DECOMPRESSED_BYTES) {
                    throw CorruptDocumentException("MOBI decompressed size exceeded safety limit")
                }
                rawTextStream.write(decodedChunk)
            }

            val htmlContent = String(rawTextStream.toByteArray(), encoding)
            val doc = Jsoup.parse(htmlContent)
            doc.select("script, style").remove()
            val plain = AtomicTextWriter.normalizeText(doc.body()?.wholeText() ?: doc.text())
            if (plain.isBlank()) {
                throw CorruptDocumentException("No text extracted from ${file.name}")
            }
            return plain to maxRecIdx.coerceAtLeast(1)
        }
    }

    fun extractTextWebData(file: File, extension: String): Pair<String, Int> {
        val ext = extension.lowercase(Locale.ROOT)
        val bytes = readBoundedFile(file, MAX_TEXT_FILE_BYTES)
        val (decoded, _) = AtomicTextWriter.detectCharsetAndDecode(bytes)

        val extracted = when (ext) {
            "html", "htm", "xhtml", "svg" -> {
                val doc = Jsoup.parse(decoded)
                doc.select("script, style, noscript").remove()
                doc.body()?.wholeText() ?: doc.text()
            }
            "xml" -> {
                val xmlDoc = Jsoup.parse(decoded, "", Parser.xmlParser())
                xmlDoc.text()
            }
            else -> decoded
        }
        return AtomicTextWriter.normalizeText(extracted) to 1
    }

    private fun decompressPalmDocLz77(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size * 2)
        var i = 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            i++
            when {
                b == 0 -> out.write(0)
                b in 1..8 -> {
                    val count = b.coerceAtMost(data.size - i)
                    out.write(data, i, count)
                    i += count
                }
                b in 9..0x7F -> out.write(b)
                b in 0x80..0xBF -> {
                    if (i >= data.size) break
                    val next = data[i].toInt() and 0xFF
                    i++
                    val pair = (b shl 8) or next
                    val distance = (pair ushr 3) and 0x07FF
                    val length = (pair and 0x0007) + 3
                    if (distance in 1..out.size()) {
                        val current = out.toByteArray()
                        for (k in 0 until length) {
                            val srcIdx = out.size() - distance
                            if (srcIdx >= 0 && srcIdx < current.size) {
                                out.write(current[srcIdx].toInt() and 0xFF)
                            }
                        }
                    }
                }
                else -> {
                    // 0xC0..0xFF: space + (byte xor 0x80)
                    out.write(' '.code)
                    out.write(b xor 0x80)
                }
            }
        }
        return out.toByteArray()
    }

    private fun extractUtf16Runs(bytes: ByteArray): String {
        val sb = StringBuilder()
        val run = StringBuilder()
        var i = 0
        while (i + 1 < bytes.size) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt() and 0xFF
            val ch = (hi shl 8) or lo
            val printable = ch == 0x0A || ch == 0x0D || ch == 0x09 ||
                (ch in 0x20..0x7E) ||
                (ch in 0x0900..0x097F) // Devanagari support
            if (printable) {
                run.append(ch.toChar())
            } else {
                if (run.length >= 6 && !isOleNoise(run)) {
                    sb.append(run).append('\n')
                }
                run.setLength(0)
            }
            i += 2
        }
        if (run.length >= 6 && !isOleNoise(run)) {
            sb.append(run)
        }
        return sb.toString()
    }

    private fun extractReadableAsciiRuns(bytes: ByteArray): String {
        val sb = StringBuilder()
        val run = StringBuilder()
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val printable = b == 0x0A || b == 0x0D || b == 0x09 || b in 0x20..0x7E
            if (printable) {
                run.append(b.toChar())
            } else {
                if (run.length >= 8 && !isOleNoise(run)) {
                    sb.append(run).append('\n')
                }
                run.setLength(0)
            }
        }
        if (run.length >= 8 && !isOleNoise(run)) {
            sb.append(run)
        }
        return sb.toString()
    }

    private fun isOleNoise(seq: CharSequence): Boolean {
        val s = seq.toString()
        return s.contains("Root Entry") ||
            s.contains("WordDocument") ||
            s.contains("CompObj") ||
            s.contains("SummaryInformation") ||
            s.contains("Microsoft Word") ||
            s.contains("Times New Roman")
    }

    private fun parseHexPair(c1: Char, c2: Char): Int {
        val v1 = Character.digit(c1, 16)
        val v2 = Character.digit(c2, 16)
        return if (v1 >= 0 && v2 >= 0) (v1 shl 4) or v2 else -1
    }

    private fun readUInt16BE(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32BE(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)
    }

    private fun readHeaderBytes(file: File, len: Int): ByteArray {
        val actual = len.coerceAtMost(file.length().toInt())
        val buf = ByteArray(actual)
        FileInputStream(file).use { input ->
            val read = input.read(buf)
            return if (read < actual && read >= 0) buf.copyOf(read) else buf
        }
    }

    private fun readBoundedFile(file: File, maxBytes: Int): ByteArray {
        if (file.length() > maxBytes) {
            throw CorruptDocumentException("File exceeds ${maxBytes / (1024 * 1024)} MB safety limit: ${file.name}")
        }
        return file.readBytes()
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }
}
