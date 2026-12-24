package com.keepalive.app.extractor

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.extractor.engine.AtomicTextWriter
import com.keepalive.app.extractor.engine.UniversalDocumentExtractor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UniversalDocumentExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var extractor: UniversalDocumentExtractor
    private lateinit var inDir: File
    private lateinit var outDir: File

    @Before
    fun setUp() {
        PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext())
        extractor = UniversalDocumentExtractor()
        inDir = tempFolder.newFolder("input")
        outDir = tempFolder.newFolder("output")
    }

    @Test
    fun testAllSupportedFormatsAndAtomicWrites() {
        // 1. Real PDF via PDFBox-Android
        val pdfFile = File(inDir, "sample.pdf")
        createSamplePdf(pdfFile, "Hello Android 15 PDF Extraction")
        assertExtractedContains(pdfFile, "Hello Android 15 PDF Extraction")

        // 2. Real DOCX
        val docxFile = File(inDir, "sample.docx")
        createZip(
            docxFile,
            mapOf(
                "word/document.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body>
                        <w:p><w:r><w:t>Quarterly Engineering Report</w:t></w:r></w:p>
                        <w:p><w:r><w:t>Latency improved by 42 percent.</w:t></w:r></w:p>
                      </w:body>
                    </w:document>""".trimIndent()
            )
        )
        assertExtractedContains(docxFile, "Quarterly Engineering Report", "Latency improved by 42 percent.")

        // 3. Real XLSX with sharedStrings
        val xlsxFile = File(inDir, "sample.xlsx")
        createZip(
            xlsxFile,
            mapOf(
                "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                    <workbook><sheets><sheet name="Metrics" sheetId="1"/></sheets></workbook>""",
                "xl/sharedStrings.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                    <sst><si><t>Service</t></si><si><t>Uptime</t></si><si><t>BrowserDaemon</t></si></sst>""",
                "xl/worksheets/sheet1.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                    <worksheet><sheetData>
                      <row><c t="s"><v>0</v></c><c t="s"><v>1</v></c></row>
                      <row><c t="s"><v>2</v></c><c><v>99.98</v></c></row>
                    </sheetData></worksheet>"""
            )
        )
        assertExtractedContains(xlsxFile, "=== Metrics ===", "BrowserDaemon", "99.98")

        // 4. Real PPTX
        val pptxFile = File(inDir, "sample.pptx")
        createZip(
            pptxFile,
            mapOf(
                "ppt/slides/slide1.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                    <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                           xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                      <p:cSld><p:spTree><p:sp><p:txBody>
                        <a:p><a:r><a:t>Architecture Overview</a:t></a:r></a:p>
                        <a:p><a:r><a:t>Three Isolated Processes</a:t></a:r></a:p>
                      </p:txBody></p:sp></p:spTree></p:cSld>
                    </p:sld>"""
            )
        )
        assertExtractedContains(pptxFile, "--- Slide 1 ---", "Architecture Overview", "Three Isolated Processes")

        // 5. Real EPUB
        val epubFile = File(inDir, "sample.epub")
        createZip(
            epubFile,
            mapOf(
                "META-INF/container.xml" to """<?xml version="1.0"?>
                    <container version="1.0"><rootfiles>
                      <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                    </rootfiles></container>""",
                "OEBPS/content.opf" to """<?xml version="1.0"?>
                    <package><manifest>
                      <item id="ch1" href="chapter1.xhtml" media-type="application/xhtml+xml"/>
                    </manifest><spine><itemref idref="ch1"/></spine></package>""",
                "OEBPS/chapter1.xhtml" to """<html><body><h1>Chapter One</h1><p>EPUB streaming works reliably.</p></body></html>"""
            )
        )
        assertExtractedContains(epubFile, "Chapter One", "EPUB streaming works reliably.")

        // 6. Real ODT
        val odtFile = File(inDir, "sample.odt")
        createZip(
            odtFile,
            mapOf(
                "content.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                    <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                             xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
                      <office:body><office:text>
                        <text:h>OpenDocument Heading</text:h>
                        <text:p>ODT body paragraph extracted cleanly.</text:p>
                      </office:text></office:body>
                    </office:document-content>"""
            )
        )
        assertExtractedContains(odtFile, "OpenDocument Heading", "ODT body paragraph extracted cleanly.")

        // 7. HTML
        val htmlFile = File(inDir, "sample.html").apply {
            writeText("<html><head><style>body{color:red}</style><script>alert(1)</script></head><body><h2>Web Title</h2><p>Clean HTML body.</p></body></html>")
        }
        val htmlOut = assertExtractedContains(htmlFile, "Web Title", "Clean HTML body.")
        assertFalse(htmlOut.contains("alert(1)"))

        // 8. RTF
        val rtfFile = File(inDir, "sample.rtf").apply {
            writeText("""{\rtf1\ansi{\fonttbl{\f0 Arial;}}Hello \b RTF\b0\par Second line with \u2344? Hindi char.}""")
        }
        assertExtractedContains(rtfFile, "Hello RTF", "Second line")

        // 9. CSV & Markdown
        val csvFile = File(inDir, "sample.csv").apply {
            writeText("id,name,score\n1,Alice,95\n2,Bob,88\n")
        }
        assertExtractedContains(csvFile, "1,Alice,95", "2,Bob,88")

        val mdFile = File(inDir, "sample.md").apply {
            writeText("# Release Notes\n\n- KeepAlive daemon\n- Streaming extractor\n")
        }
        assertExtractedContains(mdFile, "# Release Notes", "KeepAlive daemon")

        // 10. Hindi UTF-8 text
        val hindiFile = File(inDir, "hindi_notes.txt").apply {
            writeText("नमस्ते दुनिया — हिंदी और English संयुक्त परीक्षण।", Charsets.UTF_8)
        }
        assertExtractedContains(hindiFile, "नमस्ते दुनिया", "संयुक्त परीक्षण")
    }

    @Test
    fun testDrmAndCorruptFilesHandledCleanly() {
        // Encrypted EPUB -> DRM_PROTECTED
        val drmEpub = File(inDir, "locked.epub")
        createZip(
            drmEpub,
            mapOf(
                "META-INF/encryption.xml" to """<?xml version="1.0"?>
                    <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                                xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                      <enc:EncryptedData>
                        <enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/>
                      </enc:EncryptedData>
                    </encryption>"""
            )
        )
        val epubOutFile = File(outDir, "locked.txt")
        val epubRes = extractor.extractToFile(drmEpub, epubOutFile)
        assertEquals(ExtractionStatus.DRM_PROTECTED, epubRes.status)
        assertEquals("DRM_PROTECTED", epubRes.errorCode)
        assertFalse(epubOutFile.exists())

        // Encrypted MOBI -> DRM_PROTECTED
        val drmMobi = File(inDir, "locked.mobi")
        createEncryptedMobiFixture(drmMobi)
        val mobiOutFile = File(outDir, "locked_mobi.txt")
        val mobiRes = extractor.extractToFile(drmMobi, mobiOutFile)
        assertEquals(ExtractionStatus.DRM_PROTECTED, mobiRes.status)
        assertEquals("DRM_PROTECTED", mobiRes.errorCode)

        // Corrupt PDF -> FAILED (no crash, no partial output)
        val corruptPdf = File(inDir, "broken.pdf").apply {
            writeBytes("NOT_A_REAL_PDF_BINARY_GARBAGE".toByteArray())
        }
        val corruptOutFile = File(outDir, "broken.txt")
        val corruptRes = extractor.extractToFile(corruptPdf, corruptOutFile)
        assertEquals(ExtractionStatus.FAILED, corruptRes.status)
        assertFalse(corruptOutFile.exists())
        assertFalse(File(outDir, ".broken.txt.tmp").exists())
    }

    @Test
    fun testAtomicWriteLeavesNoTempArtifact() {
        val target = File(outDir, "atomic_check.txt")
        AtomicTextWriter.writeAtomicUtf8(target, "Atomic UTF-8 payload: नमस्ते")
        assertTrue(target.exists())
        assertFalse(File(outDir, ".atomic_check.txt.tmp").exists())
        assertEquals("Atomic UTF-8 payload: नमस्ते", target.readText(Charsets.UTF_8))
    }

    private fun assertExtractedContains(source: File, vararg expectedSnippets: String): String {
        val target = File(outDir, "${source.nameWithoutExtension}.txt")
        val outcome = extractor.extractToFile(source, target)
        assertEquals(
            "Expected SUCCESS for ${source.name} but got ${outcome.status}: ${outcome.errorMessage}",
            ExtractionStatus.SUCCESS,
            outcome.status
        )
        assertTrue("Output file missing for ${source.name}", target.exists())
        assertFalse("Temp file leaked for ${source.name}", File(outDir, ".${target.name}.tmp").exists())
        val content = target.readText(Charsets.UTF_8)
        assertTrue("Extracted text blank for ${source.name}", content.isNotBlank())
        for (snippet in expectedSnippets) {
            assertTrue("Missing '$snippet' in ${source.name} output:\n$content", content.contains(snippet))
        }
        return content
    }

    private fun createSamplePdf(dest: File, text: String) {
        PDDocument().use { doc ->
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(72f, 700f)
                cs.showText(text)
                cs.endText()
            }
            doc.save(dest)
        }
    }

    private fun createZip(dest: File, entries: Map<String, String>) {
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    private fun createEncryptedMobiFixture(dest: File) {
        val baos = ByteArrayOutputStream()
        val header = ByteArray(78)
        "BOOKMOBI".toByteArray(Charsets.ISO_8859_1).copyInto(header, 60)
        // numRecords = 2 (big-endian at offset 76)
        header[76] = 0
        header[77] = 2
        baos.write(header)

        // 2 record table entries (8 bytes each) -> total 16 bytes; rec0 starts at 78 + 16 = 94
        val rec0Offset = 94
        val rec1Offset = 94 + 32
        writeInt32BE(baos, rec0Offset)
        baos.write(ByteArray(4))
        writeInt32BE(baos, rec1Offset)
        baos.write(ByteArray(4))

        // Record 0 (PalmDOC header: compression=1, textRecordCount=1, encryptionType=2)
        val rec0 = ByteArray(32)
        rec0[0] = 0; rec0[1] = 1
        rec0[8] = 0; rec0[9] = 1
        rec0[12] = 0; rec0[13] = 2 // DRM encrypted
        baos.write(rec0)

        // Record 1 dummy payload
        baos.write(ByteArray(32) { 0x41 })
        dest.writeBytes(baos.toByteArray())
    }

    private fun writeInt32BE(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
