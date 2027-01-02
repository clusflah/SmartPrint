package com.smartprint.app.document

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.smartprint.app.model.ColorMode
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.OrientationMode
import com.smartprint.app.model.PagesPerSheet
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.PrintSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.min

data class LoadedDocument(
    val title: String,
    val sourceType: String, // PDF, DOC, DOCX, TXT, IMAGE, TEST_PAGE
    val pdfFile: File,
    val pageCount: Int,
    val fileSizeBytes: Long
)

/**
 * Loads, converts, previews, and renders documents (PDF, DOC, DOCX, RTF, TXT/MD, Images, Test Page)
 * into print-ready PDFs or high-DPI Bitmaps with N-up, margins, orientation, and B&W enhancement.
 */
class DocumentProcessor(private val context: Context) {

    private val workDir: File
        get() = File(context.cacheDir, "smartprint_docs").apply { mkdirs() }

    suspend fun loadFromUris(uris: List<Uri>): Result<LoadedDocument> = withContext(Dispatchers.IO) {
        runCatching {
            require(uris.isNotEmpty()) { "未选择任何文件" }
            if (uris.size > 1) {
                return@runCatching convertImagesToPdf(uris, "图片合集 (${uris.size}页)")
            }
            val uri = uris.first()
            val fileName = resolveDisplayName(uri) ?: "未命名文档"
            val mime = context.contentResolver.getType(uri)?.lowercase().orEmpty()
            val lowerName = fileName.lowercase()
            val headerProbe = peekHeaderBytes(uri)
            val sniffed = if (headerProbe.isNotEmpty()) DocToPdfConverter.detectFormat(headerProbe) else null

            val isDocMimeOrExt = mime == "application/msword" ||
                mime == "application/vnd.ms-word" ||
                mime == "application/doc" ||
                mime == "application/ms-doc" ||
                mime.contains("wps-office.doc") && !mime.contains("docx") ||
                mime == "application/rtf" ||
                mime == "text/rtf" ||
                lowerName.endsWith(".doc") ||
                lowerName.endsWith(".rtf") ||
                lowerName.endsWith(".wps")

            val isDocxMimeOrExt = mime.contains("wordprocessingml") ||
                mime.contains("wps-office.docx") ||
                lowerName.endsWith(".docx")

            when {
                sniffed == DocToPdfConverter.DetectedDocFormat.PDF ||
                    mime == "application/pdf" || lowerName.endsWith(".pdf") ->
                    loadPdfUri(uri, fileName)

                isDocxMimeOrExt -> {
                    if (sniffed == DocToPdfConverter.DetectedDocFormat.OLE2_WORD97 ||
                        sniffed == DocToPdfConverter.DetectedDocFormat.RTF ||
                        sniffed == DocToPdfConverter.DetectedDocFormat.WORD2003_XML ||
                        sniffed == DocToPdfConverter.DetectedDocFormat.MHTML ||
                        sniffed == DocToPdfConverter.DetectedDocFormat.HTML
                    ) {
                        convertDocToPdf(uri, fileName, sniffed)
                    } else {
                        convertDocxToPdf(uri, fileName)
                    }
                }

                isDocMimeOrExt ->
                    convertDocToPdf(uri, fileName, sniffed)

                mime.startsWith("image/") || lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") ||
                    lowerName.endsWith(".png") || lowerName.endsWith(".webp") || lowerName.endsWith(".bmp") ->
                    convertImagesToPdf(listOf(uri), fileName)

                mime == "text/html" || lowerName.endsWith(".html") || lowerName.endsWith(".htm") ||
                    lowerName.endsWith(".mht") || lowerName.endsWith(".mhtml") ->
                    convertDocToPdf(uri, fileName, sniffed)

                mime.startsWith("text/") || lowerName.endsWith(".txt") || lowerName.endsWith(".md") ||
                    lowerName.endsWith(".csv") || lowerName.endsWith(".log") || lowerName.endsWith(".json") ->
                    convertTextToPdf(uri, fileName)

                sniffed == DocToPdfConverter.DetectedDocFormat.OLE2_WORD97 ||
                    sniffed == DocToPdfConverter.DetectedDocFormat.RTF ||
                    sniffed == DocToPdfConverter.DetectedDocFormat.WORD2003_XML ||
                    sniffed == DocToPdfConverter.DetectedDocFormat.MHTML ||
                    sniffed == DocToPdfConverter.DetectedDocFormat.HTML ->
                    convertDocToPdf(uri, fileName, sniffed)

                sniffed == DocToPdfConverter.DetectedDocFormat.DOCX_ZIP ->
                    convertDocxToPdf(uri, fileName)

                else -> {
                    // Attempt PDF open first, otherwise read as text
                    runCatching { loadPdfUri(uri, fileName) }
                        .getOrElse { convertTextToPdf(uri, fileName) }
                }
            }
        }
    }

    private fun loadPdfUri(uri: Uri, fileName: String): LoadedDocument {
        val outFile = File(workDir, "doc_${System.currentTimeMillis()}.pdf")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output -> input.copyTo(output) }
        } ?: throw IOException("无法读取所选 PDF 文件")

        val pages = countPdfPages(outFile)
        if (pages <= 0) throw IOException("PDF 文件为空或已加密损坏")
        return LoadedDocument(
            title = fileName,
            sourceType = "PDF",
            pdfFile = outFile,
            pageCount = pages,
            fileSizeBytes = outFile.length()
        )
    }

    private fun convertImagesToPdf(uris: List<Uri>, title: String): LoadedDocument {
        val pdfDoc = PdfDocument()
        val pageW = PaperSize.A4.widthPoints
        val pageH = PaperSize.A4.heightPoints
        val marginPts = 18f

        var pageNum = 0
        for (uri in uris) {
            val bitmap = decodeScaledBitmap(uri, maxDim = 2480) ?: continue
            pageNum++
            val isLandscapeImg = bitmap.width > bitmap.height
            val targetW = if (isLandscapeImg) pageH else pageW
            val targetH = if (isLandscapeImg) pageW else pageH

            val pageInfo = PdfDocument.PageInfo.Builder(targetW, targetH, pageNum).create()
            val page = pdfDoc.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            val availW = targetW - marginPts * 2
            val availH = targetH - marginPts * 2
            val scale = min(availW / bitmap.width, availH / bitmap.height)
            val drawW = bitmap.width * scale
            val drawH = bitmap.height * scale
            val left = (targetW - drawW) / 2f
            val top = (targetH - drawH) / 2f

            canvas.drawBitmap(bitmap, null, RectF(left, top, left + drawW, top + drawH), Paint(Paint.FILTER_BITMAP_FLAG))
            pdfDoc.finishPage(page)
            bitmap.recycle()
        }

        if (pageNum == 0) {
            pdfDoc.close()
            throw IOException("无法解码图片内容")
        }

        val outFile = File(workDir, "img_${System.currentTimeMillis()}.pdf")
        FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
        pdfDoc.close()

        return LoadedDocument(
            title = title,
            sourceType = "图片",
            pdfFile = outFile,
            pageCount = pageNum,
            fileSizeBytes = outFile.length()
        )
    }

    private fun convertTextToPdf(uri: Uri, title: String): LoadedDocument {
        val text = context.contentResolver.openInputStream(uri)?.use {
            it.readBytes().toString(StandardCharsets.UTF_8)
        } ?: throw IOException("无法读取文本文件")

        return renderPlainTextToPdf(text = text, title = title, sourceType = "文本")
    }

    /**
     * Full-featured OOXML (.docx) renderer supporting rich text styling, tables,
     * embedded DrawingML/VML images, textboxes, and full-page worksheet images.
     */
    private fun convertDocxToPdf(uri: Uri, title: String): LoadedDocument {
        val outFile = File(workDir, "docx_${System.currentTimeMillis()}.pdf")
        val pageCount = context.contentResolver.openInputStream(uri)?.use { input ->
            DocxToPdfConverter.convertToPdf(input, outFile)
        } ?: throw IOException("无法读取 Word (.docx) 文件")

        return LoadedDocument(
            title = title,
            sourceType = "Word (DOCX)",
            pdfFile = outFile,
            pageCount = pageCount,
            fileSizeBytes = outFile.length()
        )
    }

    /**
     * Full-featured legacy Word (.doc) / RTF / Word 2003 XML / MHTML / HTML renderer supporting
     * Chinese text, tables, formatting, and embedded inline/floating/DIB/WMF/EMF images.
     */
    private fun convertDocToPdf(
        uri: Uri,
        title: String,
        detectedHint: DocToPdfConverter.DetectedDocFormat?
    ): LoadedDocument {
        val outFile = File(workDir, "doc_${System.currentTimeMillis()}.pdf")
        val pageCount = context.contentResolver.openInputStream(uri)?.use { input ->
            DocToPdfConverter.convertToPdf(input, outFile)
        } ?: throw IOException("无法读取 Word (.doc) 文件")

        val sourceLabel = when (detectedHint) {
            DocToPdfConverter.DetectedDocFormat.DOCX_ZIP -> "Word (DOCX)"
            DocToPdfConverter.DetectedDocFormat.RTF -> "Word (RTF)"
            else -> "Word (DOC)"
        }
        return LoadedDocument(
            title = title,
            sourceType = sourceLabel,
            pdfFile = outFile,
            pageCount = pageCount,
            fileSizeBytes = outFile.length()
        )
    }

    private fun peekHeaderBytes(uri: Uri, maxBytes: Int = 2048): ByteArray {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf, total, maxBytes - total)
                    if (n <= 0) break
                    total += n
                }
                if (total == maxBytes) buf else buf.copyOf(total)
            } ?: ByteArray(0)
        }.getOrElse { ByteArray(0) }
    }

    fun renderPlainTextToPdf(text: String, title: String, sourceType: String): LoadedDocument {
        val pdfDoc = PdfDocument()
        val pageW = PaperSize.A4.widthPoints
        val pageH = PaperSize.A4.heightPoints
        val marginX = 42f
        val marginTop = 48f
        val marginBottom = 44f
        val contentW = (pageW - marginX * 2).toInt()
        val contentH = (pageH - marginTop - marginBottom).toInt()

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 11f
            typeface = Typeface.SANS_SERIF
        }
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            textSize = 8.5f
        }

        val fullLayout = StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, contentW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(3.5f, 1.15f)
            .setIncludePad(false)
            .build()

        var lineIdx = 0
        var pageNum = 0
        val totalLines = fullLayout.lineCount.coerceAtLeast(1)

        while (lineIdx < totalLines) {
            pageNum++
            val startY = fullLayout.getLineTop(lineIdx)
            var endLine = lineIdx
            while (endLine < totalLines && fullLayout.getLineBottom(endLine) - startY <= contentH) {
                endLine++
            }
            if (endLine == lineIdx) endLine++ // prevent infinite loop on tall line

            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create()
            val page = pdfDoc.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            // Subtle header & footer
            canvas.drawText(title.take(48), marginX, 28f, headerPaint)
            canvas.drawText("第 $pageNum 页", pageW - marginX - 36f, pageH - 18f, headerPaint)

            // Clip & draw current slice of StaticLayout
            val sliceBottom = fullLayout.getLineBottom(endLine - 1) - startY
            canvas.save()
            canvas.translate(marginX, marginTop)
            canvas.clipRect(0, 0, contentW, sliceBottom)
            canvas.translate(0f, -startY.toFloat())
            fullLayout.draw(canvas)
            canvas.restore()

            pdfDoc.finishPage(page)
            lineIdx = endLine
        }

        val outFile = File(workDir, "txt_${System.currentTimeMillis()}.pdf")
        FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
        pdfDoc.close()

        return LoadedDocument(
            title = title,
            sourceType = sourceType,
            pdfFile = outFile,
            pageCount = pageNum,
            fileSizeBytes = outFile.length()
        )
    }

    /**
     * Generates a professional A4 Chinese/English printer diagnostic test page.
     */
    suspend fun generateTestPagePdf(printer: DiscoveredPrinter?): Result<LoadedDocument> =
        withContext(Dispatchers.IO) {
            runCatching {
                val pdfDoc = PdfDocument()
                val pageW = PaperSize.A4.widthPoints
                val pageH = PaperSize.A4.heightPoints
                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
                val page = pdfDoc.startPage(pageInfo)
                val c = page.canvas
                c.drawColor(Color.WHITE)

                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = Color.parseColor("#CBD5E1")
                    strokeWidth = 1f
                }
                c.drawRect(24f, 24f, pageW - 24f, pageH - 24f, borderPaint)

                val headerBg = Paint().apply { color = Color.parseColor("#1D4ED8") }
                c.drawRect(24f, 24f, pageW - 24f, 96f, headerBg)

                val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 20f
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                c.drawText("智印助手 — A4 打印测试页", 42f, 58f, titlePaint)

                val subTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#DBEAFE")
                    textSize = 10f
                }
                val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
                c.drawText("打印时间: $nowStr  |  标准 A4 (210 × 297 mm)", 42f, 80f, subTitlePaint)

                val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#0F172A")
                    textSize = 11f
                }
                val boldPaint = Paint(bodyPaint).apply {
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    textSize = 12.5f
                }

                var y = 126f
                c.drawText("一、打印机与驱动自动适配信息", 42f, y, boldPaint)
                y += 22f
                val infoLines = listOf(
                    "目标打印机：${printer?.name ?: "未指定（预览测试）"}",
                    "品牌与型号：${printer?.brand?.displayName ?: "-"} / ${printer?.model ?: "-"}",
                    "连接通道：${printer?.connectionSummary ?: "-"}",
                    "自动匹配驱动：${printer?.driverMatch?.selectedDriver?.displayName ?: "默认 PDF / PWG"}",
                    "适配说明：${printer?.driverMatch?.reason ?: "标准 A4 文档测试"}"
                )
                for (line in infoLines) {
                    c.drawText(line, 42f, y, bodyPaint)
                    y += 18f
                }

                y += 14f
                c.drawText("二、色彩与灰度渐变测试 (CMYK / RGB / Grayscale)", 42f, y, boldPaint)
                y += 16f
                val swatchColors = listOf(
                    Color.CYAN to "C 青",
                    Color.MAGENTA to "M 品红",
                    Color.YELLOW to "Y 黄",
                    Color.BLACK to "K 黑",
                    Color.RED to "R 红",
                    Color.GREEN to "G 绿",
                    Color.BLUE to "B 蓝"
                )
                val swatchW = (pageW - 84f) / swatchColors.size
                swatchColors.forEachIndexed { idx, (col, label) ->
                    val left = 42f + idx * swatchW
                    val p = Paint().apply { color = col }
                    c.drawRect(left, y, left + swatchW - 6f, y + 34f, p)
                    c.drawText(label, left + 4f, y + 48f, Paint(bodyPaint).apply { textSize = 9f })
                }

                y += 66f
                // 10-step grayscale bar
                val grayStepW = (pageW - 84f) / 10f
                for (i in 0 until 10) {
                    val v = (255 - i * 28).coerceAtLeast(0)
                    val gp = Paint().apply { color = Color.rgb(v, v, v) }
                    val left = 42f + i * grayStepW
                    c.drawRect(left, y, left + grayStepW, y + 24f, gp)
                    c.drawRect(left, y, left + grayStepW, y + 24f, borderPaint)
                }

                y += 52f
                c.drawText("三、中英文字体清晰度与细线对齐测试", 42f, y, boldPaint)
                y += 22f
                val sampleSizes = listOf(8f, 10f, 12f, 15f)
                for (sz in sampleSizes) {
                    val tp = Paint(bodyPaint).apply { textSize = sz }
                    c.drawText(
                        "${sz.toInt()}pt：智印助手支持惠普、佳能、爱普生、兄弟等主流办公打印机。The quick brown fox 0123456789.",
                        42f,
                        y,
                        tp
                    )
                    y += sz + 11f
                }

                y += 12f
                val linePaint = Paint().apply { color = Color.BLACK; strokeWidth = 0.5f }
                for (i in 0..8) {
                    linePaint.strokeWidth = 0.25f + i * 0.35f
                    c.drawLine(42f, y + i * 10f, pageW - 42f, y + i * 10f, linePaint)
                }

                c.drawText(
                    "若本页文字边缘锐利、四周灰框完整，说明驱动与纸张边距适配正常。",
                    42f,
                    pageH - 42f,
                    Paint(bodyPaint).apply { color = Color.parseColor("#475569"); textSize = 9.5f }
                )

                pdfDoc.finishPage(page)
                val outFile = File(workDir, "test_page_${System.currentTimeMillis()}.pdf")
                FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
                pdfDoc.close()

                LoadedDocument(
                    title = "SmartPrint A4 打印测试页.pdf",
                    sourceType = "测试页",
                    pdfFile = outFile,
                    pageCount = 1,
                    fileSizeBytes = outFile.length()
                )
            }
        }

    fun countPdfPages(pdfFile: File): Int {
        return ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer -> renderer.pageCount }
        }
    }

    /**
     * Renders a single preview page bitmap at screen resolution.
     */
    suspend fun renderPreviewPage(
        pdfFile: File,
        pageIndex: Int,
        maxWidthPx: Int = 900,
        colorMode: ColorMode = ColorMode.COLOR
    ): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return@runCatching null
                    renderer.openPage(pageIndex).use { page ->
                        val scale = maxWidthPx.toFloat() / page.width.coerceAtLeast(1)
                        val w = (page.width * scale).toInt().coerceAtLeast(1)
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        applyColorMode(bmp, colorMode)
                    }
                }
            }
        }.getOrNull()
    }

    /**
     * Renders all selected pages into final print sheets (applying page range, orientation,
     * N-up 1/2/4 pages per sheet, margins, and color/B&W enhancement) at target DPI.
     */
    suspend fun renderPrintSheets(
        pdfFile: File,
        settings: PrintSettings,
        targetDpi: Int
    ): List<Bitmap> = withContext(Dispatchers.IO) {
        val sheets = mutableListOf<Bitmap>()
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val selectedIndices = PageRangeParser.parse(settings.pageRangeText, renderer.pageCount)
                    .getOrElse { (0 until renderer.pageCount).toList() }
                if (selectedIndices.isEmpty()) return@withContext emptyList()

                val baseW = settings.paperSize.pixelWidth(targetDpi)
                val baseH = settings.paperSize.pixelHeight(targetDpi)
                val sheetW = if (settings.orientation == OrientationMode.LANDSCAPE) baseH else baseW
                val sheetH = if (settings.orientation == OrientationMode.LANDSCAPE) baseW else baseH
                val marginPx = (settings.marginMm / 25.4f * targetDpi).toInt()

                val nUp = settings.pagesPerSheet.count
                val totalSheets = ceil(selectedIndices.size.toDouble() / nUp).toInt()

                for (sheetIdx in 0 until totalSheets) {
                    val sheetBmp = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(sheetBmp)
                    canvas.drawColor(Color.WHITE)

                    val slotIndices = selectedIndices.subList(
                        sheetIdx * nUp,
                        min((sheetIdx + 1) * nUp, selectedIndices.size)
                    )

                    val rects = computeNUpSlots(sheetW, sheetH, marginPx, settings.pagesPerSheet)
                    slotIndices.forEachIndexed { slotPos, pageIndex ->
                        val slotRect = rects[slotPos]
                        renderer.openPage(pageIndex).use { page ->
                            val renderBmp = renderPageIntoSlot(page, slotRect, settings)
                            canvas.drawBitmap(renderBmp, slotRect.left.toFloat(), slotRect.top.toFloat(), null)
                            renderBmp.recycle()
                        }
                    }

                    val finalSheet = applyColorMode(sheetBmp, settings.colorMode)
                    sheets.add(finalSheet)
                }
            }
        }
        sheets
    }

    /**
     * Builds a clean printable PDF honoring page range, N-up, orientation, and color mode.
     * If none of those transform the original PDF, returns the original vector PDF directly!
     */
    suspend fun buildPrintablePdf(
        sourcePdf: File,
        settings: PrintSettings
    ): File = withContext(Dispatchers.IO) {
        val totalPages = countPdfPages(sourcePdf)
        val selected = PageRangeParser.parse(settings.pageRangeText, totalPages)
            .getOrElse { (0 until totalPages).toList() }

        val needsTransform = selected.size != totalPages ||
            selected != (0 until totalPages).toList() ||
            settings.pagesPerSheet != PagesPerSheet.ONE ||
            settings.colorMode == ColorMode.DOCUMENT_ENHANCED_BW ||
            settings.orientation == OrientationMode.LANDSCAPE

        if (!needsTransform) {
            return@withContext sourcePdf
        }

        val dpi = settings.quality.preferredDpi.coerceAtMost(300)
        val sheets = renderPrintSheets(sourcePdf, settings, dpi)
        val outFile = File(workDir, "job_out_${System.currentTimeMillis()}.pdf")
        val pdfDoc = PdfDocument()
        try {
            val scale = 72f / dpi
            sheets.forEachIndexed { idx, sheet ->
                val pageW = (sheet.width * scale).toInt().coerceAtLeast(1)
                val pageH = (sheet.height * scale).toInt().coerceAtLeast(1)
                val info = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
                val page = pdfDoc.startPage(info)
                page.canvas.drawBitmap(
                    sheet,
                    null,
                    Rect(0, 0, pageW, pageH),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
                pdfDoc.finishPage(page)
            }
            FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
        } finally {
            pdfDoc.close()
            sheets.forEach { it.recycle() }
        }
        outFile
    }

    private fun renderPageIntoSlot(
        page: PdfRenderer.Page,
        slotRect: Rect,
        settings: PrintSettings
    ): Bitmap {
        val slotW = slotRect.width().coerceAtLeast(1)
        val slotH = slotRect.height().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(slotW, slotH, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)

        val autoRotate = settings.orientation == OrientationMode.AUTO &&
            ((page.width > page.height) != (slotW > slotH))

        val srcW = if (autoRotate) page.height.toFloat() else page.width.toFloat()
        val srcH = if (autoRotate) page.width.toFloat() else page.height.toFloat()

        val scale = if (settings.fitToPage) {
            min(slotW / srcW, slotH / srcH)
        } else {
            min(slotW / srcW, slotH / srcH).coerceAtMost(1f)
        }

        val matrix = Matrix()
        if (autoRotate) {
            matrix.postRotate(90f)
            matrix.postTranslate(page.height.toFloat(), 0f)
        }
        matrix.postScale(scale, scale)
        val dx = (slotW - srcW * scale) / 2f
        val dy = (slotH - srcH * scale) / 2f
        matrix.postTranslate(dx, dy)

        page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        return bmp
    }

    private fun computeNUpSlots(
        sheetW: Int,
        sheetH: Int,
        margin: Int,
        pagesPerSheet: PagesPerSheet
    ): List<Rect> {
        val innerL = margin
        val innerT = margin
        val innerR = (sheetW - margin).coerceAtLeast(innerL + 1)
        val innerB = (sheetH - margin).coerceAtLeast(innerT + 1)
        val innerW = innerR - innerL
        val innerH = innerB - innerT
        val gap = (margin / 2).coerceAtLeast(8)

        return when (pagesPerSheet) {
            PagesPerSheet.ONE -> listOf(Rect(innerL, innerT, innerR, innerB))
            PagesPerSheet.TWO -> {
                if (sheetH >= sheetW) {
                    val halfH = (innerH - gap) / 2
                    listOf(
                        Rect(innerL, innerT, innerR, innerT + halfH),
                        Rect(innerL, innerT + halfH + gap, innerR, innerB)
                    )
                } else {
                    val halfW = (innerW - gap) / 2
                    listOf(
                        Rect(innerL, innerT, innerL + halfW, innerB),
                        Rect(innerL + halfW + gap, innerT, innerR, innerB)
                    )
                }
            }
            PagesPerSheet.FOUR -> {
                val halfW = (innerW - gap) / 2
                val halfH = (innerH - gap) / 2
                listOf(
                    Rect(innerL, innerT, innerL + halfW, innerT + halfH),
                    Rect(innerL + halfW + gap, innerT, innerR, innerT + halfH),
                    Rect(innerL, innerT + halfH + gap, innerL + halfW, innerB),
                    Rect(innerL + halfW + gap, innerT + halfH + gap, innerR, innerB)
                )
            }
        }
    }

    private fun applyColorMode(source: Bitmap, mode: ColorMode): Bitmap {
        if (mode == ColorMode.COLOR) return source

        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()

        val matrix = ColorMatrix().apply { setSaturation(0f) }
        if (mode == ColorMode.DOCUMENT_ENHANCED_BW) {
            // Boost contrast & brighten light-gray paper backgrounds to pure white
            val contrast = 1.65f
            val translate = (-0.5f * contrast + 0.5f) * 255f + 28f
            val contrastMatrix = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, translate,
                    0f, contrast, 0f, 0f, translate,
                    0f, 0f, contrast, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            matrix.postConcat(contrastMatrix)
        }

        paint.colorFilter = ColorMatrixColorFilter(matrix)
        canvas.drawBitmap(source, 0f, 0f, paint)
        if (out !== source) source.recycle()
        return out
    }

    private fun decodeScaledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        }
        var sample = 1
        while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull() ?: uri.lastPathSegment
    }
}
