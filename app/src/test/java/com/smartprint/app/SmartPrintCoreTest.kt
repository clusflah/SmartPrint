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
import com.smartprint.app.scanner.DetectionEngine
import com.smartprint.app.scanner.HybridDocumentDetector
import com.smartprint.app.scanner.OnnxDocumentModel
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import com.smartprint.app.scanner.EsclScannerClient
import com.smartprint.app.scanner.UvcBulkFrameAssembler
import com.smartprint.app.scanner.UvcCameraEngine
import com.smartprint.app.scanner.UvcDescriptorParser
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.NormalizedPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun `DocumentRectifier detects 95 percent high-coverage A4 doc without snapping to red header or text`() {
        val w = 320
        val h = 240
        val argb = IntArray(w * h) { 0xFF181A1E.toInt() } // dark high-speed scanner mat

        // 95% coverage white A4 sheet: 3% margin left/right/top/bottom
        val x0 = 10; val x1 = 310
        val y0 = 8;  val y1 = 232
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                argb[y * w + x] = 0xFFF5F5F2.toInt()
            }
        }
        // Thick red official header rule inside paper
        for (y in 48..52) {
            for (x in 32..288) {
                argb[y * w + x] = 0xFFC62828.toInt()
            }
        }
        // Dense printed Chinese text blocks inside paper
        for (row in 70..205 step 10) {
            for (y in row until (row + 5).coerceAtMost(210)) {
                for (x in 36..284) {
                    if ((x % 7) != 0) argb[y * w + x] = 0xFF1E1E1E.toInt()
                }
            }
        }

        val detected = DocumentRectifier.detectDocumentQuadFromArgb(argb, w, h)
        assertNotNull("High-coverage 95% A4 sheet on dark mat must not return null", detected)
        val q = detected!!
        assertEquals(x0.toFloat() / w, q.topLeft.x, 0.03f)
        assertEquals(y0.toFloat() / h, q.topLeft.y, 0.03f)
        assertEquals(x1.toFloat() / w, q.topRight.x, 0.03f)
        assertEquals(y0.toFloat() / h, q.topRight.y, 0.03f)
        assertEquals(x1.toFloat() / w, q.bottomRight.x, 0.03f)
        assertEquals(y1.toFloat() / h, q.bottomRight.y, 0.03f)
        assertEquals(x0.toFloat() / w, q.bottomLeft.x, 0.03f)
        assertEquals(y1.toFloat() / h, q.bottomLeft.y, 0.03f)
    }

    @Test
    fun `DocumentRectifier ignores strong interior black table box and locks onto outer paper edges`() {
        val w = 320
        val h = 400
        val argb = IntArray(w * h) { 0xFF3E342E.toInt() } // dark desk

        // Outer white paper: 12%..88%
        val px0 = 38; val px1 = 282
        val py0 = 48; val py1 = 352
        for (y in py0 until py1) {
            for (x in px0 until px1) {
                argb[y * w + x] = 0xFFF3F2EC.toInt()
            }
        }
        // High-contrast full-width black table box well inside the paper
        val tx0 = 76; val tx1 = 244
        val ty0 = 100; val ty1 = 300
        for (y in ty0..ty1) {
            for (x in tx0..tx1) {
                val onBorder = (y in ty0..(ty0 + 4)) || (y in (ty1 - 4)..ty1) ||
                    (x in tx0..(tx0 + 4)) || (x in (tx1 - 4)..tx1)
                if (onBorder) argb[y * w + x] = 0xFF101010.toInt()
            }
        }

        val detected = DocumentRectifier.detectDocumentQuadFromArgb(argb, w, h)
        assertNotNull(detected)
        val q = detected!!
        assertEquals(px0.toFloat() / w, q.topLeft.x, 0.035f)
        assertEquals(py0.toFloat() / h, q.topLeft.y, 0.035f)
        assertEquals(px1.toFloat() / w, q.bottomRight.x, 0.035f)
        assertEquals(py1.toFloat() / h, q.bottomRight.y, 0.035f)
    }

    @Test
    fun `DocumentRectifier handles high-coverage document with one side flush against frame`() {
        val w = 320
        val h = 240
        val argb = IntArray(w * h) { 0xFF1A1D22.toInt() }

        // Right side flush with frame (x1 = w), other 3 sides have narrow dark strips
        val x0 = 14; val x1 = w
        val y0 = 10; val y1 = 228
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                argb[y * w + x] = 0xFFF4F4F0.toInt()
            }
        }

        val detected = DocumentRectifier.detectDocumentQuadFromArgb(argb, w, h)
        assertNotNull("Flush-side high-coverage document should still be detected", detected)
        val q = detected!!
        assertEquals(x0.toFloat() / w, q.topLeft.x, 0.035f)
        assertEquals(y0.toFloat() / h, q.topLeft.y, 0.035f)
        assertEquals(1.0f, q.topRight.x, 0.03f)
        assertEquals(y1.toFloat() / h, q.bottomLeft.y, 0.035f)
    }

    @Test
    fun `DocumentRectifier rotateQuad and unrotateQuad roundtrip losslessly for 0 90 180 270`() {
        val orig = DocumentQuad(
            topLeft = NormalizedPoint(0.08f, 0.12f),
            topRight = NormalizedPoint(0.91f, 0.15f),
            bottomRight = NormalizedPoint(0.88f, 0.92f),
            bottomLeft = NormalizedPoint(0.05f, 0.87f)
        )
        for (deg in listOf(0, 90, 180, 270)) {
            val rotated = DocumentRectifier.rotateQuad(orig, deg)
            assertTrue("Rotated quad at $deg must remain convex", rotated.isConvex())
            val restored = DocumentRectifier.unrotateQuad(rotated, deg)
            assertEquals(orig.topLeft.x, restored.topLeft.x, 1e-4f)
            assertEquals(orig.topLeft.y, restored.topLeft.y, 1e-4f)
            assertEquals(orig.topRight.x, restored.topRight.x, 1e-4f)
            assertEquals(orig.topRight.y, restored.topRight.y, 1e-4f)
            assertEquals(orig.bottomRight.x, restored.bottomRight.x, 1e-4f)
            assertEquals(orig.bottomRight.y, restored.bottomRight.y, 1e-4f)
            assertEquals(orig.bottomLeft.x, restored.bottomLeft.x, 1e-4f)
            assertEquals(orig.bottomLeft.y, restored.bottomLeft.y, 1e-4f)
        }
    }

    @Test
    fun `DocumentRectifier detects 96_5 percent ultra-narrow dark border doc narrower than closeRadius`() {
        val w = 300
        val h = 225
        val argb = IntArray(w * h) { 0xFF15171A.toInt() } // pitch dark desk mat

        // Ultra-narrow 4px (~1.7%) dark border on top/bottom and 5px (~1.7%) on left/right (narrower than closeRadius=7!)
        val x0 = 5; val x1 = 295
        val y0 = 4; val y1 = 221
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                argb[y * w + x] = 0xFFF2F2EE.toInt()
            }
        }
        // Bold dark/red official header rule inside paper
        for (y in 42..46) {
            for (x in 28..272) {
                argb[y * w + x] = 0xFFB71C1C.toInt()
            }
        }
        // Dense printed Chinese text lines
        for (row in 62..195 step 9) {
            for (y in row until (row + 4).coerceAtMost(200)) {
                for (x in 30..270) {
                    if ((x % 6) != 0) argb[y * w + x] = 0xFF202020.toInt()
                }
            }
        }

        val detected = DocumentRectifier.detectDocumentQuadFromArgb(argb, w, h)
        assertNotNull("96.5% coverage A4 doc with 4-5px dark border must still be detected", detected)
        val q = detected!!
        assertEquals(x0.toFloat() / w, q.topLeft.x, 0.03f)
        assertEquals(y0.toFloat() / h, q.topLeft.y, 0.03f)
        assertEquals(x1.toFloat() / w, q.topRight.x, 0.03f)
        assertEquals(y0.toFloat() / h, q.topRight.y, 0.03f)
        assertEquals(x1.toFloat() / w, q.bottomRight.x, 0.03f)
        assertEquals(y1.toFloat() / h, q.bottomRight.y, 0.03f)
        assertEquals(x0.toFloat() / w, q.bottomLeft.x, 0.03f)
        assertEquals(y1.toFloat() / h, q.bottomLeft.y, 0.03f)
    }

    private fun resolveOnnxModelFile(): File {
        val candidates = listOf(
            File("src/main/assets/models/docaligner_lcnet100.onnx"),
            File("app/src/main/assets/models/docaligner_lcnet100.onnx")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
            ?: throw AssertionError("docaligner_lcnet100.onnx not found in expected asset paths: ${candidates.map { it.absolutePath }}")
    }

    @Test
    fun `OnnxDocumentModel preprocessArgbToBgrNchw outputs exact BGR channel order normalized by 255`() {
        val argb = IntArray(4 * 4) { 0xFFC86432.toInt() } // R=200, G=100, B=50
        val nchw = OnnxDocumentModel.preprocessArgbToBgrNchw(argb, 4, 4, targetW = 4, targetH = 4)
        assertEquals(3 * 16, nchw.size)
        assertEquals(50f / 255f, nchw[0], 1e-5f)       // plane 0 = B
        assertEquals(100f / 255f, nchw[16], 1e-5f)     // plane 1 = G
        assertEquals(200f / 255f, nchw[32], 1e-5f)     // plane 2 = R
    }

    @Test
    fun `OnnxDocumentModel decodeHeatmapToQuad extracts subpixel centroids and suppresses noise`() {
        val hmW = 128
        val hmH = 128
        val plane = hmW * hmH
        val heatmap = FloatArray(4 * plane)

        val expected = listOf(
            NormalizedPoint(0.12f, 0.15f),
            NormalizedPoint(0.88f, 0.18f),
            NormalizedPoint(0.91f, 0.86f),
            NormalizedPoint(0.09f, 0.83f)
        )

        fun addGaussian(ch: Int, cxPx: Float, cyPx: Float, amp: Float, sigma: Float) {
            val offset = ch * plane
            val twoSig2 = 2f * sigma * sigma
            for (y in 0 until hmH) {
                for (x in 0 until hmW) {
                    val dx = (x + 0.5f) - cxPx
                    val dy = (y + 0.5f) - cyPx
                    val v = amp * exp(-(dx * dx + dy * dy) / twoSig2)
                    val idx = offset + y * hmW + x
                    if (v > heatmap[idx]) heatmap[idx] = v
                }
            }
        }

        expected.forEachIndexed { ch, pt ->
            addGaussian(ch, pt.x * hmW, pt.y * hmH, amp = 0.94f, sigma = 2.2f)
            // Inject an isolated distraction noise blob far from the real corner
            addGaussian(ch, (1f - pt.x) * hmW, (1f - pt.y) * hmH, amp = 0.36f, sigma = 1.0f)
        }

        val decoded = OnnxDocumentModel.decodeHeatmapToQuad(heatmap, 4, hmH, hmW)
        assertNotNull("Expected valid quad from 4-channel Gaussian heatmap", decoded.quad)
        val q = decoded.quad!!
        assertTrue(q.isConvex())
        assertTrue("Min confidence should be > 0.85", decoded.minConfidence > 0.85f)
        assertEquals(expected[0].x, q.topLeft.x, 0.015f)
        assertEquals(expected[0].y, q.topLeft.y, 0.015f)
        assertEquals(expected[1].x, q.topRight.x, 0.015f)
        assertEquals(expected[1].y, q.topRight.y, 0.015f)
        assertEquals(expected[2].x, q.bottomRight.x, 0.015f)
        assertEquals(expected[2].y, q.bottomRight.y, 0.015f)
        assertEquals(expected[3].x, q.bottomLeft.x, 0.015f)
        assertEquals(expected[3].y, q.bottomLeft.y, 0.015f)
    }

    @Test
    fun `OnnxDocumentModel decodeHeatmapToQuad rejects low confidence and collapsed corners`() {
        val hmW = 64
        val hmH = 64
        val plane = hmW * hmH
        val lowConfMap = FloatArray(4 * plane)
        lowConfMap[0 * plane + 8 * hmW + 8] = 0.90f
        lowConfMap[1 * plane + 8 * hmW + 55] = 0.90f
        lowConfMap[2 * plane + 55 * hmW + 55] = 0.90f
        lowConfMap[3 * plane + 55 * hmW + 8] = 0.14f // below minCornerPeak

        val lowRes = OnnxDocumentModel.decodeHeatmapToQuad(lowConfMap, 4, hmH, hmW)
        assertNull("Low-confidence 4th corner must be rejected", lowRes.quad)
        assertNotNull(lowRes.rejectReason)

        // Collapsed corners: ch0 and ch1 at identical coordinate
        val collapsedMap = FloatArray(4 * plane)
        collapsedMap[0 * plane + 10 * hmW + 10] = 0.95f
        collapsedMap[1 * plane + 10 * hmW + 11] = 0.95f
        collapsedMap[2 * plane + 54 * hmW + 54] = 0.95f
        collapsedMap[3 * plane + 54 * hmW + 10] = 0.95f

        val colRes = OnnxDocumentModel.decodeHeatmapToQuad(collapsedMap, 4, hmH, hmW)
        assertNull("Collapsed sliver quad must fail geometric gate", colRes.quad)
    }

    @Test
    fun `Real ONNX DocAligner LCNet100 detects tilted document on wooden desk end-to-end on JVM`() {
        val modelFile = resolveOnnxModelFile()
        val w = 320
        val h = 420
        val argb = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val grain = ((x * 3 + y) % 11) - 5
            val r = (74 + grain).coerceIn(0, 255)
            val g = (58 + grain).coerceIn(0, 255)
            val b = (48 + grain).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val tl = NormalizedPoint(58f / w, 48f / h)
        val tr = NormalizedPoint(266f / w, 66f / h)
        val br = NormalizedPoint(286f / w, 366f / h)
        val bl = NormalizedPoint(38f / w, 352f / h)
        val pts = listOf(tl.x * w to tl.y * h, tr.x * w to tr.y * h, br.x * w to br.y * h, bl.x * w to bl.y * h)

        fun pointInQuad(px: Float, py: Float): Boolean {
            var pos = 0; var neg = 0
            for (i in 0 until 4) {
                val a = pts[i]; val b = pts[(i + 1) % 4]
                val cross = (b.first - a.first) * (py - a.second) - (b.second - a.second) * (px - a.first)
                if (cross >= 0f) pos++ else neg++
            }
            return pos == 4 || neg == 4
        }

        for (y in 0 until h) {
            for (x in 0 until w) {
                if (pointInQuad(x.toFloat(), y.toFloat())) {
                    val isText = (y % 24 in 10..12) && (x in 85..238)
                    argb[y * w + x] = if (isText) 0xFF282828.toInt() else 0xFFF3F2EC.toInt()
                }
            }
        }

        OnnxDocumentModel.fromFile(modelFile).use { model ->
            val onnxRes = model.detectFromArgb(argb, w, h)
            val hybridRes = HybridDocumentDetector.detectFromArgb(model, argb, w, h)
            assertNotNull("Expected valid quad from real ONNX/Hybrid pipeline (${hybridRes.detail})", hybridRes.quad)
            val q = hybridRes.quad!!
            assertTrue(q.isConvex())
            assertEquals(tl.x, q.topLeft.x, 0.07f)
            assertEquals(tl.y, q.topLeft.y, 0.07f)
            assertEquals(tr.x, q.topRight.x, 0.07f)
            assertEquals(tr.y, q.topRight.y, 0.07f)
            assertEquals(br.x, q.bottomRight.x, 0.07f)
            assertEquals(br.y, q.bottomRight.y, 0.07f)
            assertEquals(bl.x, q.bottomLeft.x, 0.07f)
            assertEquals(bl.y, q.bottomLeft.y, 0.07f)
            // Verify real ONNX engine itself executed cleanly without runtime errors
            assertTrue("ONNX inference should execute quickly (< 5000ms), got ${onnxRes.inferenceMs}ms", onnxRes.inferenceMs < 5000L)
        }
    }

    @Test
    fun `Real ONNX Hybrid pipeline detects 95 percent high-coverage red-header A4 doc without text snap`() {
        val modelFile = resolveOnnxModelFile()
        val w = 320
        val h = 240
        val argb = IntArray(w * h) { 0xFF181A1E.toInt() }

        val x0 = 10; val x1 = 310
        val y0 = 8; val y1 = 232
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                argb[y * w + x] = 0xFFF5F5F2.toInt()
            }
        }
        // Thick red official header rule
        for (y in 48..52) {
            for (x in 32..288) {
                argb[y * w + x] = 0xFFC62828.toInt()
            }
        }
        // Dense printed Chinese text lines
        for (row in 70..205 step 10) {
            for (y in row until (row + 5).coerceAtMost(210)) {
                for (x in 36..284) {
                    if ((x % 7) != 0) argb[y * w + x] = 0xFF1E1E1E.toInt()
                }
            }
        }

        OnnxDocumentModel.fromFile(modelFile).use { model ->
            val res = HybridDocumentDetector.detectFromArgb(model, argb, w, h)
            assertNotNull("95% high-coverage A4 doc must be detected (${res.detail})", res.quad)
            assertTrue(res.engine == DetectionEngine.ENGINE_ONNX || res.engine == DetectionEngine.ENGINE_CV_FALLBACK)
            val q = res.quad!!
            assertTrue(q.isConvex())
            assertEquals(x0.toFloat() / w, q.topLeft.x, 0.05f)
            assertEquals(y0.toFloat() / h, q.topLeft.y, 0.05f)
            assertEquals(x1.toFloat() / w, q.topRight.x, 0.05f)
            assertEquals(y0.toFloat() / h, q.topRight.y, 0.05f)
            assertEquals(x1.toFloat() / w, q.bottomRight.x, 0.05f)
            assertEquals(y1.toFloat() / h, q.bottomRight.y, 0.05f)
            assertEquals(x0.toFloat() / w, q.bottomLeft.x, 0.05f)
            assertEquals(y1.toFloat() / h, q.bottomLeft.y, 0.05f)
        }
    }

    @Test
    fun `Real ONNX Hybrid pipeline detects document on light low-contrast wooden desk`() {
        val modelFile = resolveOnnxModelFile()
        val w = 320
        val h = 400
        // Light beige wooden desk background (~RGB 212, 198, 178)
        val argb = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val streak = ((y * 2 + x / 6) % 9) - 4
            val r = (212 + streak).coerceIn(0, 255)
            val g = (198 + streak).coerceIn(0, 255)
            val b = (178 + streak).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val x0 = 42; val x1 = 278
        val y0 = 52; val y1 = 348
        // Subtle 2px drop shadow around paper edge
        for (y in (y0 + 2)..(y1 + 3).coerceAtMost(h - 1)) {
            for (x in (x0 + 2)..(x1 + 3).coerceAtMost(w - 1)) {
                argb[y * w + x] = 0xFFB8AA98.toInt()
            }
        }
        // Bright white paper sheet with printed text
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val isText = (y in (y0 + 36)..(y1 - 36)) && (y % 20 in 8..10) && (x in (x0 + 24)..(x1 - 24))
                argb[y * w + x] = if (isText) 0xFF2B2B2B.toInt() else 0xFFFAFAFA.toInt()
            }
        }

        OnnxDocumentModel.fromFile(modelFile).use { model ->
            val res = HybridDocumentDetector.detectFromArgb(model, argb, w, h)
            assertNotNull("Low-contrast light wooden desk doc must be detected (${res.detail})", res.quad)
            val q = res.quad!!
            assertTrue(q.isConvex())
            assertEquals(x0.toFloat() / w, q.topLeft.x, 0.08f)
            assertEquals(y0.toFloat() / h, q.topLeft.y, 0.08f)
            assertEquals(x1.toFloat() / w, q.bottomRight.x, 0.08f)
            assertEquals(y1.toFloat() / h, q.bottomRight.y, 0.08f)
        }
    }

    @Test
    fun `UvcDescriptorParser parses bcdUVC from VC_HEADER and picks full-FOV 4_3 frame`() {
        val raw = ByteArrayOutputStream().apply {
            // VC Interface (intf 0, alt 0, class 0x0E, subclass 0x01)
            write(byteArrayOf(9, 0x04, 0, 0, 0, 0x0E, 0x01, 0, 0))
            // CS_INTERFACE VC_HEADER (bcdUVC = 0x0150 = UVC 1.5)
            write(byteArrayOf(13, 0x24, 0x01, 0x50, 0x01, 0x20, 0x00, 0, 0, 0, 0, 1, 1))
            // VS Interface (intf 1, alt 0, class 0x0E, subclass 0x02)
            write(byteArrayOf(9, 0x04, 1, 0, 1, 0x0E, 0x02, 0, 0))
            // CS_INTERFACE VS_FORMAT_MJPEG (formatIndex = 1)
            write(byteArrayOf(11, 0x24, 0x06, 1, 2, 1, 1, 0, 0, 0, 0))
            // Frame 1: 1920x1080 (16:9)
            write(
                byteArrayOf(
                    26, 0x24, 0x07, 1, 0,
                    0x80.toByte(), 0x07, 0x38, 0x04,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0x15, 0x16, 0x05, 0x00, 0
                )
            )
            // Frame 2: 2592x1944 (4:3)
            write(
                byteArrayOf(
                    26, 0x24, 0x07, 2, 0,
                    0x20, 0x0A, 0x98.toByte(), 0x07,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0x2A, 0x2C, 0x0A, 0x00, 0
                )
            )
            // Bulk IN endpoint 0x81
            write(byteArrayOf(7, 0x05, 0x81.toByte(), 0x02, 0x00, 0x02, 0x00))
        }.toByteArray()

        val cfg = UvcDescriptorParser.parse(raw)
        assertNotNull(cfg)
        assertEquals(0x0150, cfg!!.bcdUvc)
        val fullFov = cfg.pickBestFullFovDocumentFrame()
        assertNotNull(fullFov)
        assertEquals(2592, fullFov!!.width)
        assertEquals(1944, fullFov.height)
    }

    @Test
    fun `UvcCameraEngine negotiateProbeCommitPure switches to 3264x2448 when 26-byte probe is rejected`() {
        val targetFrame = UvcDescriptorParser.UvcFrameOption(
            formatIndex = 1,
            frameIndex = 5,
            width = 3264,
            height = 2448,
            defaultFrameInterval = 666666
        )
        var currentFmt = 1
        var currentFrm = 1 // default 1920x1080
        var committedFrm = -1
        var committedLen = -1

        val res = UvcCameraEngine.negotiateProbeCommitPure(
            streamingIntf = 1,
            bcdUvc = 0x0100, // Even if descriptor claimed 1.0, camera actually enforces 34-byte UVC 1.1!
            frame = targetFrame
        ) { reqType, req, value, _, buf, len, _ ->
            when {
                reqType == 0xA1 && req == 0x85 -> -1 // GET_LEN unsupported
                reqType == 0x21 && req == 0x01 && value == 0x0100 -> {
                    if (len != 34) -1
                    else {
                        currentFmt = buf[2].toInt() and 0xFF
                        currentFrm = buf[3].toInt() and 0xFF
                        len
                    }
                }
                reqType == 0xA1 && req == 0x81 && value == 0x0100 -> {
                    buf[2] = currentFmt.toByte()
                    buf[3] = currentFrm.toByte()
                    // Write maxFrame=2097152, maxPayload=3072
                    buf[20] = 0x20
                    buf[22] = 0x00; buf[23] = 0x0C
                    len
                }
                reqType == 0x21 && req == 0x01 && value == 0x0200 -> {
                    committedFrm = buf[3].toInt() and 0xFF
                    committedLen = len
                    len
                }
                else -> -1
            }
        }

        assertTrue("Expected exact resolution match at 34 bytes", res.exactMatch)
        assertEquals(34, res.probeLen)
        assertEquals(5, res.negotiatedFrameIndex)
        assertEquals(5, committedFrm)
        assertEquals(34, committedLen)
        assertEquals(3072, res.maxPayloadTransferSize)
    }

    @Test
    fun `UvcCameraEngine negotiateProbeCommitPure recovers from silent 26-byte ignore on UVC 1_5 camera`() {
        val targetFrame = UvcDescriptorParser.UvcFrameOption(
            formatIndex = 1,
            frameIndex = 6,
            width = 3264,
            height = 2448,
            defaultFrameInterval = 666666
        )
        var currentFmt = 1
        var currentFrm = 1 // stuck on default 1080p unless 48-byte UVC 1.5 struct is used
        var committedFrm = -1

        val res = UvcCameraEngine.negotiateProbeCommitPure(
            streamingIntf = 1,
            bcdUvc = 0x0110, // Descriptor claims 1.1, but firmware silently ignores <48B writes
            frame = targetFrame
        ) { reqType, req, value, _, buf, len, _ ->
            when {
                reqType == 0xA1 && req == 0x85 -> -1
                reqType == 0x21 && req == 0x01 && value == 0x0100 -> {
                    if (len == 48) {
                        currentFmt = buf[2].toInt() and 0xFF
                        currentFrm = buf[3].toInt() and 0xFF
                    }
                    // Silently ACK even 26/34-byte writes without applying them (classic Sonix quirk)
                    len
                }
                reqType == 0xA1 && req == 0x81 && value == 0x0100 -> {
                    buf[2] = currentFmt.toByte()
                    buf[3] = currentFrm.toByte()
                    buf[22] = 0x00; buf[23] = 0x40 // 16384 payload
                    len
                }
                reqType == 0x21 && req == 0x01 && value == 0x0200 -> {
                    committedFrm = buf[3].toInt() and 0xFF
                    len
                }
                else -> -1
            }
        }

        assertTrue("Expected recovery to 48-byte exact match", res.exactMatch)
        assertEquals(48, res.probeLen)
        assertEquals(6, res.negotiatedFrameIndex)
        assertEquals(6, committedFrm)
    }

    @Test
    fun `OnnxDocumentModel refineQuadAgainstInteriorPrintedLines expands certificate border back to true paper edges`() {
        val w = 256
        val h = 256
        val argb = IntArray(w * h) { 0xFF14161A.toInt() } // black desk mat

        // Paper occupies x=[0..248] (left flush against frame, right has 8px dark strip), y=[12..242]
        val paperX0 = 0; val paperX1 = 248
        val paperY0 = 12; val paperY1 = 242
        for (y in paperY0 until paperY1) {
            for (x in paperX0 until paperX1) {
                argb[y * w + x] = 0xFFE6EAE6.toInt()
            }
        }
        // Bold printed black certificate border box 18px inside left & right margins
        val bx0 = 18; val bx1 = 230; val by0 = 24; val by1 = 232
        for (y in by0..by1) {
            for (x in bx0..bx1) {
                if (y <= by0 + 1 || y >= by1 - 1 || x <= bx0 + 1 || x >= bx1 - 1) {
                    argb[y * w + x] = 0xFF202020.toInt()
                }
            }
        }

        // Simulate ONNX snapping left & right onto the printed black border box while top/bottom are accurate
        val overCropped = DocumentQuad(
            topLeft = NormalizedPoint(bx0.toFloat() / w, paperY0.toFloat() / h),
            topRight = NormalizedPoint(bx1.toFloat() / w, paperY0.toFloat() / h),
            bottomRight = NormalizedPoint(bx1.toFloat() / w, paperY1.toFloat() / h),
            bottomLeft = NormalizedPoint(bx0.toFloat() / w, paperY1.toFloat() / h)
        )

        val refined = OnnxDocumentModel.refineQuadAgainstInteriorPrintedLines(overCropped, argb, w, h)
        assertTrue(refined.isConvex())
        // Left should expand out to flush paper edge (~0.0), preserving printed border & margin
        assertTrue("Left should expand to <= 0.02, got ${refined.topLeft.x}", refined.topLeft.x <= 0.02f)
        // Right should expand past printed border (0.898) to true paper edge (~0.968) without grabbing dark desk
        assertEquals(paperX1.toFloat() / w, refined.topRight.x, 0.03f)
        // Top & bottom had black desk outside so they must remain tightly locked on the paper edge
        assertEquals(paperY0.toFloat() / h, refined.topLeft.y, 0.02f)
        assertEquals(paperY1.toFloat() / h, refined.bottomLeft.y, 0.02f)
    }

    @Test
    fun `OnnxDocumentModel refineQuadAgainstInteriorPrintedLines leaves true light wooden desk edges untouched`() {
        val w = 256
        val h = 256
        val argb = IntArray(w * h) { 0xFFD4C6B2.toInt() } // light beige wooden desk
        val x0 = 36; val x1 = 220; val y0 = 32; val y1 = 224
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                argb[y * w + x] = 0xFFFAFAFA.toInt()
            }
        }
        val exact = DocumentQuad(
            topLeft = NormalizedPoint(x0.toFloat() / w, y0.toFloat() / h),
            topRight = NormalizedPoint(x1.toFloat() / w, y0.toFloat() / h),
            bottomRight = NormalizedPoint(x1.toFloat() / w, y1.toFloat() / h),
            bottomLeft = NormalizedPoint(x0.toFloat() / w, y1.toFloat() / h)
        )
        val refined = OnnxDocumentModel.refineQuadAgainstInteriorPrintedLines(exact, argb, w, h)
        assertEquals(exact, refined)
    }

    private fun buildCalibrationCertificateOnDarkMat(
        w: Int = 300,
        h: Int = 400
    ): Pair<IntArray, DocumentQuad> {
        val argb = IntArray(w * h) { 0xFF0A0A0D.toInt() }
        val tl = NormalizedPoint(0.045f, 0.005f)
        val tr = NormalizedPoint(0.965f, 0.040f)
        val br = NormalizedPoint(0.950f, 0.990f)
        val bl = NormalizedPoint(0.060f, 0.992f)
        val gt = DocumentQuad(tl, tr, br, bl)

        val pts = listOf(tl.x * w to tl.y * h, tr.x * w to tr.y * h, br.x * w to br.y * h, bl.x * w to bl.y * h)
        fun inPaper(px: Float, py: Float): Boolean {
            var pos = 0; var neg = 0
            for (i in 0 until 4) {
                val a = pts[i]; val b = pts[(i + 1) % 4]
                val cross = (b.first - a.first) * (py - a.second) - (b.second - a.second) * (px - a.first)
                if (cross >= 0f) pos++ else neg++
            }
            return pos == 4 || neg == 4
        }

        val bx0 = (w * 0.13f).toInt(); val bx1 = (w * 0.88f).toInt()
        val by0 = (h * 0.11f).toInt(); val by1 = (h * 0.90f).toInt()
        val sx0 = (w * 0.04f).toInt(); val sx1 = (w * 0.22f).toInt()
        val sy0 = (h * 0.34f).toInt(); val sy1 = (h * 0.48f).toInt()
        val rcx = w * 0.94f; val rcy = h * 0.64f; val rr = w * 0.085f

        for (y in 0 until h) {
            for (x in 0 until w) {
                if (inPaper(x + 0.5f, y + 0.5f)) {
                    var col = 0xFFD2D4D8.toInt()
                    // Left edge shadow bridging outer edge into inner border
                    if (x in sx0..sx1 && y in sy0..sy1) {
                        col = 0xFF54565A.toInt()
                    }
                    // Double black printed certificate frame
                    val onOuterFrame = (x in bx0..bx1 && (y in by0..(by0 + 2) || y in (by1 - 2)..by1)) ||
                        (y in by0..by1 && (x in bx0..(bx0 + 2) || x in (bx1 - 2)..bx1))
                    val onInnerFrame = (x in (bx0 + 4)..(bx1 - 4) && (y == by0 + 4 || y == by1 - 4)) ||
                        (y in (by0 + 4)..(by1 - 4) && (x == bx0 + 4 || x == bx1 - 4))
                    if (onOuterFrame || onInnerFrame) {
                        col = 0xFF18181C.toInt()
                    }
                    // Printed text bars
                    if (x in (bx0 + 18)..(bx1 - 18) && y in (by0 + 26)..(by1 - 26) && (y % 22 in 0..2)) {
                        col = 0xFF28282C.toInt()
                    }
                    // Cross-edge red calibration stamp (骑缝章) bridging right dark mat into inner black border
                    val dist = hypot((x - rcx).toDouble(), (y - rcy).toDouble()).toFloat()
                    if (abs(dist - rr) <= 3.5f || abs(dist - (rr - 6f)) <= 1.8f) {
                        col = 0xFFAF1C20.toInt()
                    }
                    argb[y * w + x] = col
                }
            }
        }
        return argb to gt
    }

    private fun rotateArgbCw90(src: IntArray, w: Int, h: Int): Triple<IntArray, Int, Int> {
        val dst = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            val nx = h - 1 - y
            for (x in 0 until w) {
                dst[x * h + nx] = src[row + x]
            }
        }
        return Triple(dst, h, w)
    }

    @Test
    fun `DocumentRectifier detectDarkMatPaperMask resists left shadow and cross-edge red stamp leak`() {
        val (argb, gt) = buildCalibrationCertificateOnDarkMat()
        val res = DocumentRectifier.detectDarkMatPaperMask(argb, 300, 400)
        assertTrue("Should classify pitch-black scan mat as dark mat", res.isDarkMat)
        assertNotNull("Anti-leak CV must detect outer paper quad", res.quad)
        assertNotNull(res.fgMask)
        assertTrue("Fit score should be >= 0.94, got ${res.fitScore}", res.fitScore >= 0.94f)
        val iou = DocumentRectifier.quadIoUWithMask(gt, res.fgMask!!, res.maskW, res.maskH)
        assertTrue("Detected mask must cover true outer paper, got IoU=$iou", iou >= 0.94f)
        val q = res.quad!!
        assertEquals(gt.topLeft.x, q.topLeft.x, 0.04f)
        assertEquals(gt.topLeft.y, q.topLeft.y, 0.04f)
        assertEquals(gt.topRight.x, q.topRight.x, 0.04f)
        assertEquals(gt.bottomRight.x, q.bottomRight.x, 0.04f)
        assertEquals(gt.bottomRight.y, q.bottomRight.y, 0.04f)
        assertEquals(gt.bottomLeft.x, q.bottomLeft.x, 0.04f)
        assertEquals(gt.bottomLeft.y, q.bottomLeft.y, 0.04f)
    }

    @Test
    fun `Real ONNX Hybrid pipeline locks outer paper corners on tight certificate across all 4 rotations`() {
        val modelFile = resolveOnnxModelFile()
        val (baseArgb, baseGt) = buildCalibrationCertificateOnDarkMat()

        var curArgb = baseArgb
        var curW = 300
        var curH = 400
        var curGt = baseGt

        OnnxDocumentModel.fromFile(modelFile).use { model ->
            for (deg in listOf(0, 90, 180, 270)) {
                val res = HybridDocumentDetector.detectFromArgb(model, curArgb, curW, curH)
                assertNotNull("rot=$deg returned null (${res.detail})", res.quad)
                val q = res.quad!!
                assertTrue("rot=$deg quad must be convex", q.isConvex())
                val mask = DocumentRectifier.detectDarkMatPaperMask(curArgb, curW, curH)
                assertNotNull(mask.fgMask)
                val iou = DocumentRectifier.quadIoUWithMask(q, mask.fgMask!!, mask.maskW, mask.maskH)
                assertTrue(
                    "rot=$deg drifted onto interior border (${res.engine}: ${res.detail}), IoU=$iou, quad=$q, gt=$curGt",
                    iou >= 0.93f
                )
                assertEquals("rot=$deg area mismatch (${res.detail})", curGt.area(), q.area(), 0.07f)

                val (nextArgb, nextW, nextH) = rotateArgbCw90(curArgb, curW, curH)
                curArgb = nextArgb
                curW = nextW
                curH = nextH
                curGt = DocumentRectifier.rotateQuad(curGt, 90)
            }
        }
    }
}
