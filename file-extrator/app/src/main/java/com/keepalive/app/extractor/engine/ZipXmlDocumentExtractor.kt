package com.keepalive.app.extractor.engine

import android.util.Xml
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

object ZipXmlDocumentExtractor {

    private const val MAX_ENTRY_BYTES = 24 * 1024 * 1024 // 24 MB safety limit per entry
    private const val MAX_TOTAL_BYTES = 96 * 1024 * 1024 // 96 MB safety limit per archive
    private val OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
    )
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val NUMBER_REGEX = Regex("(\\d+)")

    fun extract(file: File, extension: String): Pair<String, Int> {
        val ext = extension.lowercase(Locale.ROOT)
        if (ext == "fb2" && !looksLikeZip(file)) {
            FileInputStream(file).use { fis ->
                val text = extractFb2Xml(BufferedInputStream(fis))
                return AtomicTextWriter.normalizeText(text) to 1
            }
        }

        if (looksLikeOle2(file)) {
            throw DrmProtectedException("Encrypted or password-protected OLE2 Office container")
        }
        if (!looksLikeZip(file)) {
            throw CorruptDocumentException("Invalid ZIP container header for .$ext file")
        }

        return when (ext) {
            "docx" -> extractDocx(file)
            "xlsx" -> extractXlsx(file)
            "pptx" -> extractPptx(file)
            "odt", "ods", "odp" -> extractOpenDocument(file)
            "epub" -> extractEpub(file)
            "fb2" -> extractFb2Zip(file)
            else -> throw CorruptDocumentException("Unsupported Tier 1 extension: .$ext")
        }
    }

    private fun extractDocx(file: File): Pair<String, Int> {
        val headerParts = linkedMapOf<String, String>()
        val footerParts = linkedMapOf<String, String>()
        val noteParts = linkedMapOf<String, String>()
        var mainDocText = ""

        iterateZipEntries(file) { name, zis ->
            val lower = name.lowercase(Locale.ROOT)
            when {
                lower == "word/document.xml" -> {
                    mainDocText = parseWordXml(zis)
                }
                lower.startsWith("word/header") && lower.endsWith(".xml") -> {
                    headerParts[lower] = parseWordXml(zis)
                }
                lower.startsWith("word/footer") && lower.endsWith(".xml") -> {
                    footerParts[lower] = parseWordXml(zis)
                }
                (lower == "word/footnotes.xml" || lower == "word/endnotes.xml") -> {
                    noteParts[lower] = parseWordXml(zis)
                }
            }
        }

        val combined = buildString {
            headerParts.entries.sortedBy { it.key }.forEach { (_, t) ->
                if (t.isNotBlank()) appendLine(t.trim())
            }
            if (mainDocText.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine(mainDocText.trim())
            }
            noteParts.entries.sortedBy { it.key }.forEach { (_, t) ->
                if (t.isNotBlank()) {
                    appendLine()
                    appendLine(t.trim())
                }
            }
            footerParts.entries.sortedBy { it.key }.forEach { (_, t) ->
                if (t.isNotBlank()) {
                    appendLine()
                    appendLine(t.trim())
                }
            }
        }
        return AtomicTextWriter.normalizeText(combined) to 1
    }

    private fun parseWordXml(input: InputStream): String {
        val parser = newSafePullParser(input)
        val out = StringBuilder()
        var inText = false
        var inDeletedText = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val local = localTagName(parser.name)
                    when (local) {
                        "t" -> if (!inDeletedText) inText = true
                        "delText" -> inDeletedText = true
                        "tab" -> out.append('\t')
                        "br", "cr" -> out.append('\n')
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inText && !inDeletedText) {
                        out.append(parser.text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = localTagName(parser.name)
                    when (local) {
                        "t" -> inText = false
                        "delText" -> inDeletedText = false
                        "tc" -> out.append('\t')
                        "p", "tr" -> out.append('\n')
                    }
                }
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun extractXlsx(file: File): Pair<String, Int> {
        val sharedStrings = mutableListOf<String>()
        val sheetNames = linkedMapOf<String, String>()
        val sheetBuffers = linkedMapOf<String, ByteArray>()
        var totalBuffered = 0L

        iterateZipEntries(file) { name, zis ->
            val lower = name.lowercase(Locale.ROOT)
            when {
                lower == "xl/sharedstrings.xml" -> {
                    sharedStrings.addAll(parseSharedStringsXml(zis))
                }
                lower == "xl/workbook.xml" -> {
                    sheetNames.putAll(parseWorkbookSheetNames(zis))
                }
                lower.startsWith("xl/worksheets/sheet") && lower.endsWith(".xml") -> {
                    val data = readBoundedBytes(zis, MAX_ENTRY_BYTES)
                    totalBuffered += data.size
                    if (totalBuffered > MAX_TOTAL_BYTES) {
                        throw CorruptDocumentException("XLSX uncompressed size exceeded safety cap")
                    }
                    sheetBuffers[lower] = data
                }
            }
        }

        val sortedSheets = sheetBuffers.entries.sortedBy { extractTrailingNumber(it.key) }
        val out = StringBuilder()
        sortedSheets.forEachIndexed { idx, (entryKey, bytes) ->
            val indexNum = extractTrailingNumber(entryKey)
            val label = sheetNames["sheet$indexNum"] ?: "Sheet ${idx + 1}"
            val sheetText = parseWorksheetXml(ByteArrayInputStream(bytes), sharedStrings)
            if (sheetText.isNotBlank()) {
                if (out.isNotEmpty()) out.append("\n\n")
                out.append("=== ").append(label).append(" ===\n")
                out.append(sheetText.trim())
            }
        }
        return AtomicTextWriter.normalizeText(out.toString()) to sortedSheets.size.coerceAtLeast(1)
    }

    private fun parseSharedStringsXml(input: InputStream): List<String> {
        val parser = newSafePullParser(input)
        val strings = mutableListOf<String>()
        val current = StringBuilder()
        var inSi = false
        var inT = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTagName(parser.name)) {
                        "si" -> {
                            inSi = true
                            current.setLength(0)
                        }
                        "t" -> if (inSi) inT = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inSi && inT) current.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (localTagName(parser.name)) {
                        "t" -> inT = false
                        "si" -> {
                            strings.add(current.toString())
                            inSi = false
                        }
                    }
                }
            }
            event = parser.next()
        }
        return strings
    }

    private fun parseWorkbookSheetNames(input: InputStream): Map<String, String> {
        val parser = newSafePullParser(input)
        val map = linkedMapOf<String, String>()
        var seq = 1
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && localTagName(parser.name) == "sheet") {
                val sheetName = parser.getAttributeValue(null, "name") ?: "Sheet $seq"
                val sheetId = parser.getAttributeValue(null, "sheetId") ?: seq.toString()
                map["sheet$seq"] = sheetName
                map["sheet$sheetId"] = sheetName
                seq++
            }
            event = parser.next()
        }
        return map
    }

    private fun parseWorksheetXml(input: InputStream, sharedStrings: List<String>): String {
        val parser = newSafePullParser(input)
        val out = StringBuilder()
        var cellType = ""
        val cellText = StringBuilder()
        var inValue = false
        var inInlineText = false
        var firstCellInRow = true

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTagName(parser.name)) {
                        "row" -> firstCellInRow = true
                        "c" -> {
                            cellType = parser.getAttributeValue(null, "t").orEmpty()
                            cellText.setLength(0)
                        }
                        "v" -> inValue = true
                        "t" -> inInlineText = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inValue || inInlineText) cellText.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (localTagName(parser.name)) {
                        "v" -> inValue = false
                        "t" -> inInlineText = false
                        "c" -> {
                            val raw = cellText.toString().trim()
                            val resolved = if (cellType == "s") {
                                val idx = raw.toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else raw
                            } else {
                                raw
                            }
                            if (resolved.isNotEmpty()) {
                                if (!firstCellInRow) out.append('\t')
                                out.append(resolved)
                                firstCellInRow = false
                            }
                        }
                        "row" -> if (!firstCellInRow) out.append('\n')
                    }
                }
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun extractPptx(file: File): Pair<String, Int> {
        val slides = linkedMapOf<String, String>()
        iterateZipEntries(file) { name, zis ->
            val lower = name.lowercase(Locale.ROOT)
            if (lower.startsWith("ppt/slides/slide") && lower.endsWith(".xml")) {
                slides[lower] = parseDrawingXml(zis)
            }
        }
        val sorted = slides.entries.sortedBy { extractTrailingNumber(it.key) }
        val out = StringBuilder()
        sorted.forEachIndexed { idx, (_, text) ->
            if (text.isNotBlank()) {
                if (out.isNotEmpty()) out.append("\n\n")
                out.append("--- Slide ").append(idx + 1).append(" ---\n")
                out.append(text.trim())
            }
        }
        return AtomicTextWriter.normalizeText(out.toString()) to sorted.size.coerceAtLeast(1)
    }

    private fun parseDrawingXml(input: InputStream): String {
        val parser = newSafePullParser(input)
        val out = StringBuilder()
        var inText = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTagName(parser.name)) {
                        "t" -> inText = true
                        "br" -> out.append('\n')
                    }
                }
                XmlPullParser.TEXT -> if (inText) out.append(parser.text)
                XmlPullParser.END_TAG -> {
                    when (localTagName(parser.name)) {
                        "t" -> inText = false
                        "tc" -> out.append('\t')
                        "p", "tr" -> out.append('\n')
                    }
                }
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun extractOpenDocument(file: File): Pair<String, Int> {
        var text = ""
        iterateZipEntries(file) { name, zis ->
            if (name.equals("content.xml", ignoreCase = true)) {
                text = parseOdfContentXml(zis)
            }
        }
        return AtomicTextWriter.normalizeText(text) to 1
    }

    private fun parseOdfContentXml(input: InputStream): String {
        val parser = newSafePullParser(input)
        val out = StringBuilder()
        var depthInTextBlock = 0
        var firstCellInRow = true
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTagName(parser.name)) {
                        "p", "h" -> depthInTextBlock++
                        "table-row" -> firstCellInRow = true
                        "table-cell" -> {
                            if (!firstCellInRow) out.append('\t')
                            firstCellInRow = false
                        }
                        "tab" -> out.append('\t')
                        "line-break" -> out.append('\n')
                        "s" -> {
                            val count = parser.getAttributeValue(null, "c")?.toIntOrNull()
                                ?: parser.getAttributeValue(null, "text:c")?.toIntOrNull()
                                ?: 1
                            repeat(count.coerceIn(1, 32)) { out.append(' ') }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (depthInTextBlock > 0) out.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (localTagName(parser.name)) {
                        "p", "h" -> {
                            if (depthInTextBlock > 0) depthInTextBlock--
                            out.append('\n')
                        }
                        "table-row" -> out.append('\n')
                    }
                }
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun extractEpub(file: File): Pair<String, Int> {
        val entries = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L

        iterateZipEntries(file) { name, zis ->
            val lower = name.lowercase(Locale.ROOT)
            val interesting = lower == "meta-inf/container.xml" ||
                lower == "meta-inf/encryption.xml" ||
                lower.endsWith(".opf") ||
                lower.endsWith(".xhtml") ||
                lower.endsWith(".html") ||
                lower.endsWith(".htm")
            if (interesting) {
                val data = readBoundedBytes(zis, MAX_ENTRY_BYTES)
                totalBytes += data.size
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw CorruptDocumentException("EPUB uncompressed content exceeded safety cap")
                }
                entries[name] = data
            }
        }

        val encEntry = entries.entries.firstOrNull { it.key.equals("META-INF/encryption.xml", ignoreCase = true) }
        if (encEntry != null) {
            val encXml = String(encEntry.value, Charsets.UTF_8)
            if (isRealEpubDrm(encXml)) {
                throw DrmProtectedException("EPUB content is encrypted/DRM-protected")
            }
        }

        val orderedPaths = resolveEpubSpinePaths(entries)
        val out = StringBuilder()
        var chapters = 0
        for (path in orderedPaths) {
            val bytes = findZipEntryBytes(entries, path) ?: continue
            val (html, _) = AtomicTextWriter.detectCharsetAndDecode(bytes)
            val doc: Document = Jsoup.parse(html)
            doc.select("script, style, nav").remove()
            val text = doc.body()?.wholeText() ?: doc.text()
            val cleaned = AtomicTextWriter.normalizeText(text)
            if (cleaned.isNotBlank()) {
                if (out.isNotEmpty()) out.append("\n\n")
                out.append(cleaned)
                chapters++
            }
        }
        return AtomicTextWriter.normalizeText(out.toString()) to chapters.coerceAtLeast(1)
    }

    private fun isRealEpubDrm(encryptionXml: String): Boolean {
        val doc = Jsoup.parse(encryptionXml, "", org.jsoup.parser.Parser.xmlParser())
        val encryptedItems = doc.select("EncryptedData, enc|EncryptedData")
        if (encryptedItems.isEmpty()) return false
        for (item in encryptedItems) {
            val method = item.selectFirst("EncryptionMethod, enc|EncryptionMethod")
                ?.attr("Algorithm")
                .orEmpty()
                .lowercase(Locale.ROOT)
            val isFontObfuscation = method.contains("idpf.org/2008/embedding") ||
                method.contains("ns.adobe.com/pdf/enc#rc")
            if (!isFontObfuscation) {
                return true
            }
        }
        return false
    }

    private fun resolveEpubSpinePaths(entries: Map<String, ByteArray>): List<String> {
        val containerBytes = entries.entries
            .firstOrNull { it.key.equals("META-INF/container.xml", ignoreCase = true) }
            ?.value

        if (containerBytes != null) {
            val containerDoc = Jsoup.parse(String(containerBytes, Charsets.UTF_8), "", org.jsoup.parser.Parser.xmlParser())
            val opfPath = containerDoc.selectFirst("rootfile")?.attr("full-path").orEmpty()
            val opfBytes = findZipEntryBytes(entries, opfPath)
            if (opfBytes != null) {
                val opfBase = opfPath.substringBeforeLast('/', "")
                val opfDoc = Jsoup.parse(String(opfBytes, Charsets.UTF_8), "", org.jsoup.parser.Parser.xmlParser())
                val manifest = mutableMapOf<String, String>()
                for (item in opfDoc.select("manifest > item")) {
                    val id = item.attr("id")
                    val href = item.attr("href")
                    if (id.isNotBlank() && href.isNotBlank()) {
                        val combined = if (opfBase.isEmpty()) href else "$opfBase/$href"
                        manifest[id] = normalizeZipPath(combined)
                    }
                }
                val spinePaths = opfDoc.select("spine > itemref").mapNotNull { ref ->
                    manifest[ref.attr("idref")]
                }
                if (spinePaths.isNotEmpty()) return spinePaths
            }
        }

        return entries.keys
            .filter {
                val lower = it.lowercase(Locale.ROOT)
                lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
            }
            .sorted()
    }

    private fun extractFb2Zip(file: File): Pair<String, Int> {
        var text = ""
        iterateZipEntries(file) { name, zis ->
            if (name.lowercase(Locale.ROOT).endsWith(".fb2")) {
                text = extractFb2Xml(zis)
            }
        }
        return AtomicTextWriter.normalizeText(text) to 1
    }

    private fun extractFb2Xml(input: InputStream): String {
        val parser = newSafePullParser(input)
        val out = StringBuilder()
        var inBody = false
        var inTitle = false
        var capture = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTagName(parser.name)) {
                        "body" -> inBody = true
                        "book-title" -> {
                            inTitle = true
                            capture = true
                        }
                        "p", "v", "subtitle", "text-author" -> if (inBody) capture = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (capture || inTitle) out.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (localTagName(parser.name)) {
                        "body" -> inBody = false
                        "book-title" -> {
                            inTitle = false
                            capture = false
                            out.append("\n\n")
                        }
                        "p", "v", "subtitle", "text-author" -> {
                            if (capture) out.append('\n')
                            capture = false
                        }
                    }
                }
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun iterateZipEntries(file: File, handler: (name: String, zis: ZipInputStream) -> Unit) {
        try {
            FileInputStream(file).use { fis ->
                ZipInputStream(BufferedInputStream(fis)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            handler(entry.name, zis)
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        } catch (e: DrmProtectedException) {
            throw e
        } catch (e: CorruptDocumentException) {
            throw e
        } catch (e: Exception) {
            throw CorruptDocumentException("Failed to read ZIP archive ${file.name}: ${e.message}", e)
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw CorruptDocumentException("Archive entry exceeds $maxBytes byte limit")
            }
            baos.write(buf, 0, read)
        }
        return baos.toByteArray()
    }

    private fun newSafePullParser(input: InputStream): XmlPullParser {
        val data = readBoundedBytes(input, MAX_ENTRY_BYTES)
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        parser.setInput(ByteArrayInputStream(data), "UTF-8")
        return parser
    }

    private fun findZipEntryBytes(entries: Map<String, ByteArray>, path: String): ByteArray? {
        if (path.isBlank()) return null
        val normalized = normalizeZipPath(path)
        entries[normalized]?.let { return it }
        return entries.entries.firstOrNull { normalizeZipPath(it.key).equals(normalized, ignoreCase = true) }?.value
    }

    private fun normalizeZipPath(path: String): String {
        val parts = ArrayDeque<String>()
        for (segment in path.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        return parts.joinToString("/")
    }

    private fun localTagName(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val colon = raw.indexOf(':')
        return if (colon >= 0 && colon < raw.length - 1) raw.substring(colon + 1) else raw
    }

    private fun extractTrailingNumber(name: String): Int {
        return NUMBER_REGEX.findAll(name).lastOrNull()?.value?.toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun looksLikeZip(file: File): Boolean = hasMagic(file, ZIP_MAGIC)
    private fun looksLikeOle2(file: File): Boolean = hasMagic(file, OLE2_MAGIC)

    private fun hasMagic(file: File, magic: ByteArray): Boolean {
        if (!file.isFile || file.length() < magic.size) return false
        val buf = ByteArray(magic.size)
        FileInputStream(file).use { input ->
            val read = input.read(buf)
            if (read < magic.size) return false
        }
        return buf.contentEquals(magic)
    }
}
