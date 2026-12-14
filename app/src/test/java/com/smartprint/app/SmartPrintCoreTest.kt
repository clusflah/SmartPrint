package com.smartprint.app

import com.smartprint.app.discovery.UsbPrinterDiscovery
import com.smartprint.app.document.DocxToPdfConverter
import com.smartprint.app.document.PageRangeParser
import com.smartprint.app.driver.DriverSelectionEngine
import com.smartprint.app.driver.encoder.PclRasterEncoder
import com.smartprint.app.driver.encoder.PwgRasterEncoder
import com.smartprint.app.driver.encoder.UrfEncoder
import com.smartprint.app.model.ConnectionType
import com.smartprint.app.model.DriverLanguage
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.PrintQuality
import com.smartprint.app.model.PrinterBrand
import com.smartprint.app.model.PrinterCapabilities
import com.smartprint.app.ocr.OcrDocumentExporter
import com.smartprint.app.protocol.Ieee1284Parser
import com.smartprint.app.protocol.ipp.IppClient
import com.smartprint.app.protocol.ipp.IppCodec
import com.smartprint.app.scanner.DocumentRectifier
import com.smartprint.app.scanner.EsclScannerClient
import com.smartprint.app.scanner.UvcBulkFrameAssembler
import com.smartprint.app.scanner.UvcCameraEngine
import com.smartprint.app.scanner.UvcDescriptorParser
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.NormalizedPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SmartPrintCoreTest {

    @Test
    fun `IPP encode and decode roundtrip preserves printer attributes`() {
        val responsePacket = IppCodec.IppPacket(
            versionMajor = 2,
            versionMinor = 0,
            operationOrStatus = 0x0000,
            requestId = 42,
            groups = listOf(
                IppCodec.IppAttributeGroup(
                    IppCodec.TAG_OPERATION_ATTRIBUTES,
                    listOf(
                        IppCodec.strAttr(IppCodec.TAG_CHARSET, "attributes-charset", "utf-8"),
                        IppCodec.strAttr(IppCodec.TAG_NATURAL_LANGUAGE, "attributes-natural-language", "en-us")
                    )
                ),
                IppCodec.IppAttributeGroup(
                    IppCodec.TAG_PRINTER_ATTRIBUTES,
                    listOf(
                        IppCodec.strAttr(IppCodec.TAG_TEXT_WITHOUT_LANGUAGE, "printer-make-and-model", "HP LaserJet Pro M404dn"),
                        IppCodec.strAttr(
                            IppCodec.TAG_MIME_MEDIA_TYPE,
                            "document-format-supported",
                            "application/pdf",
                            "application/PCLm",
                            "image/pwg-raster",
                            "image/urf"
                        ),
                        IppCodec.strAttr(IppCodec.TAG_KEYWORD, "sides-supported", "one-sided", "two-sided-long-edge"),
                        IppCodec.IppAttribute(
                            IppCodec.TAG_BOOLEAN,
                            "color-supported",
                            listOf(IppCodec.IppValue.BoolVal(false))
                        ),
                        IppCodec.IppAttribute(
                            IppCodec.TAG_RESOLUTION,
                            "printer-resolution-supported",
                            listOf(
                                IppCodec.IppValue.ResolutionVal(300, 300, 3),
                                IppCodec.IppValue.ResolutionVal(600, 600, 3)
                            )
                        ),
                        IppCodec.strAttr(IppCodec.TAG_NAME_WITHOUT_LANGUAGE, "marker-names", "Black Toner"),
                        IppCodec.strAttr(IppCodec.TAG_NAME_WITHOUT_LANGUAGE, "marker-colors", "#000000"),
                        IppCodec.intAttr(IppCodec.TAG_INTEGER, "marker-levels", 78)
                    )
                )
            )
        )

        val encoded = IppCodec.encode(responsePacket)
        val decoded = IppCodec.decode(encoded)

        assertTrue(decoded.isSuccess)
        assertEquals(42, decoded.requestId)
        val caps = IppClient.parseCapabilities(decoded)
        assertEquals("HP LaserJet Pro M404dn", caps.firmwareOrMakeModel)
        assertFalse(caps.supportsColor)
        assertTrue(caps.supportsDuplex)
        assertEquals(listOf(300, 600), caps.supportedDpis)
        assertEquals(1, caps.markers.size)
        assertEquals(78, caps.markers.first().level)
    }

    @Test
    fun `IEEE 1284 Device ID parser extracts brand model and command sets`() {
        val raw = "MFG:Hewlett-Packard;MDL:HP LaserJet Pro M404dn;CMD:PJL,PCLXL,PCL,PDF,PWGRASTER;CLS:PRINTER;SN:VNB3K12345;"
        val parsed = Ieee1284Parser.parse(raw)
        assertNotNull(parsed)
        assertEquals("Hewlett-Packard", parsed!!.manufacturer)
        assertEquals("HP LaserJet Pro M404dn", parsed.model)
        assertTrue(parsed.supportsCommand("PDF"))
        assertTrue(parsed.supportsCommand("PCL"))
        assertEquals(PrinterBrand.HP, PrinterBrand.detect("${parsed.manufacturer} ${parsed.model}"))
    }

    @Test
    fun `DriverSelectionEngine matches optimal driver across Wi-Fi and USB printers`() {
        // 1. Modern Canon Wi-Fi inkjet supporting PCLm & URF (no native PDF)
        val canonMatch = DriverSelectionEngine.match(
            connectionType = ConnectionType.WIFI_IPP,
            brand = PrinterBrand.CANON,
            capabilities = PrinterCapabilities(
                supportedFormats = listOf("application/PCLm", "image/urf", "image/jpeg")
            )
        )
        assertEquals(DriverLanguage.PCLM, canonMatch.selectedDriver)

        // 2. Modern Epson Wi-Fi EcoTank supporting PWG Raster
        val epsonMatch = DriverSelectionEngine.match(
            connectionType = ConnectionType.WIFI_IPP,
            brand = PrinterBrand.EPSON,
            capabilities = PrinterCapabilities(
                supportedFormats = listOf("image/pwg-raster", "image/urf")
            )
        )
        assertEquals(DriverLanguage.PWG_RASTER, epsonMatch.selectedDriver)

        // 3. Legacy Brother USB laser supporting PCL
        val brotherUsbMatch = DriverSelectionEngine.match(
            connectionType = ConnectionType.USB_RAW,
            brand = PrinterBrand.BROTHER,
            capabilities = PrinterCapabilities(
                rawCommandSets = listOf("PJL", "PCL", "PCLXL")
            )
        )
        assertEquals(DriverLanguage.PCL5E_RASTER, brotherUsbMatch.selectedDriver)

        // 4. Old Canon CAPT GDI-only USB printer -> flags GDI warning
        val oldGdiMatch = DriverSelectionEngine.match(
            connectionType = ConnectionType.USB_RAW,
            brand = PrinterBrand.CANON,
            capabilities = PrinterCapabilities(
                rawCommandSets = listOf("CAPT")
            )
        )
        assertEquals(DriverLanguage.UNSUPPORTED_GDI, oldGdiMatch.selectedDriver)
        assertNotNull(oldGdiMatch.warning)
    }

    @Test
    fun `PageRangeParser handles mixed Chinese punctuation and ranges`() {
        val all = PageRangeParser.parse("", 5).getOrThrow()
        assertEquals(listOf(0, 1, 2, 3, 4), all)

        val custom = PageRangeParser.parse("1-3，5", 6).getOrThrow()
        assertEquals(listOf(0, 1, 2, 4), custom)

        val outOfBounds = PageRangeParser.parse("1-9", 5)
        assertTrue(outOfBounds.isFailure)
    }

    @Test
    fun `PWG Raster and URF headers match binary specifications`() {
        val pwgHeader = PwgRasterEncoder.buildPageHeader(
            widthPx = 2480,
            heightPx = 3508,
            dpi = 300,
            paperSize = PaperSize.A4,
            color = true,
            duplexMode = DuplexMode.TWO_SIDED_LONG_EDGE,
            quality = PrintQuality.NORMAL,
            totalPages = 2
        )
        assertEquals(1796, pwgHeader.size)
        val bb = ByteBuffer.wrap(pwgHeader).order(ByteOrder.BIG_ENDIAN)
        assertEquals(1, bb.getInt(256))     // Duplex ON
        assertEquals(300, bb.getInt(276))   // HWResolution X
        assertEquals(2480, bb.getInt(372))  // cupsWidth
        assertEquals(24, bb.getInt(388))    // 24 bpp sRGB
        assertEquals(19, bb.getInt(400))    // sRGB colorSpace

        val urfHeader = UrfEncoder.buildPageHeader(
            widthPx = 2480,
            heightPx = 3508,
            dpi = 300,
            color = false,
            duplexMode = DuplexMode.ONE_SIDED,
            quality = PrintQuality.HIGH
        )
        assertEquals(32, urfHeader.size)
        assertEquals(8.toByte(), urfHeader[0])  // 8 bpp grayscale
        assertEquals(0.toByte(), urfHeader[1])  // sGray
        assertEquals(5.toByte(), urfHeader[3])  // HIGH quality

        // PCL TIFF PackBits compression shrinks repeated runs
        val repeated = ByteArray(100) { 0xFF.toByte() }
        val compressed = PclRasterEncoder.compressTiffPackBits(repeated)
        assertTrue(compressed.size < 10)
    }

    @Test
    fun `USB duplex detector recognizes Brother HL-2240D and HP duplex models`() {
        assertTrue(UsbPrinterDiscovery.detectLikelyDuplex("Brother HL-2240D series", null))
        assertTrue(UsbPrinterDiscovery.detectLikelyDuplex("HP LaserJet Pro M404dn", null))
        assertTrue(UsbPrinterDiscovery.detectLikelyDuplex("Canon LBP223dw", null))
        assertFalse(UsbPrinterDiscovery.detectLikelyDuplex("HP LaserJet 1020", null))
    }

    @Test
    fun `DocxToPdfConverter parses styled text, tables, and embedded images`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/_rels/document.xml.rels"))
            zos.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/image1.png"/>
                </Relationships>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("word/media/image1.png"))
            zos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                            xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing">
                  <w:body>
                    <w:p>
                      <w:pPr><w:jc w:val="center"/></w:pPr>
                      <w:r><w:rPr><w:b/><w:sz w:val="32"/></w:rPr><w:t>12月12-13周末 思考专项训练</w:t></w:r>
                    </w:p>
                    <w:p>
                      <w:r>
                        <w:drawing>
                          <wp:inline>
                            <wp:extent cx="5080000" cy="2540000"/>
                            <a:graphic><a:graphicData><a:blip r:embed="rId1"/></a:graphicData></a:graphic>
                          </wp:inline>
                        </w:drawing>
                      </w:r>
                    </w:p>
                    <w:tbl>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>列一内容</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>列二内容</w:t></w:r></w:p></w:tc>
                      </w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            zos.closeEntry()
        }

        val parsed = DocxToPdfConverter.parseDocx(ByteArrayInputStream(baos.toByteArray()))
        assertEquals(1, parsed.mediaCount)
        assertTrue(parsed.extractedTextChars >= 15)
        assertTrue(parsed.blocks.any { it is DocxToPdfConverter.DocxBlock.Table })
        val imgFound = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.ImageRun>()
        assertEquals(1, imgFound.size)
        assertEquals(400f, imgFound.first().widthPt!!, 0.5f)
    }

    @Test
    fun `EsclScannerClient parses capabilities XML and builds valid ScanSettings`() {
        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <scan:ScannerCapabilities xmlns:pwg="http://www.pwg.org/schemas/2010/12/sm"
                                      xmlns:scan="http://schemas.hp.com/imaging/escl/2011/05/03">
              <pwg:MakeAndModel>Canon PIXMA TS8380</pwg:MakeAndModel>
              <scan:Platen>
                <scan:PlatenInputCaps>
                  <scan:MaxWidth>2550</scan:MaxWidth>
                  <scan:MaxHeight>3508</scan:MaxHeight>
                  <scan:SettingProfiles>
                    <scan:SettingProfile>
                      <scan:ColorModes>
                        <scan:ColorMode>RGB24</scan:ColorMode>
                        <scan:ColorMode>Grayscale8</scan:ColorMode>
                      </scan:ColorModes>
                      <scan:DocumentFormats>
                        <pwg:DocumentFormat>image/jpeg</pwg:DocumentFormat>
                        <pwg:DocumentFormat>application/pdf</pwg:DocumentFormat>
                      </scan:DocumentFormats>
                      <scan:SupportedResolutions>
                        <scan:DiscreteResolutions>
                          <scan:DiscreteResolution><scan:XResolution>150</scan:XResolution></scan:DiscreteResolution>
                          <scan:DiscreteResolution><scan:XResolution>300</scan:XResolution></scan:DiscreteResolution>
                          <scan:DiscreteResolution><scan:XResolution>600</scan:XResolution></scan:DiscreteResolution>
                        </scan:DiscreteResolutions>
                      </scan:SupportedResolutions>
                    </scan:SettingProfile>
                  </scan:SettingProfiles>
                </scan:PlatenInputCaps>
              </scan:Platen>
              <scan:Adf/>
            </scan:ScannerCapabilities>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val caps = EsclScannerClient.parseCapabilitiesXml(sampleXml)
        assertEquals("Canon PIXMA TS8380", caps.makeAndModel)
        assertTrue(caps.supportsPlaten)
        assertTrue(caps.supportsAdf)
        assertEquals(listOf(150, 300, 600), caps.supportedDpis)
        assertTrue(caps.supportedFormats.contains("application/pdf"))

        val reqXml = EsclScannerClient.buildScanSettingsXml(
            width300 = 2480,
            height300 = 3508,
            dpi = 300,
            colorMode = "RGB24",
            inputSource = "Platen",
            documentFormat = "image/jpeg"
        )
        assertTrue(reqXml.contains("<scan:XResolution>300</scan:XResolution>"))
        assertTrue(reqXml.contains("<pwg:DocumentFormat>image/jpeg</pwg:DocumentFormat>"))
    }

    @Test
    fun `UvcDescriptorParser extracts MJPEG resolutions and HS Isochronous endpoint`() {
        val raw = ByteArrayOutputStream().apply {
            // VC Interface (intf 0, alt 0, class 0x0E, subclass 0x01)
            write(byteArrayOf(9, 0x04, 0, 0, 0, 0x0E, 0x01, 0, 0))
            // VS Interface (intf 1, alt 0, class 0x0E, subclass 0x02)
            write(byteArrayOf(9, 0x04, 1, 0, 0, 0x0E, 0x02, 0, 0))
            // CS_INTERFACE VS_FORMAT_MJPEG (formatIndex = 1)
            write(byteArrayOf(11, 0x24, 0x06, 1, 2, 1, 1, 0, 0, 0, 0))
            // CS_INTERFACE VS_FRAME_MJPEG (frameIndex = 1, 1920x1080 = 0x0780 x 0x0438, interval = 333333)
            write(
                byteArrayOf(
                    26, 0x24, 0x07, 1, 0,
                    0x80.toByte(), 0x07, 0x38, 0x04, // 1920 x 1080
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0x15, 0x16, 0x05, 0x00, 0 // 333333
                )
            )
            // VS Interface (intf 1, alt 6, class 0x0E, subclass 0x02, 1 endpoint)
            write(byteArrayOf(9, 0x04, 1, 6, 1, 0x0E, 0x02, 0, 0))
            // ISO IN Endpoint 0x81, wMaxPacketSize = 0x1400 (1024 * 3 = 3072 bytes/microframe)
            write(byteArrayOf(7, 0x05, 0x81.toByte(), 0x05, 0x00, 0x14, 0x01))
        }.toByteArray()

        val cfg = UvcDescriptorParser.parse(raw)
        assertNotNull(cfg)
        assertEquals(0, cfg!!.controlInterfaceNumber)
        assertEquals(1, cfg.streamingInterfaceNumber)
        assertEquals(1, cfg.mjpegFrames.size)
        assertEquals(1920, cfg.mjpegFrames.first().width)
        assertEquals(1080, cfg.mjpegFrames.first().height)
        val alt = cfg.pickAltForPayload(3000)
        assertNotNull(alt)
        assertEquals(6, alt!!.altSetting)
        assertEquals(3072, alt.maxPacketSize)
    }

    @Test
    fun `UvcCameraEngine injects MJPEG DHT before SOS only when missing`() {
        // Minimal MJPEG frame without DHT, including a decoy FF DA sequence inside APP0 payload
        val noDht = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x06, 0xFF.toByte(), 0xDA.toByte(), 0x01, 0x02,
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x11, 0x22,
            0xFF.toByte(), 0xD9.toByte()
        )
        val patched = UvcCameraEngine.injectMjpegDhtIfNeeded(noDht)
        assertTrue(patched.size > noDht.size)
        // DHT marker (FF C4) must be inserted right at the real SOS offset (index 10), skipping decoy in APP0
        assertEquals(0xFF.toByte(), patched[10])
        assertEquals(0xC4.toByte(), patched[11])

        // Re-running on already-patched frame should be a no-op
        val secondPass = UvcCameraEngine.injectMjpegDhtIfNeeded(patched)
        assertEquals(patched.size, secondPass.size)
    }

    @Test
    fun `UvcCameraEngine trimCompleteJpegOrNull rejects truncated frames and trims trailing padding`() {
        val truncated = ByteArray(512) { 0x11 }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
        }
        assertEquals(null, UvcCameraEngine.trimCompleteJpegOrNull(truncated))

        val paddedValid = ByteArray(512) { 0x22 }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[440] = 0xFF.toByte()
            this[441] = 0xD9.toByte()
            for (i in 442 until size) this[i] = 0x00
        }
        val trimmed = UvcCameraEngine.trimCompleteJpegOrNull(paddedValid)
        assertNotNull(trimmed)
        assertEquals(442, trimmed!!.size)
        assertEquals(0xFF.toByte(), trimmed[440])
        assertEquals(0xD9.toByte(), trimmed[441])
    }

    @Test
    fun `UvcDescriptorParser prefers 1080p default frame and safe alt on zero maxPayload`() {
        val cfg = UvcDescriptorParser.UvcConfig(
            controlInterfaceNumber = 0,
            streamingInterfaceNumber = 1,
            mjpegFrames = listOf(
                UvcDescriptorParser.UvcFrameOption(1, 1, 2592, 1944, 666666),
                UvcDescriptorParser.UvcFrameOption(1, 2, 1920, 1080, 333333),
                UvcDescriptorParser.UvcFrameOption(1, 3, 1280, 720, 333333)
            ),
            streamingAlts = listOf(
                UvcDescriptorParser.UvcStreamingAlt(1, 1, 0x81, 512, false),
                UvcDescriptorParser.UvcStreamingAlt(1, 2, 0x81, 1024, false),
                UvcDescriptorParser.UvcStreamingAlt(1, 3, 0x81, 2048, false),
                UvcDescriptorParser.UvcStreamingAlt(1, 4, 0x81, 3072, false)
            )
        )
        val best = cfg.pickBestDocumentFrame()
        assertNotNull(best)
        assertEquals(1920, best!!.width)
        assertEquals(1080, best.height)

        val fallbackAlt = cfg.pickAltForPayload(0)
        assertNotNull(fallbackAlt)
        assertEquals(2048, fallbackAlt!!.maxPacketSize)
    }

    @Test
    fun `UvcBulkFrameAssembler reassembles multi-chunk 16KB payload with deferred EOF without corrupting continuation`() {
        // Build a 40KB valid MJPEG payload (with DHT already present)
        val totalJpegLen = 40 * 1024
        val jpeg = ByteArray(totalJpegLen) { 0x33 }.apply {
            this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte(); this[3] = 0xC4.toByte(); this[4] = 0x00; this[5] = 0x04; this[6] = 0x00; this[7] = 0x00
            this[totalJpegLen - 2] = 0xFF.toByte(); this[totalJpegLen - 1] = 0xD9.toByte()
        }

        // Prepend a 12-byte UVC Bulk header with EOH=1, EOF=1 (0x82), FID=0 on the WHOLE single payload transfer
        val transfer = ByteArray(12 + jpeg.size)
        transfer[0] = 12.toByte()
        transfer[1] = 0x82.toByte() // EOH=1, EOF=1, FID=0
        System.arraycopy(jpeg, 0, transfer, 12, jpeg.size)

        // Deliberately plant decoy UVC header bytes (hdrLen=12, flags=0xC3 => EOH+ERR+EOF+FID=1) at 16KB chunk boundary!
        transfer[16384] = 0x0C
        transfer[16385] = 0xC3.toByte()
        jpeg[16384 - 12] = 0x0C
        jpeg[16385 - 12] = 0xC3.toByte()

        val received = mutableListOf<ByteArray>()
        val assembler = UvcBulkFrameAssembler(
            maxPayloadTransferSize = 262144,
            endpointMaxPacketSize = 512,
            readBufferSize = 16384
        ) { received.add(it) }

        // Feed in 16KB chunks (16384, 16384, remaining 8204 short chunk)
        var offset = 0
        while (offset < transfer.size) {
            val len = minOf(16384, transfer.size - offset)
            val chunk = transfer.copyOfRange(offset, offset + len)
            assembler.feedChunk(chunk, len)
            offset += len
        }

        assertEquals(1, received.size)
        assertEquals(jpeg.size, received.first().size)
        assertTrue(jpeg.contentEquals(received.first()))
    }

    @Test
    fun `UvcBulkFrameAssembler handles missing EOF via EOI boundary and raw Sonix JPEG stream`() {
        val jpeg = ByteArray(20 * 1024) { 0x44 }.apply {
            this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte(); this[3] = 0xC4.toByte(); this[4] = 0x00; this[5] = 0x02
            this[size - 2] = 0xFF.toByte(); this[size - 1] = 0xD9.toByte()
        }

        val received = mutableListOf<ByteArray>()
        val assembler = UvcBulkFrameAssembler(
            maxPayloadTransferSize = 20 * 1024,
            endpointMaxPacketSize = 512,
            readBufferSize = 16384
        ) { received.add(it) }

        // Feed raw JPEG without UVC header in 2 chunks (16384 + 4096)
        assembler.feedChunk(jpeg.copyOfRange(0, 16384), 16384)
        assembler.feedChunk(jpeg.copyOfRange(16384, jpeg.size), jpeg.size - 16384)

        assertEquals(1, received.size)
        assertTrue(jpeg.contentEquals(received.first()))
    }

    @Test
    fun `UvcCameraEngine trimCompleteJpegOrNull tolerates non-zero vendor tail bytes`() {
        val withVendorTail = ByteArray(512) { 0x22 }.apply {
            this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte()
            this[480] = 0xFF.toByte(); this[481] = 0xD9.toByte()
            for (i in 482 until size) this[i] = 0xAB.toByte()
        }
        val trimmed = UvcCameraEngine.trimCompleteJpegOrNull(withVendorTail)
        assertNotNull(trimmed)
        assertEquals(482, trimmed!!.size)
        assertEquals(0xFF.toByte(), trimmed[480])
        assertEquals(0xD9.toByte(), trimmed[481])
    }

    @Test
    fun `OcrDocumentExporter generates valid Word DOCX readable by DocxToPdfConverter`() {
        val sample = "智印助手 OCR 测试\n第二行包含特殊字符 <A & B> 123"
        val docxBytes = OcrDocumentExporter.buildDocxBytes(sample)
        val parsed = DocxToPdfConverter.parseDocx(ByteArrayInputStream(docxBytes))
        assertTrue(parsed.extractedTextChars >= 20)
        val allText = parsed.blocks.filterIsInstance<DocxToPdfConverter.DocxBlock.Paragraph>()
            .flatMap { it.elements }
            .filterIsInstance<DocxToPdfConverter.InlineElement.TextRun>()
            .joinToString("\n") { it.text }
        assertTrue(allText.contains("智印助手 OCR 测试"))
        assertTrue(allText.contains("<A & B>"))
    }

    @Test
    fun `DocumentRectifier detects tilted trapezoidal document and rectifies cleanly`() {
        val w = 320
        val h = 420
        val argb = IntArray(w * h) { 0xFF4A3B32.toInt() } // wooden brown desk background

        // Draw a perspective-tilted white sheet with dark horizontal text lines inside
        // Corners: TL=(60, 50), TR=(265, 68), BR=(288, 365), BL=(36, 352)
        val tl = NormalizedPoint(60f / w, 50f / h)
        val tr = NormalizedPoint(265f / w, 68f / h)
        val br = NormalizedPoint(288f / w, 365f / h)
        val bl = NormalizedPoint(36f / w, 352f / h)

        fun pointInQuad(px: Float, py: Float): Boolean {
            val pts = listOf(tl.x * w to tl.y * h, tr.x * w to tr.y * h, br.x * w to br.y * h, bl.x * w to bl.y * h)
            var pos = 0
            var neg = 0
            for (i in 0 until 4) {
                val a = pts[i]
                val b = pts[(i + 1) % 4]
                val cross = (b.first - a.first) * (py - a.second) - (b.second - a.second) * (px - a.first)
                if (cross >= 0) pos++ else neg++
            }
            return pos == 4 || neg == 4
        }

        for (y in 0 until h) {
            for (x in 0 until w) {
                if (pointInQuad(x.toFloat(), y.toFloat())) {
                    // Add fake printed text bars inside the sheet
                    val isText = (y % 26 in 10..12) && (x in 85..240)
                    argb[y * w + x] = if (isText) 0xFF222222.toInt() else 0xFFF4F3EE.toInt()
                }
            }
        }

        val detected = DocumentRectifier.detectDocumentQuadFromArgb(argb, w, h)
        assertNotNull("Expected to detect trapezoidal white paper on dark desk", detected)
        val q = detected!!
        assertTrue("Detected quad must be convex", q.isConvex())
        assertEquals(tl.x, q.topLeft.x, 0.05f)
        assertEquals(tl.y, q.topLeft.y, 0.05f)
        assertEquals(tr.x, q.topRight.x, 0.05f)
        assertEquals(tr.y, q.topRight.y, 0.05f)
        assertEquals(br.x, q.bottomRight.x, 0.05f)
        assertEquals(br.y, q.bottomRight.y, 0.05f)
        assertEquals(bl.x, q.bottomLeft.x, 0.05f)
        assertEquals(bl.y, q.bottomLeft.y, 0.05f)

        // Verify homography warp maps corners into clean white sheet (average interior brightness > 190, no brown desk)
        val (warped, rw, rh) = DocumentRectifier.warpArgbBilinear(argb, w, h, q, maxOutputDim = 400)
        assertTrue(rw >= 180 && rh >= 250)
        var lumaSum = 0L
        var count = 0
        for (y in (rh / 5) until (rh * 4 / 5) step 4) {
            for (x in (rw / 5) until (rw * 4 / 5) step 4) {
                val p = warped[y * rw + x]
                lumaSum += (((p ushr 16) and 0xFF) + ((p ushr 8) and 0xFF) + (p and 0xFF)) / 3
                count++
            }
        }
        val avgLuma = lumaSum / count
        assertTrue("Rectified interior average should be bright paper (avgLuma=$avgLuma)", avgLuma > 190)
    }

    @Test
    fun `DocumentRectifier homography solver roundtrips arbitrary quad`() {
        val src = doubleArrayOf(10.0, 20.0, 210.0, 35.0, 230.0, 320.0, 5.0, 300.0)
        val dst = doubleArrayOf(0.0, 0.0, 200.0, 0.0, 200.0, 300.0, 0.0, 300.0)
        val h = DocumentRectifier.solveHomography(src, dst)
        assertNotNull(h)
        val m = h!!
        for (i in 0 until 4) {
            val sx = src[i * 2]
            val sy = src[i * 2 + 1]
            val denom = m[6] * sx + m[7] * sy + 1.0
            val px = (m[0] * sx + m[1] * sy + m[2]) / denom
            val py = (m[3] * sx + m[4] * sy + m[5]) / denom
            assertEquals(dst[i * 2], px, 1e-4)
            assertEquals(dst[i * 2 + 1], py, 1e-4)
        }
    }
}
