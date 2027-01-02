package com.smartprint.app

import android.text.Layout
import com.smartprint.app.document.DocToPdfConverter
import com.smartprint.app.document.DocxToPdfConverter
import com.smartprint.app.document.Ole2CompoundFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocToPdfConverterTest {

    // Minimal valid 1x1 PNG bytes (header + IHDR + IDAT + IEND)
    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00,
        0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
        0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
        0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0x00, 0x00, 0x03, 0x01, 0x01, 0x00,
        0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
        0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    // Minimal valid JPEG payload (SOI + APP0 + SOS + EOI)
    private val sampleJpeg = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x4A, 0x46,
        0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x11, 0x22, 0x33, 0x44,
        0xFF.toByte(), 0xD9.toByte()
    )

    @Test
    fun `Ole2CompoundFile reads regular FAT streams, MiniStream streams, and ignores nested ObjectPool shadowing`() {
        val wordStream = ByteArray(5000) { (it and 0xFF).toByte() }
        val tableStream = "SMALL_TABLE_STREAM_DATA".toByteArray(StandardCharsets.UTF_8) // < 4096 -> MiniStream!
        val nestedWordStream = "NESTED_SHADOW_STREAM".toByteArray(StandardCharsets.UTF_8)

        val oleBytes = buildOle2V3(
            topLevelStreams = linkedMapOf(
                "WordDocument" to wordStream,
                "1Table" to tableStream
            ),
            nestedObjectPoolStreams = linkedMapOf(
                "WordDocument" to nestedWordStream
            )
        )

        val parsed = Ole2CompoundFile.parse(oleBytes)
        assertArrayEquals(wordStream, parsed.getTopLevelStream("WordDocument"))
        assertArrayEquals(tableStream, parsed.getTopLevelStream("1Table"))
        assertArrayEquals(nestedWordStream, parsed.getAllStreams()["ObjectPool/WordDocument"])
    }

    @Test
    fun `Ole2CompoundFile reads large 7_5MB container using external DIFAT sector chain`() {
        // 7.3 MB Data stream exceeds the 109-header-DIFAT limit (6.81 MB = 13952 * 512 bytes),
        // exercising external DIFAT chaining just like a 10.62 MB homework .doc file!
        val bigData = ByteArray(7_300_000) { (it * 31 and 0xFF).toByte() }
        // Place recognizable marker bytes at the very tail past 7 MB
        val tailMarker = "END_OF_1231_HOMEWORK_STREAM".toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(tailMarker, 0, bigData, bigData.size - tailMarker.size, tailMarker.size)

        val smallWord = ByteArray(4096) { 0x42 }
        val oleBytes = buildOle2V3(
            topLevelStreams = linkedMapOf(
                "WordDocument" to smallWord,
                "Data" to bigData
            )
        )
        assertTrue("Container should exceed 7 MB", oleBytes.size > 7_300_000)

        val parsed = Ole2CompoundFile.parse(oleBytes)
        val extractedData = parsed.getTopLevelStream("Data")
        assertNotNull(extractedData)
        assertEquals(bigData.size, extractedData!!.size)
        assertArrayEquals(
            tailMarker,
            extractedData.copyOfRange(extractedData.size - tailMarker.size, extractedData.size)
        )
    }

    @Test
    fun `DocToPdfConverter parses binary Word97 doc with Chinese text, styling, field stripping, table, and inline PNG`() {
        val docBytes = buildSyntheticWord97Doc(
            includeInlinePng = true,
            includeFloatingJpeg = false,
            encrypted = false
        )

        assertEquals(DocToPdfConverter.DetectedDocFormat.OLE2_WORD97, DocToPdfConverter.detectFormat(docBytes))
        val parsed = DocToPdfConverter.parseDoc(docBytes)

        val paragraphs = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
        val allText = paragraphs.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>()
            .joinToString("\n") { it.text }

        assertTrue("Should decode Chinese UTF-16LE title: $allText", allText.contains("12月31日延时作业"))
        assertTrue("Should decode compressed CP1252 piece: $allText", allText.contains("Page 1 — OK"))
        assertTrue("Should keep visible field result: $allText", allText.contains("点击查看"))
        assertTrue("Should strip hidden HYPERLINK field code: $allText", !allText.contains("HYPERLINK"))

        // Verify bold centered title styling from CHPX & PAPX
        val titlePara = paragraphs.firstOrNull { p ->
            p.elements.any { it is DocxToPdfConverter.InlineElement.TextRun && it.text.contains("12月31日延时作业") }
        }
        assertNotNull(titlePara)
        assertEquals(Layout.Alignment.ALIGN_CENTER, titlePara!!.alignment)
        val titleRun = titlePara.elements.filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>().first()
        assertTrue("Title run should be bold", titleRun.bold)
        assertEquals(16f, titleRun.fontSizePt, 0.5f)

        // Verify table extracted from \u0007 cell marks + fTtp row marks
        val tables = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Table>()
        assertEquals("Should parse 1 binary Word table", 1, tables.size)
        assertEquals(2, tables.first().rows.size)
        assertEquals(2, tables.first().rows[0].size)
        val cell00 = tables.first().rows[0][0].paragraphs.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>().joinToString("") { it.text }
        val cell11 = tables.first().rows[1][1].paragraphs.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>().joinToString("") { it.text }
        assertEquals("题号", cell00)
        assertEquals("25+37=", cell11)

        // Verify inline PNG image extracted from Data stream PICF + OfficeArt Blip
        assertEquals(1, parsed.mediaCount)
        val images = paragraphs.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>()
        assertEquals(1, images.size)
        assertArrayEquals(samplePng, images.first().bytes)
        assertEquals(300f, images.first().widthPt!!, 1f)
        assertEquals(200f, images.first().heightPt!!, 1f)
    }

    @Test
    fun `DocToPdfConverter extracts floating JPEG via PlcSpaMom and DggInfo BStore foDelay`() {
        val docBytes = buildSyntheticWord97Doc(
            includeInlinePng = false,
            includeFloatingJpeg = true,
            encrypted = false
        )

        val parsed = DocToPdfConverter.parseDoc(docBytes)
        val images = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>()

        assertEquals("Should place exactly 1 floating main-doc image (ignoring header blip)", 1, images.size)
        assertArrayEquals(sampleJpeg, images.first().bytes)
        assertEquals(240f, images.first().widthPt!!, 1f)
        assertEquals(160f, images.first().heightPt!!, 1f)
    }

    @Test
    fun `DocToPdfConverter rejects encrypted Word97 doc with clear Chinese message`() {
        val encryptedDoc = buildSyntheticWord97Doc(
            includeInlinePng = false,
            includeFloatingJpeg = false,
            encrypted = true
        )
        try {
            DocToPdfConverter.parseDoc(encryptedDoc)
            fail("Expected IOException for encrypted .doc file")
        } catch (e: IOException) {
            assertTrue("Error should mention encryption: ${e.message}", e.message?.contains("加密") == true)
        }
    }

    @Test
    fun `DocToPdfConverter wraps DIB as BMP and extracts embedded DIB from WMF and EMF`() {
        // Minimal 1x1 24-bit DIB (40-byte BITMAPINFOHEADER + 4-byte padded BGR pixel row)
        val dib = ByteArray(44)
        putInt32LE(dib, 0, 40) // biSize
        putInt32LE(dib, 4, 1)  // biWidth
        putInt32LE(dib, 8, 1)  // biHeight
        putUInt16LE(dib, 12, 1) // biPlanes
        putUInt16LE(dib, 14, 24) // biBitCount
        dib[40] = 0x11; dib[41] = 0x22; dib[42] = 0x33; dib[43] = 0x00

        val bmp = DocToPdfConverter.wrapDibAsBmp(dib)
        assertNotNull(bmp)
        assertEquals('B'.code.toByte(), bmp!![0])
        assertEquals('M'.code.toByte(), bmp[1])
        assertEquals(58, Ole2CompoundFile.readInt32LE(bmp, 2))
        assertEquals(54, Ole2CompoundFile.readInt32LE(bmp, 10))
        assertEquals(0x33.toByte(), bmp[56])

        // Build WMF with 18-byte header + META_STRETCHDIB (0x0F43) containing our DIB + EOF record
        val wmfOut = ByteArrayOutputStream()
        val wmfHdr = ByteArray(18)
        putUInt16LE(wmfHdr, 0, 1) // mtType
        putUInt16LE(wmfHdr, 2, 9) // mtHeaderSize (9 words = 18 bytes)
        putUInt16LE(wmfHdr, 4, 0x0300) // mtVersion
        wmfOut.write(wmfHdr)
        val stretchRecSizeBytes = 28 + dib.size
        val stretchRec = ByteArray(stretchRecSizeBytes)
        putInt32LE(stretchRec, 0, stretchRecSizeBytes / 2)
        putUInt16LE(stretchRec, 4, 0x0F43) // META_STRETCHDIB
        System.arraycopy(dib, 0, stretchRec, 28, dib.size)
        wmfOut.write(stretchRec)
        val wmfEof = ByteArray(6)
        putInt32LE(wmfEof, 0, 3)
        wmfOut.write(wmfEof)

        val wmfExtracted = DocToPdfConverter.extractBitmapFromWmf(wmfOut.toByteArray())
        assertNotNull(wmfExtracted)
        assertArrayEquals(bmp, wmfExtracted)

        // Build EMF with 88-byte header + EMR_STRETCHDIBITS (0x51) + EMR_EOF (0x0E)
        val emfOut = ByteArrayOutputStream()
        val emfHdr = ByteArray(88)
        putInt32LE(emfHdr, 0, 1) // EMR_HEADER
        putInt32LE(emfHdr, 4, 88)
        emfOut.write(emfHdr)
        val emrSize = 80 + dib.size
        val emr = ByteArray(emrSize)
        putInt32LE(emr, 0, 0x51) // EMR_STRETCHDIBITS
        putInt32LE(emr, 4, emrSize)
        putInt32LE(emr, 48, 80) // offBmiSrc
        putInt32LE(emr, 52, 40) // cbBmiSrc
        putInt32LE(emr, 56, 120) // offBitsSrc
        putInt32LE(emr, 60, 4) // cbBitsSrc
        System.arraycopy(dib, 0, emr, 80, dib.size)
        emfOut.write(emr)
        val emrEof = ByteArray(20)
        putInt32LE(emrEof, 0, 0x0E)
        putInt32LE(emrEof, 4, 20)
        emfOut.write(emrEof)

        val emfExtracted = DocToPdfConverter.extractBitmapFromEmf(emfOut.toByteArray())
        assertNotNull(emfExtracted)
        assertArrayEquals(bmp, emfExtracted)
    }

    @Test
    fun `DocToPdfConverter parses disguised DOCX renamed as DOC`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>伪装成DOC的DOCX作业</w:t></w:r></w:p></w:body>
                </w:document>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()
        }
        val bytes = baos.toByteArray()
        assertEquals(DocToPdfConverter.DetectedDocFormat.DOCX_ZIP, DocToPdfConverter.detectFormat(bytes))
        val parsed = DocToPdfConverter.parseDoc(bytes)
        val text = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>()
            .joinToString("") { it.text }
        assertTrue(text.contains("伪装成DOC的DOCX作业"))
    }

    @Test
    fun `DocToPdfConverter parses RTF saved as DOC with GBK Chinese, Unicode, table, and single shppict PNG`() {
        val gbk = Charset.forName("GB18030")
        fun toRtfHex(s: String) = s.toByteArray(gbk).joinToString("") { b -> "\\'%02x".format(b.toInt() and 0xFF) }
        val hexTitle = toRtfHex("延时作业")
        val hexCell1 = toRtfHex("第一列")
        val hexCell2 = toRtfHex("第二列")
        val pngHex = samplePng.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        val rtf = """
            {\rtf1\ansi\ansicpg936\deff0
            {\fonttbl{\f0\fnil\fcharset134 SimSun;}}
            {\colortbl;\red200\green0\blue0;}
            \pard\qc\b\fs28\cf1 12.31 $hexTitle\par
            \pard\plain\u21475?\u31639?\par
            {\*\shppict{\pict\pngblip\picwgoal4000\pichgoal2000{\*\blipuid deadbeef} $pngHex}}{\nonshppict{\pict\pngblip $pngHex}}\par
            \trowd\intbl $hexCell1\cell $hexCell2\cell\row
            }
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)

        assertEquals(DocToPdfConverter.DetectedDocFormat.RTF, DocToPdfConverter.detectFormat(rtf))
        val parsed = DocToPdfConverter.parseDoc(rtf)
        val paras = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
        val text = paras.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>()
            .joinToString("\n") { it.text }

        assertTrue("Should decode GB18030 hex escapes: $text", text.contains("12.31 延时作业"))
        assertTrue("Should decode \\uN Unicode escapes: $text", text.contains("口算"))
        assertEquals("Should deduplicate nonshppict and emit exactly 1 PNG", 1, parsed.mediaCount)
        val img = paras.flatMap { it.elements }.filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>().first()
        assertArrayEquals(samplePng, img.bytes)
        assertEquals(200f, img.widthPt!!, 0.5f)
        assertEquals(100f, img.heightPt!!, 0.5f)

        val tables = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Table>()
        assertEquals(1, tables.size)
        assertEquals(1, tables.first().rows.size)
        assertEquals(2, tables.first().rows[0].size)
        val c0 = tables.first().rows[0][0].paragraphs.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>().joinToString("") { it.text }
        val c1 = tables.first().rows[0][1].paragraphs.flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>().joinToString("") { it.text }
        assertTrue("Cell 0 should contain 第一列: $c0", c0.contains("第一列"))
        assertTrue("Cell 1 should contain 第二列: $c1", c1.contains("第二列"))
    }

    @Test
    fun `DocToPdfConverter inflates zlib-compressed OfficeArt WMF blip to BMP inside binary DOC`() {
        // Build a 1x1 24-bit DIB inside a WMF META_STRETCHDIB, zlib-compress it into an OfficeArt 0xF01B WMF blip
        val dib = ByteArray(44)
        putInt32LE(dib, 0, 40)
        putInt32LE(dib, 4, 1)
        putInt32LE(dib, 8, 1)
        putUInt16LE(dib, 12, 1)
        putUInt16LE(dib, 14, 24)
        dib[40] = 0x55; dib[41] = 0x66; dib[42] = 0x77

        val wmfOut = ByteArrayOutputStream()
        val wmfHdr = ByteArray(18)
        putUInt16LE(wmfHdr, 0, 1)
        putUInt16LE(wmfHdr, 2, 9)
        putUInt16LE(wmfHdr, 4, 0x0300)
        wmfOut.write(wmfHdr)
        val rec = ByteArray(28 + dib.size)
        putInt32LE(rec, 0, rec.size / 2)
        putUInt16LE(rec, 4, 0x0F43)
        System.arraycopy(dib, 0, rec, 28, dib.size)
        wmfOut.write(rec)
        val eof = ByteArray(6)
        putInt32LE(eof, 0, 3)
        wmfOut.write(eof)
        val rawWmf = wmfOut.toByteArray()

        val deflater = Deflater()
        deflater.setInput(rawWmf)
        deflater.finish()
        val compBuf = ByteArray(1024)
        val compLen = deflater.deflate(compBuf)
        deflater.end()
        val compressedWmf = compBuf.copyOf(compLen)

        // Build OfficeArt WMF Blip (0xF01B, recInst=0x216 -> 1 UID + 34B metafile header + compressed WMF)
        val metaHdr = ByteArray(34)
        putInt32LE(metaHdr, 0, rawWmf.size) // cb
        putInt32LE(metaHdr, 28, compressedWmf.size) // cbSave
        metaHdr[32] = 0x00 // compression = zlib
        metaHdr[33] = 0xFE.toByte() // filter = none
        val blipPayload = ByteArray(16) + metaHdr + compressedWmf
        val wmfBlip = buildOfficeArtRecord((0x216 shl 4) or 0, 0xF01B, blipPayload)

        val docBytes = buildSyntheticWord97Doc(
            includeInlinePng = false,
            includeFloatingJpeg = false,
            encrypted = false,
            customInlineBlip = wmfBlip
        )
        val parsed = DocToPdfConverter.parseDoc(docBytes)
        val imgs = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>()
        assertEquals(1, imgs.size)
        assertEquals('B'.code.toByte(), imgs.first().bytes[0])
        assertEquals('M'.code.toByte(), imgs.first().bytes[1])
        assertEquals(0x77.toByte(), imgs.first().bytes[56])
    }

    @Test
    fun `DocToPdfConverter parses Word 2003 XML DOC with base64 binData image and table`() {
        val b64Png = Base64.getEncoder().encodeToString(samplePng)
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <?mso-application progid="Word.Document"?>
            <w:wordDocument xmlns:w="http://schemas.microsoft.com/office/word/2003/wordml"
                            xmlns:wx="http://schemas.microsoft.com/office/word/2003/auxHint"
                            xmlns:v="urn:schemas-microsoft-com:vml">
              <w:body>
                <wx:sect>
                  <w:p>
                    <w:pPr><w:jc w:val="center"/></w:pPr>
                    <w:r><w:rPr><w:b/></w:rPr><w:t>口算综合练习</w:t></w:r>
                  </w:p>
                  <w:p>
                    <w:r>
                      <w:pict>
                        <w:binData w:name="wordml://03000001.png">$b64Png</w:binData>
                        <v:shape><v:imagedata src="wordml://03000001.png"/></v:shape>
                      </w:pict>
                    </w:r>
                  </w:p>
                  <w:tbl>
                    <w:tr>
                      <w:tc><w:p><w:r><w:t>12+8=</w:t></w:r></w:p></w:tc>
                      <w:tc><w:p><w:r><w:t>30-9=</w:t></w:r></w:p></w:tc>
                    </w:tr>
                  </w:tbl>
                </wx:sect>
              </w:body>
            </w:wordDocument>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        assertEquals(DocToPdfConverter.DetectedDocFormat.WORD2003_XML, DocToPdfConverter.detectFormat(xml))
        val parsed = DocToPdfConverter.parseDoc(xml)
        assertEquals(1, parsed.mediaCount)
        assertTrue(parsed.extractedTextChars >= 10)
        assertEquals(1, parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Table>().size)
        val img = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>()
            .first()
        assertArrayEquals(samplePng, img.bytes)
    }

    @Test
    fun `DocToPdfConverter parses MHTML saved as DOC with quoted-printable Chinese and base64 image`() {
        val b64Png = Base64.getEncoder().encodeToString(samplePng)
        val qpChinese = "12月31日延时作业".toByteArray(StandardCharsets.UTF_8)
            .joinToString("") { b -> "=%02X".format(b.toInt() and 0xFF) }

        val mht = """
            MIME-Version: 1.0
            Content-Type: multipart/related; boundary="----=_NextPart_01"

            ------=_NextPart_01
            Content-Type: text/html; charset="utf-8"
            Content-Transfer-Encoding: quoted-printable

            <html><body>
            <h1 align="center">$qpChinese</h1>
            <p><img src="files/img001.png"></p>
            <table><tr><td>15+6=</td><td>29-7=</td></tr></table>
            </body></html>

            ------=_NextPart_01
            Content-Type: image/png
            Content-Transfer-Encoding: base64
            Content-Location: file:///C:/work/files/img001.png

            $b64Png
            ------=_NextPart_01--
        """.trimIndent().toByteArray(StandardCharsets.ISO_8859_1)

        assertEquals(DocToPdfConverter.DetectedDocFormat.MHTML, DocToPdfConverter.detectFormat(mht))
        val parsed = DocToPdfConverter.parseDoc(mht)
        assertEquals(1, parsed.mediaCount)
        val text = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>()
            .joinToString("\n") { it.text }
        assertTrue("Should decode quoted-printable UTF-8 Chinese: $text", text.contains("12月31日延时作业"))
        assertEquals(1, parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Table>().size)
        val img = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>()
            .first()
        assertArrayEquals(samplePng, img.bytes)
    }

    // ============================================================================================
    // Synthetic Spec-Compliant OLE2 v3 & MS-DOC Binary Builders for Rigorous Unit Testing
    // ============================================================================================

    private fun buildSyntheticWord97Doc(
        includeInlinePng: Boolean,
        includeFloatingJpeg: Boolean,
        encrypted: Boolean,
        customInlineBlip: ByteArray? = null
    ): ByteArray {
        val hasInlinePic = includeInlinePng || customInlineBlip != null
        // Build piece texts:
        // Piece 0 (UTF-16LE): title + field + inline/floating anchor + 2x2 table
        val sb = StringBuilder()
        val titleStart = sb.length
        sb.append("12月31日延时作业\r")
        val titleEnd = sb.length

        sb.append("\u0013HYPERLINK \"http://x.cn\"\u0014点击查看\u0015\r")

        val inlinePicCp = sb.length
        if (hasInlinePic) {
            sb.append("\u0001\r")
        }
        val floatingPicCp = sb.length
        if (includeFloatingJpeg) {
            sb.append("\u0008\r")
        }

        // 2x2 Table: cell1 \u0007 cell2 \u0007 \u0007 (TTP) / cell3 \u0007 cell4 \u0007 \u0007 (TTP)
        val tblStart = sb.length
        val r0c0End: Int; val r0c1End: Int; val r0Ttp: Int
        val r1c0End: Int; val r1c1End: Int; val r1Ttp: Int
        sb.append("题号\u0007"); r0c0End = sb.length - 1
        sb.append("算式\u0007"); r0c1End = sb.length - 1
        sb.append("\u0007"); r0Ttp = sb.length - 1
        sb.append("1\u0007"); r1c0End = sb.length - 1
        sb.append("25+37=\u0007"); r1c1End = sb.length - 1
        sb.append("\u0007"); r1Ttp = sb.length - 1

        val piece0Text = sb.toString()
        val piece0Bytes = piece0Text.toByteArray(StandardCharsets.UTF_16LE)

        // Piece 1 (CP1252 compressed ANSI, including em-dash 0x97):
        val piece1Bytes = byteArrayOf(
            'P'.code.toByte(), 'a'.code.toByte(), 'g'.code.toByte(), 'e'.code.toByte(),
            ' '.code.toByte(), '1'.code.toByte(), ' '.code.toByte(), 0x97.toByte(),
            ' '.code.toByte(), 'O'.code.toByte(), 'K'.code.toByte(), '\r'.code.toByte()
        )
        val totalCps = piece0Text.length + piece1Bytes.size

        // Layout of WordDocument stream:
        // 0x0000..0x03FF: FIB (1024 bytes)
        // 0x0400..: piece0Bytes (UTF-16LE), then piece1Bytes (compressed ANSI)
        // Next 512B boundary: CHPX FKP page (pnChp)
        // Next 512B boundary: PAPX FKP page (pnPap)
        // Next: optional floating JPEG Blip (for foDelay) + header PNG Blip
        val piece0Fc = 0x0400
        val piece1Fc = piece0Fc + piece0Bytes.size
        val textEndFc = piece1Fc + piece1Bytes.size
        val chpPage = (textEndFc + 511) / 512
        val papPage = chpPage + 1
        val afterFkpOff = (papPage + 1) * 512

        // Build Data stream (PICFAndOfficeArtData at offset 0 for inline picture)
        val dataOut = ByteArrayOutputStream()
        if (hasInlinePic) {
            val inlineBlip = customInlineBlip ?: buildOfficeArtBlip(0xF01E, 0x6E0, samplePng)
            val spContainer = buildOfficeArtRecord(0x000F, 0xF004, ByteArray(0))
            val picfHeader = ByteArray(68)
            val totalLcb = 68 + spContainer.size + inlineBlip.size
            putInt32LE(picfHeader, 0, totalLcb)
            putUInt16LE(picfHeader, 4, 68) // cbHeader
            putUInt16LE(picfHeader, 6, 0x0064) // MM_SHAPE
            putUInt16LE(picfHeader, 28, 300 * 20) // dxaGoal = 300pt
            putUInt16LE(picfHeader, 30, 200 * 20) // dyaGoal = 200pt
            putUInt16LE(picfHeader, 32, 1000) // mx = 100%
            putUInt16LE(picfHeader, 34, 1000) // my = 100%
            dataOut.write(picfHeader)
            dataOut.write(spContainer)
            dataOut.write(inlineBlip)
        }
        val dataStream = dataOut.toByteArray()

        // Optional floating JPEG blip + header PNG blip appended to WordDocument at afterFkpOff
        val floatingBlip = buildOfficeArtBlip(0xF01D, 0x46A, sampleJpeg)
        val headerBlip = buildOfficeArtBlip(0xF01E, 0x6E0, samplePng)
        val floatingBlipFc = afterFkpOff
        val headerBlipFc = afterFkpOff + floatingBlip.size
        val wordDocSize = headerBlipFc + headerBlip.size
        val wordDoc = ByteArray(wordDocSize)

        // Write text pieces into WordDocument
        System.arraycopy(piece0Bytes, 0, wordDoc, piece0Fc, piece0Bytes.size)
        System.arraycopy(piece1Bytes, 0, wordDoc, piece1Fc, piece1Bytes.size)
        System.arraycopy(floatingBlip, 0, wordDoc, floatingBlipFc, floatingBlip.size)
        System.arraycopy(headerBlip, 0, wordDoc, headerBlipFc, headerBlip.size)

        // Build CHPX FKP page at chpPage * 512:
        // Run 0: [piece0Fc .. piece0Fc + titleEnd*2] -> Bold + 16pt (32 half-pts)
        // Run 1: [titleEnd*2 .. inlinePicFc] -> default
        // Run 2 (if inline): [inlinePicFc .. inlinePicFc + 2] -> fSpec=1, fcPic=0
        // Final run: [.. textEndFc] -> default
        val chpPageOff = chpPage * 512
        val chpRuns = mutableListOf<Triple<Int, Int, ByteArray>>()
        chpRuns.add(
            Triple(
                piece0Fc + titleStart * 2,
                piece0Fc + titleEnd * 2,
                byteArrayOf(
                    0x35, 0x08, 0x01, // sprmCFBold = 1
                    0x43, 0x4A, 32, 0 // sprmCHps = 32 (16pt)
                )
            )
        )
        if (hasInlinePic) {
            val picFc = piece0Fc + inlinePicCp * 2
            chpRuns.add(Triple(piece0Fc + titleEnd * 2, picFc, ByteArray(0)))
            chpRuns.add(
                Triple(
                    picFc,
                    picFc + 2,
                    byteArrayOf(
                        0x55, 0x08, 0x01, // sprmCFSpec = 1
                        0x03, 0x6A, 0x00, 0x00, 0x00, 0x00 // sprmCPicLocation = 0
                    )
                )
            )
            chpRuns.add(Triple(picFc + 2, textEndFc, ByteArray(0)))
        } else {
            chpRuns.add(Triple(piece0Fc + titleEnd * 2, textEndFc, ByteArray(0)))
        }
        writeChpxFkp(wordDoc, chpPageOff, chpRuns)

        // Build PAPX FKP page at papPage * 512:
        val papPageOff = papPage * 512
        val papRuns = mutableListOf<Triple<Int, Int, ByteArray>>()
        // Title paragraph centered (sprmPJc = 0x2461, value = 1)
        papRuns.add(Triple(piece0Fc, piece0Fc + titleEnd * 2, byteArrayOf(0x61, 0x24, 0x01)))
        // Body paragraphs up to table start
        papRuns.add(Triple(piece0Fc + titleEnd * 2, piece0Fc + tblStart * 2, ByteArray(0)))
        // Table cell & row paragraphs
        val inTblSprm = byteArrayOf(0x16, 0x24, 0x01) // sprmPFInTable = 1
        val ttpSprm = byteArrayOf(0x16, 0x24, 0x01, 0x17, 0x24, 0x01) // sprmPFInTable=1 + sprmPFTtp=1
        papRuns.add(Triple(piece0Fc + tblStart * 2, piece0Fc + (r0c0End + 1) * 2, inTblSprm))
        papRuns.add(Triple(piece0Fc + (r0c0End + 1) * 2, piece0Fc + (r0c1End + 1) * 2, inTblSprm))
        papRuns.add(Triple(piece0Fc + (r0c1End + 1) * 2, piece0Fc + (r0Ttp + 1) * 2, ttpSprm))
        papRuns.add(Triple(piece0Fc + (r0Ttp + 1) * 2, piece0Fc + (r1c0End + 1) * 2, inTblSprm))
        papRuns.add(Triple(piece0Fc + (r1c0End + 1) * 2, piece0Fc + (r1c1End + 1) * 2, inTblSprm))
        papRuns.add(Triple(piece0Fc + (r1c1End + 1) * 2, piece0Fc + (r1Ttp + 1) * 2, ttpSprm))
        // Piece 1 paragraph
        papRuns.add(Triple(piece0Fc + (r1Ttp + 1) * 2, textEndFc, ByteArray(0)))
        writePapxFkp(wordDoc, papPageOff, papRuns)

        // Build 1Table stream: Clx + PlcBteChpx + PlcBtePapx + PlcSpaMom + DggInfo
        val tableOut = ByteArrayOutputStream()

        // 1. Clx (PlcPcd with 2 pieces)
        val fcClx = tableOut.size()
        val pcdtLen = 4 * 3 + 8 * 2 // 3 CPs + 2 PCDs = 28 bytes
        tableOut.write(0x02) // Pcdt marker
        writeInt32LE(tableOut, pcdtLen)
        writeInt32LE(tableOut, 0)
        writeInt32LE(tableOut, piece0Text.length)
        writeInt32LE(tableOut, totalCps)
        // PCD 0 (UTF-16LE at piece0Fc)
        writeUInt16LE(tableOut, 0)
        writeInt32LE(tableOut, piece0Fc)
        writeUInt16LE(tableOut, 0)
        // PCD 1 (CP1252 compressed at piece1Fc -> bit30 | (piece1Fc * 2))
        writeUInt16LE(tableOut, 0)
        writeInt32LE(tableOut, 0x40000000 or (piece1Fc * 2))
        writeUInt16LE(tableOut, 0)
        val lcbClx = tableOut.size() - fcClx

        // 2. PlcBteChpx
        val fcBteChpx = tableOut.size()
        writeInt32LE(tableOut, piece0Fc)
        writeInt32LE(tableOut, textEndFc)
        writeInt32LE(tableOut, chpPage)
        val lcbBteChpx = tableOut.size() - fcBteChpx

        // 3. PlcBtePapx
        val fcBtePapx = tableOut.size()
        writeInt32LE(tableOut, piece0Fc)
        writeInt32LE(tableOut, textEndFc)
        writeInt32LE(tableOut, papPage)
        val lcbBtePapx = tableOut.size() - fcBtePapx

        // 4. Optional PlcSpaMom + DggInfo for floating JPEG (plus header PNG that must NOT leak!)
        var fcPlcSpaMom = 0; var lcbPlcSpaMom = 0
        var fcDggInfo = 0; var lcbDggInfo = 0
        if (includeFloatingJpeg) {
            fcPlcSpaMom = tableOut.size()
            writeInt32LE(tableOut, floatingPicCp)
            writeInt32LE(tableOut, totalCps)
            val fspa = ByteArray(26)
            putInt32LE(fspa, 0, 1025) // spid = 1025
            putInt32LE(fspa, 4, 0)    // xaLeft
            putInt32LE(fspa, 8, 0)    // yaTop
            putInt32LE(fspa, 12, 240 * 20) // xaRight = 240pt
            putInt32LE(fspa, 16, 160 * 20) // yaBottom = 160pt
            tableOut.write(fspa)
            lcbPlcSpaMom = tableOut.size() - fcPlcSpaMom

            fcDggInfo = tableOut.size()
            val fbse1 = buildFbseRecord(floatingBlipFc) // pib 1 -> floating JPEG
            val fbse2 = buildFbseRecord(headerBlipFc)   // pib 2 -> header PNG
            val bstoreRec = buildOfficeArtRecord(0x002F, 0xF001, fbse1 + fbse2)
            val dggRec = buildOfficeArtRecord(0x000F, 0xF000, bstoreRec)
            tableOut.write(dggRec)

            // Main Doc DgContainer (kind = 0): spid 1025 -> pib 1
            tableOut.write(0x00)
            val mainSp = buildSpContainer(spid = 1025, pib = 1)
            tableOut.write(buildOfficeArtRecord(0x000F, 0xF002, mainSp))

            // Header Doc DgContainer (kind = 1): spid 2049 -> pib 2
            tableOut.write(0x01)
            val hdrSp = buildSpContainer(spid = 2049, pib = 2)
            tableOut.write(buildOfficeArtRecord(0x000F, 0xF002, hdrSp))

            lcbDggInfo = tableOut.size() - fcDggInfo
        }
        val tableStream = tableOut.toByteArray()

        // Populate FIB in WordDocument[0..0x3FF]
        putUInt16LE(wordDoc, 0x00, 0xA5EC) // wIdent
        putUInt16LE(wordDoc, 0x02, 0x00C1) // nFib
        var fibFlags = 0x0200 // fWhichTblStm = 1 (1Table)
        if (encrypted) fibFlags = fibFlags or 0x0100
        putUInt16LE(wordDoc, 0x0A, fibFlags)
        putUInt16LE(wordDoc, 0x20, 14) // csw = 14 (28 bytes -> fibRgLw at 0x3E)
        putUInt16LE(wordDoc, 0x3E, 22) // cslw = 22 (88 bytes -> fibRgFcLcb at 0x98)
        putInt32LE(wordDoc, 0x40 + 3 * 4, totalCps) // ccpText
        putUInt16LE(wordDoc, 0x98, 93) // cbRgFcLcb = 93 pairs starting at 0x9A

        fun setFcLcb(pairIdx: Int, fc: Int, lcb: Int) {
            putInt32LE(wordDoc, 0x9A + pairIdx * 8, fc)
            putInt32LE(wordDoc, 0x9A + pairIdx * 8 + 4, lcb)
        }
        setFcLcb(12, fcBteChpx, lcbBteChpx)
        setFcLcb(13, fcBtePapx, lcbBtePapx)
        setFcLcb(33, fcClx, lcbClx)
        setFcLcb(40, fcPlcSpaMom, lcbPlcSpaMom)
        setFcLcb(50, fcDggInfo, lcbDggInfo)

        val streams = linkedMapOf(
            "WordDocument" to wordDoc,
            "1Table" to tableStream
        )
        if (dataStream.isNotEmpty()) {
            streams["Data"] = dataStream
        }
        return buildOle2V3(streams)
    }

    private fun writeChpxFkp(buf: ByteArray, pageOff: Int, runs: List<Triple<Int, Int, ByteArray>>) {
        val crun = runs.size
        buf[pageOff + 511] = crun.toByte()
        for (i in 0 until crun) {
            putInt32LE(buf, pageOff + i * 4, runs[i].first)
        }
        putInt32LE(buf, pageOff + crun * 4, runs.last().second)
        val rgbBase = pageOff + (crun + 1) * 4
        var writePtr = 510
        for (i in 0 until crun) {
            val grp = runs[i].third
            if (grp.isEmpty()) {
                buf[rgbBase + i] = 0
            } else {
                val needed = 1 + grp.size
                writePtr = (writePtr - needed) and 0xFFFE
                buf[rgbBase + i] = (writePtr / 2).toByte()
                buf[pageOff + writePtr] = grp.size.toByte()
                System.arraycopy(grp, 0, buf, pageOff + writePtr + 1, grp.size)
            }
        }
    }

    private fun writePapxFkp(buf: ByteArray, pageOff: Int, runs: List<Triple<Int, Int, ByteArray>>) {
        val cpara = runs.size
        buf[pageOff + 511] = cpara.toByte()
        for (i in 0 until cpara) {
            putInt32LE(buf, pageOff + i * 4, runs[i].first)
        }
        putInt32LE(buf, pageOff + cpara * 4, runs.last().second)
        val bxBase = pageOff + (cpara + 1) * 4
        var writePtr = 510
        for (i in 0 until cpara) {
            val grp = runs[i].third
            if (grp.isEmpty()) {
                buf[bxBase + i * 13] = 0
            } else {
                // PapxInFkp with cb > 0: 1 byte cb + 2 bytes istd + grp, padded to even 2*cb bytes
                val rawLen = 2 + grp.size // istd + grpprl
                val cb = (rawLen + 1 + 1) / 2 // 2*cb >= 1 + rawLen
                val totalBytes = cb * 2
                writePtr = (writePtr - totalBytes) and 0xFFFE
                buf[bxBase + i * 13] = (writePtr / 2).toByte()
                buf[pageOff + writePtr] = cb.toByte()
                putUInt16LE(buf, pageOff + writePtr + 1, 0) // istd = 0
                System.arraycopy(grp, 0, buf, pageOff + writePtr + 3, grp.size)
            }
        }
    }

    private fun buildOfficeArtRecord(verAndInst: Int, recType: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        putUInt16LE(out, 0, verAndInst)
        putUInt16LE(out, 2, recType)
        putInt32LE(out, 4, payload.size)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun buildOfficeArtBlip(recType: Int, recInst: Int, rawImg: ByteArray): ByteArray {
        val payload = ByteArray(17 + rawImg.size)
        payload[16] = 0xFF.toByte() // tag
        System.arraycopy(rawImg, 0, payload, 17, rawImg.size)
        return buildOfficeArtRecord((recInst shl 4) or 0, recType, payload)
    }

    private fun buildFbseRecord(foDelay: Int): ByteArray {
        val body = ByteArray(36)
        putInt32LE(body, 28, foDelay)
        return buildOfficeArtRecord(0x0052, 0xF007, body)
    }

    private fun buildSpContainer(spid: Int, pib: Int): ByteArray {
        val fspBody = ByteArray(8)
        putInt32LE(fspBody, 0, spid)
        val fsp = buildOfficeArtRecord(0x04B2, 0xF00A, fspBody)
        val foptBody = ByteArray(6)
        putUInt16LE(foptBody, 0, 0x0104) // pib property
        putInt32LE(foptBody, 2, pib)
        val fopt = buildOfficeArtRecord((1 shl 4) or 3, 0xF00B, foptBody)
        return buildOfficeArtRecord(0x000F, 0xF004, fsp + fopt)
    }

    /**
     * Builds a spec-compliant OLE2 / Compound File Binary v3 (512-byte sectors) container,
     * automatically using MiniStream/MiniFAT for streams < 4096 bytes and external DIFAT
     * sector chains when FAT exceeds 109 sectors (> 6.8 MB)!
     */
    private fun buildOle2V3(
        topLevelStreams: Map<String, ByteArray>,
        nestedObjectPoolStreams: Map<String, ByteArray> = emptyMap()
    ): ByteArray {
        val sectorSize = 512
        val miniSectorSize = 64
        val cutoff = 4096

        val sectors = mutableListOf<ByteArray>()
        val fatEntries = mutableListOf<Int>()
        val ENDOFCHAIN = 0xFFFFFFFE.toInt()
        val FREESECT = 0xFFFFFFFF.toInt()
        val FATSECT = 0xFFFFFFFD.toInt()
        val DIFSECT = 0xFFFFFFFC.toInt()

        fun allocRegularStream(data: ByteArray): Int {
            if (data.isEmpty()) return ENDOFCHAIN
            val start = sectors.size
            var off = 0
            while (off < data.size) {
                val sec = ByteArray(sectorSize)
                val n = minOf(sectorSize, data.size - off)
                System.arraycopy(data, off, sec, 0, n)
                val id = sectors.size
                sectors.add(sec)
                off += n
                fatEntries.add(if (off < data.size) id + 1 else ENDOFCHAIN)
            }
            return start
        }

        val miniStreamOut = ByteArrayOutputStream()
        val miniFatEntries = mutableListOf<Int>()
        fun allocMiniStream(data: ByteArray): Int {
            if (data.isEmpty()) return ENDOFCHAIN
            val start = miniFatEntries.size
            var off = 0
            while (off < data.size) {
                val chunk = ByteArray(miniSectorSize)
                val n = minOf(miniSectorSize, data.size - off)
                System.arraycopy(data, off, chunk, 0, n)
                miniStreamOut.write(chunk)
                val id = miniFatEntries.size
                off += n
                miniFatEntries.add(if (off < data.size) id + 1 else ENDOFCHAIN)
            }
            return start
        }

        data class EntrySpec(
            val name: String,
            val type: Int,
            val left: Int = -1,
            val right: Int = -1,
            val child: Int = -1,
            val startSec: Int = ENDOFCHAIN,
            val size: Int = 0
        )

        val dirEntries = mutableListOf<EntrySpec>()
        // Index 0 placeholder for Root Entry
        dirEntries.add(EntrySpec("Root Entry", 5))

        val topIds = mutableListOf<Int>()
        for ((name, data) in topLevelStreams) {
            val sec = if (data.size < cutoff) allocMiniStream(data) else allocRegularStream(data)
            topIds.add(dirEntries.size)
            dirEntries.add(EntrySpec(name, 2, startSec = sec, size = data.size))
        }

        if (nestedObjectPoolStreams.isNotEmpty()) {
            val nestedIds = mutableListOf<Int>()
            val storageIdx = dirEntries.size
            topIds.add(storageIdx)
            dirEntries.add(EntrySpec("ObjectPool", 1))
            for ((name, data) in nestedObjectPoolStreams) {
                val sec = if (data.size < cutoff) allocMiniStream(data) else allocRegularStream(data)
                nestedIds.add(dirEntries.size)
                dirEntries.add(EntrySpec(name, 2, startSec = sec, size = data.size))
            }
            // Link nested siblings via rightSibling chain
            for (k in nestedIds.indices) {
                val id = nestedIds[k]
                val next = nestedIds.getOrNull(k + 1) ?: -1
                dirEntries[id] = dirEntries[id].copy(right = next)
            }
            dirEntries[storageIdx] = dirEntries[storageIdx].copy(child = nestedIds.first())
        }

        // Link top-level siblings via rightSibling chain
        for (k in topIds.indices) {
            val id = topIds[k]
            val next = topIds.getOrNull(k + 1) ?: -1
            dirEntries[id] = dirEntries[id].copy(right = next)
        }

        // Store MiniStream & MiniFAT in regular sectors
        val miniStreamBytes = miniStreamOut.toByteArray()
        val miniStreamStart = if (miniStreamBytes.isNotEmpty()) allocRegularStream(miniStreamBytes) else ENDOFCHAIN
        val firstMiniFatSec: Int
        val numMiniFatSecs: Int
        if (miniFatEntries.isNotEmpty()) {
            val mfBytes = ByteArray(((miniFatEntries.size * 4 + sectorSize - 1) / sectorSize) * sectorSize) { 0xFF.toByte() }
            miniFatEntries.forEachIndexed { i, v -> putInt32LE(mfBytes, i * 4, v) }
            firstMiniFatSec = allocRegularStream(mfBytes)
            numMiniFatSecs = mfBytes.size / sectorSize
        } else {
            firstMiniFatSec = ENDOFCHAIN
            numMiniFatSecs = 0
        }

        dirEntries[0] = dirEntries[0].copy(
            child = topIds.firstOrNull() ?: -1,
            startSec = miniStreamStart,
            size = miniStreamBytes.size
        )

        // Serialize directory stream
        val dirPaddedCount = ((dirEntries.size + 3) / 4) * 4
        val dirBytes = ByteArray(dirPaddedCount * 128)
        dirEntries.forEachIndexed { idx, e ->
            val base = idx * 128
            val nameUtf16 = e.name.toByteArray(StandardCharsets.UTF_16LE)
            System.arraycopy(nameUtf16, 0, dirBytes, base, nameUtf16.size.coerceAtMost(62))
            putUInt16LE(dirBytes, base + 0x40, nameUtf16.size + 2)
            dirBytes[base + 0x42] = e.type.toByte()
            dirBytes[base + 0x43] = 1 // black
            putInt32LE(dirBytes, base + 0x44, e.left)
            putInt32LE(dirBytes, base + 0x48, e.right)
            putInt32LE(dirBytes, base + 0x4C, e.child)
            putInt32LE(dirBytes, base + 0x74, e.startSec)
            putInt32LE(dirBytes, base + 0x78, e.size)
            // Plant non-zero high 32 bits (allowed undefined in CFB v3) to assert parser reads 32-bit size in v3!
            putInt32LE(dirBytes, base + 0x7C, 0x0000BEEF)
        }
        val firstDirSector = allocRegularStream(dirBytes)

        // Compute FAT sector count and external DIFAT sector count (fixed-point iteration)
        var numFatSectors = 1
        var numDifatSectors = 0
        while (true) {
            val totalSectors = sectors.size + numFatSectors + numDifatSectors
            val neededFat = (totalSectors + 127) / 128
            val neededDifat = if (neededFat > 109) ((neededFat - 109) + 126) / 127 else 0
            if (neededFat == numFatSectors && neededDifat == numDifatSectors) break
            numFatSectors = neededFat
            numDifatSectors = neededDifat
        }

        val fatSectorIds = IntArray(numFatSectors)
        for (i in 0 until numFatSectors) {
            fatSectorIds[i] = sectors.size
            sectors.add(ByteArray(sectorSize))
            fatEntries.add(FATSECT)
        }

        val difatSectorIds = IntArray(numDifatSectors)
        for (i in 0 until numDifatSectors) {
            difatSectorIds[i] = sectors.size
            sectors.add(ByteArray(sectorSize) { 0xFF.toByte() })
            fatEntries.add(DIFSECT)
        }

        // Write FAT entries into allocated FAT sectors
        for (i in 0 until numFatSectors) {
            val sec = sectors[fatSectorIds[i]]
            for (j in 0 until 128) {
                val entryIdx = i * 128 + j
                val value = if (entryIdx < fatEntries.size) fatEntries[entryIdx] else FREESECT
                putInt32LE(sec, j * 4, value)
            }
        }

        // Write external DIFAT chain sectors if needed (> 109 FAT sectors)
        for (d in 0 until numDifatSectors) {
            val sec = sectors[difatSectorIds[d]]
            for (j in 0 until 127) {
                val fatIdx = 109 + d * 127 + j
                val sid = if (fatIdx < numFatSectors) fatSectorIds[fatIdx] else FREESECT
                putInt32LE(sec, j * 4, sid)
            }
            val nextDifat = if (d + 1 < numDifatSectors) difatSectorIds[d + 1] else ENDOFCHAIN
            putInt32LE(sec, 127 * 4, nextDifat)
        }

        // Build 512-byte OLE2 Header
        val header = ByteArray(sectorSize) { 0xFF.toByte() }
        System.arraycopy(Ole2CompoundFile.MAGIC, 0, header, 0, 8)
        for (i in 8 until 0x4C) header[i] = 0
        putUInt16LE(header, 0x18, 0x003E) // MinorVersion
        putUInt16LE(header, 0x1A, 0x0003) // MajorVersion = 3
        putUInt16LE(header, 0x1C, 0xFFFE) // ByteOrder (little-endian)
        putUInt16LE(header, 0x1E, 9) // SectorShift = 9 (512B)
        putUInt16LE(header, 0x20, 6) // MiniSectorShift = 6 (64B)
        putInt32LE(header, 0x2C, numFatSectors)
        putInt32LE(header, 0x30, firstDirSector)
        putInt32LE(header, 0x38, cutoff)
        putInt32LE(header, 0x3C, firstMiniFatSec)
        putInt32LE(header, 0x40, numMiniFatSecs)
        putInt32LE(header, 0x44, if (numDifatSectors > 0) difatSectorIds[0] else ENDOFCHAIN)
        putInt32LE(header, 0x48, numDifatSectors)
        for (i in 0 until 109) {
            val sid = if (i < numFatSectors) fatSectorIds[i] else FREESECT
            putInt32LE(header, 0x4C + i * 4, sid)
        }

        val out = ByteArray(sectorSize * (1 + sectors.size))
        System.arraycopy(header, 0, out, 0, sectorSize)
        sectors.forEachIndexed { idx, sec ->
            System.arraycopy(sec, 0, out, (idx + 1) * sectorSize, sectorSize)
        }
        return out
    }

    private fun putUInt16LE(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putInt32LE(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun writeUInt16LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeInt32LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }
}
