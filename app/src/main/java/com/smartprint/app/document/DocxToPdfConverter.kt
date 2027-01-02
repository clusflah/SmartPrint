package com.smartprint.app.document

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import com.smartprint.app.model.PaperSize
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.min

/**
 * Pure-Kotlin OOXML (.docx) parser and rich A4 PDF renderer.
 * Supports:
 * - Styled paragraphs (alignment, bold, italic, underline, font sizes, colors, headings)
 * - Embedded images (DrawingML <a:blip>, VML <v:imagedata>, inline icons, block illustrations, full-page images)
 * - Tables (<w:tbl> / <w:tr> / <w:tc>) with borders, text, and images inside cells
 * - Structured Document Tags (<w:sdt>), Textboxes (<w:txbxContent>), Hyperlinks, and explicit page breaks
 * - Automatic fallback to word/media images if XML uses non-standard image containers
 */
object DocxToPdfConverter {

    sealed class DocxBlock {
        data class Paragraph(
            val alignment: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
            val spaceBeforePt: Float = 0f,
            val spaceAfterPt: Float = 5f,
            val pageBreakBefore: Boolean = false,
            val elements: List<InlineElement> = emptyList()
        ) : DocxBlock()

        data class Table(
            val rows: List<List<TableCell>>
        ) : DocxBlock()

        data object PageBreak : DocxBlock()
    }

    data class TableCell(
        val paragraphs: List<DocxBlock.Paragraph>,
        val gridSpan: Int = 1
    )

    sealed class InlineElement {
        data class TextRun(
            val text: String,
            val fontSizePt: Float = 10.5f,
            val bold: Boolean = false,
            val italic: Boolean = false,
            val underline: Boolean = false,
            val color: Int = Color.BLACK
        ) : InlineElement()

        data class ImageRun(
            val mediaPath: String,
            val bytes: ByteArray,
            val widthPt: Float?,
            val heightPt: Float?
        ) : InlineElement()

        data object PageBreak : InlineElement()
    }

    data class ParsedDocx(
        val blocks: List<DocxBlock>,
        val mediaCount: Int,
        val extractedTextChars: Int
    )

    /**
     * Parses a .docx InputStream into structured DocxBlocks (unit-testable on JVM & Android).
     */
    fun parseDocx(input: InputStream): ParsedDocx {
        val entries = readZipEntries(input)
        val rels = parseRelationships(entries["word/_rels/document.xml.rels"])
        val mediaMap = entries.filterKeys { it.lowercase().startsWith("word/media/") }

        val docXmlBytes = entries["word/document.xml"]
            ?: entries.entries.firstOrNull {
                val k = it.key.lowercase()
                k.startsWith("word/document") && k.endsWith(".xml")
            }?.value
            ?: throw IOException("无法找到 DOCX 正文文件 (word/document.xml)")

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(docXmlBytes))

        val blocks = mutableListOf<DocxBlock>()
        val bodyEl = findFirstElementByLocalName(doc.documentElement, "body") ?: doc.documentElement
        collectContainerBlocks(bodyEl, rels, entries, blocks)

        // Fallback: if document.xml yielded neither visible text nor images, but word/media/* has images,
        // render all media images in natural order (handles non-standard WPS/image-wrapped DOCX files).
        val textChars = countTextChars(blocks)
        val imageRefs = countImages(blocks)
        if (textChars == 0 && imageRefs == 0 && mediaMap.isNotEmpty()) {
            val sortedMedia = mediaMap.entries.sortedWith(compareBy { naturalSortKey(it.key) })
            sortedMedia.forEachIndexed { idx, (path, bytes) ->
                if (idx > 0) blocks.add(DocxBlock.PageBreak)
                blocks.add(
                    DocxBlock.Paragraph(
                        alignment = Layout.Alignment.ALIGN_CENTER,
                        spaceAfterPt = 0f,
                        elements = listOf(InlineElement.ImageRun(path, bytes, null, null))
                    )
                )
            }
        }

        return ParsedDocx(
            blocks = blocks,
            mediaCount = mediaMap.size,
            extractedTextChars = countTextChars(blocks)
        )
    }

    /**
     * Converts a .docx InputStream to a paginated A4 PDF file.
     * Returns the rendered page count.
     */
    fun convertToPdf(input: InputStream, outputPdfFile: File): Int {
        val parsed = parseDocx(input)
        return renderParsedToPdf(parsed, outputPdfFile, formatLabel = "DOCX")
    }

    /**
     * Renders any ParsedDocx (from .docx, .doc, .rtf, Word XML, or MHTML/HTML)
     * into a paginated A4 PDF file and returns the rendered page count.
     */
    fun renderParsedToPdf(
        parsed: ParsedDocx,
        outputPdfFile: File,
        formatLabel: String = "Word"
    ): Int {
        val hasAnyContent = parsed.blocks.any { block ->
            when (block) {
                is DocxBlock.Paragraph -> block.elements.any {
                    (it is InlineElement.TextRun && it.text.isNotBlank()) || it is InlineElement.ImageRun
                }
                is DocxBlock.Table -> block.rows.isNotEmpty()
                is DocxBlock.PageBreak -> false
            }
        }
        if (!hasAnyContent) {
            throw IOException("未能从 $formatLabel 文档中提取到可打印的文字或图片内容")
        }

        val pdfDoc = PdfDocument()
        val pageW = PaperSize.A4.widthPoints.toFloat() // 595pt
        val pageH = PaperSize.A4.heightPoints.toFloat() // 842pt

        // Check if this DOCX is essentially full-page images (no text, only images): use tighter margins
        val isImageOnlyDoc = parsed.extractedTextChars < 5 && parsed.mediaCount > 0
        val marginX = if (isImageOnlyDoc) 16f else 40f
        val marginTop = if (isImageOnlyDoc) 16f else 36f
        val marginBottom = if (isImageOnlyDoc) 16f else 36f
        val contentW = pageW - marginX * 2
        val maxY = pageH - marginBottom

        var pageNum = 0
        var currentPage: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var cursorY = marginTop
        var pageHasContent = false

        fun startNewPage() {
            currentPage?.let { pdfDoc.finishPage(it) }
            pageNum++
            val info = PdfDocument.PageInfo.Builder(pageW.toInt(), pageH.toInt(), pageNum).create()
            val page = pdfDoc.startPage(info)
            page.canvas.drawColor(Color.WHITE)
            currentPage = page
            canvas = page.canvas
            cursorY = marginTop
            pageHasContent = false
        }

        fun ensureSpace(neededHeight: Float) {
            if (currentPage == null) {
                startNewPage()
            } else if (pageHasContent && cursorY + neededHeight > maxY) {
                startNewPage()
            }
        }

        startNewPage()

        for (block in parsed.blocks) {
            when (block) {
                is DocxBlock.PageBreak -> {
                    if (pageHasContent) startNewPage()
                }

                is DocxBlock.Paragraph -> {
                    if (block.pageBreakBefore && pageHasContent) {
                        startNewPage()
                    }
                    cursorY = renderParagraph(
                        para = block,
                        marginX = marginX,
                        contentW = contentW,
                        marginTop = marginTop,
                        maxY = maxY,
                        getCanvas = { canvas!! },
                        getCursorY = { cursorY },
                        setCursorY = { cursorY = it },
                        markContent = { pageHasContent = true },
                        newPage = { startNewPage() }
                    )
                }

                is DocxBlock.Table -> {
                    renderTable(
                        table = block,
                        marginX = marginX,
                        contentW = contentW,
                        maxY = maxY,
                        getCanvas = { canvas!! },
                        getCursorY = { cursorY },
                        setCursorY = { cursorY = it },
                        markContent = { pageHasContent = true },
                        ensureSpace = { h -> ensureSpace(h) }
                    )
                }
            }
        }

        currentPage?.let { pdfDoc.finishPage(it) }
        FileOutputStream(outputPdfFile).use { pdfDoc.writeTo(it) }
        pdfDoc.close()
        return pageNum.coerceAtLeast(1)
    }

    private fun renderParagraph(
        para: DocxBlock.Paragraph,
        marginX: Float,
        contentW: Float,
        marginTop: Float,
        maxY: Float,
        getCanvas: () -> Canvas,
        getCursorY: () -> Float,
        setCursorY: (Float) -> Unit,
        markContent: () -> Unit,
        newPage: () -> Unit
    ): Float {
        if (para.elements.isEmpty()) {
            val nextY = getCursorY() + 8f
            if (nextY <= maxY) setCursorY(nextY)
            return getCursorY()
        }

        // Apply spaceBefore if not at top of page
        if (getCursorY() > marginTop + 1f && para.spaceBeforePt > 0f) {
            setCursorY((getCursorY() + para.spaceBeforePt).coerceAtMost(maxY))
        }

        // Partition elements into segments: large/block images render directly as full-res bitmaps,
        // while text runs + small inline icons render together via StaticLayout + ImageSpan!
        val pendingInline = mutableListOf<InlineElement>()

        fun flushInline() {
            if (pendingInline.isEmpty()) return
            val hasVisible = pendingInline.any {
                (it is InlineElement.TextRun && it.text.isNotEmpty()) || it is InlineElement.ImageRun
            }
            if (!hasVisible) {
                pendingInline.clear()
                return
            }

            val bitmapsToRecycle = mutableListOf<Bitmap>()
            val ssb = SpannableStringBuilder()
            for (el in pendingInline) {
                when (el) {
                    is InlineElement.TextRun -> {
                        val start = ssb.length
                        ssb.append(el.text)
                        val end = ssb.length
                        if (end > start) {
                            ssb.setSpan(AbsoluteSizeSpan(el.fontSizePt.toInt().coerceIn(7, 36), false), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            val style = when {
                                el.bold && el.italic -> Typeface.BOLD_ITALIC
                                el.bold -> Typeface.BOLD
                                el.italic -> Typeface.ITALIC
                                else -> Typeface.NORMAL
                            }
                            if (style != Typeface.NORMAL) {
                                ssb.setSpan(StyleSpan(style), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            if (el.underline) {
                                ssb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            if (el.color != Color.BLACK) {
                                ssb.setSpan(ForegroundColorSpan(el.color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        }
                    }

                    is InlineElement.ImageRun -> {
                        val bmp = decodeBitmapSafe(el.bytes, maxDim = 400)
                        if (bmp != null) {
                            bitmapsToRecycle.add(bmp)
                            val targetH = (el.heightPt ?: 14f).coerceIn(10f, 34f)
                            val targetW = el.widthPt?.coerceIn(10f, contentW * 0.45f)
                                ?: (targetH * bmp.width / bmp.height.coerceAtLeast(1))
                            @Suppress("DEPRECATION")
                            val drawable = BitmapDrawable(bmp)
                            drawable.setBounds(0, 0, targetW.toInt().coerceAtLeast(8), targetH.toInt().coerceAtLeast(8))
                            val start = ssb.length
                            ssb.append("\uFFFC")
                            ssb.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }

                    is InlineElement.PageBreak -> Unit
                }
            }
            pendingInline.clear()

            if (ssb.isEmpty()) {
                bitmapsToRecycle.forEach { it.recycle() }
                return
            }

            val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 10.5f
                typeface = Typeface.SANS_SERIF
            }
            val layout = StaticLayout.Builder
                .obtain(ssb, 0, ssb.length, basePaint, contentW.toInt().coerceAtLeast(40))
                .setAlignment(para.alignment)
                .setLineSpacing(2.5f, 1.15f)
                .setIncludePad(false)
                .build()

            // Draw line-by-line across pages cleanly
            var lineIdx = 0
            while (lineIdx < layout.lineCount) {
                val availH = maxY - getCursorY()
                val startLineTop = layout.getLineTop(lineIdx)
                var endLine = lineIdx
                while (endLine < layout.lineCount && (layout.getLineBottom(endLine) - startLineTop) <= availH) {
                    endLine++
                }
                if (endLine == lineIdx) {
                    if (getCursorY() > marginTop + 1f) {
                        newPage()
                        continue
                    } else {
                        endLine = lineIdx + 1
                    }
                }
                val sliceH = (layout.getLineBottom(endLine - 1) - startLineTop).toFloat()
                val c = getCanvas()
                c.save()
                c.translate(marginX, getCursorY())
                c.clipRect(0f, 0f, contentW, sliceH + 2f)
                c.translate(0f, -startLineTop.toFloat())
                layout.draw(c)
                c.restore()

                setCursorY(getCursorY() + sliceH)
                markContent()
                lineIdx = endLine
                if (lineIdx < layout.lineCount) {
                    newPage()
                }
            }

            bitmapsToRecycle.forEach { it.recycle() }
        }

        val hasNonEmptyText = para.elements.any { it is InlineElement.TextRun && it.text.isNotBlank() }

        for (el in para.elements) {
            when (el) {
                is InlineElement.PageBreak -> {
                    flushInline()
                    newPage()
                }

                is InlineElement.ImageRun -> {
                    val isInlineIcon = hasNonEmptyText &&
                        ((el.heightPt != null && el.heightPt <= 30f) && (el.widthPt == null || el.widthPt <= 60f))
                    if (isInlineIcon) {
                        pendingInline.add(el)
                    } else {
                        flushInline()
                        renderBlockImage(
                            img = el,
                            alignment = para.alignment,
                            marginX = marginX,
                            contentW = contentW,
                            marginTop = marginTop,
                            maxY = maxY,
                            getCanvas = getCanvas,
                            getCursorY = getCursorY,
                            setCursorY = setCursorY,
                            markContent = markContent,
                            newPage = newPage
                        )
                    }
                }

                is InlineElement.TextRun -> pendingInline.add(el)
            }
        }
        flushInline()

        val nextY = getCursorY() + para.spaceAfterPt.coerceIn(2f, 16f)
        setCursorY(nextY)
        return getCursorY()
    }

    private fun renderBlockImage(
        img: InlineElement.ImageRun,
        alignment: Layout.Alignment,
        marginX: Float,
        contentW: Float,
        marginTop: Float,
        maxY: Float,
        getCanvas: () -> Canvas,
        getCursorY: () -> Float,
        setCursorY: (Float) -> Unit,
        markContent: () -> Unit,
        newPage: () -> Unit
    ) {
        val bmp = decodeBitmapSafe(img.bytes, maxDim = 2200) ?: return
        try {
            val aspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
            val fullPageAvailH = (maxY - marginTop).coerceAtLeast(60f)

            var drawW = img.widthPt ?: (bmp.width * 72f / 150f)
            var drawH = img.heightPt ?: (drawW / aspect.coerceAtLeast(0.05f))

            // Fit within content width
            if (drawW > contentW) {
                val s = contentW / drawW
                drawW *= s
                drawH *= s
            }
            // Fit within single page height
            if (drawH > fullPageAvailH) {
                val s = fullPageAvailH / drawH
                drawW *= s
                drawH *= s
            }

            // If it doesn't fit in remaining space on current page, move to next page
            val remainingH = maxY - getCursorY()
            if (drawH > remainingH && getCursorY() > marginTop + 2f) {
                newPage()
            }

            val left = when (alignment) {
                Layout.Alignment.ALIGN_CENTER -> marginX + (contentW - drawW) / 2f
                Layout.Alignment.ALIGN_OPPOSITE -> marginX + (contentW - drawW)
                else -> marginX + (contentW - drawW) / 2f // center large illustrations nicely
            }
            val top = getCursorY()
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            getCanvas().drawBitmap(bmp, null, RectF(left, top, left + drawW, top + drawH), paint)
            setCursorY(top + drawH + 6f)
            markContent()
        } finally {
            bmp.recycle()
        }
    }

    private fun renderTable(
        table: DocxBlock.Table,
        marginX: Float,
        contentW: Float,
        maxY: Float,
        getCanvas: () -> Canvas,
        getCursorY: () -> Float,
        setCursorY: (Float) -> Unit,
        markContent: () -> Unit,
        ensureSpace: (Float) -> Unit
    ) {
        if (table.rows.isEmpty()) return
        val maxCols = table.rows.maxOfOrNull { row -> row.sumOf { it.gridSpan.coerceAtLeast(1) } }?.coerceAtLeast(1) ?: 1
        val colUnitW = contentW / maxCols
        val cellPad = 6f

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#94A3B8")
            strokeWidth = 0.6f
        }
        val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 9.5f
            typeface = Typeface.SANS_SERIF
        }

        for (row in table.rows) {
            // Measure row height first (text + images in each cell)
            data class PreparedCell(
                val leftX: Float,
                val cellW: Float,
                val layouts: List<StaticLayout>,
                val images: List<Pair<Bitmap, Pair<Float, Float>>>,
                val measuredHeight: Float
            )

            val prepared = mutableListOf<PreparedCell>()
            var colOffset = 0
            for (cell in row) {
                val span = cell.gridSpan.coerceAtLeast(1)
                val leftX = marginX + colOffset * colUnitW
                val cellW = (span * colUnitW).coerceAtMost(marginX + contentW - leftX)
                val innerW = (cellW - cellPad * 2).toInt().coerceAtLeast(24)

                val layouts = mutableListOf<StaticLayout>()
                val images = mutableListOf<Pair<Bitmap, Pair<Float, Float>>>()
                var cellH = cellPad

                for (p in cell.paragraphs) {
                    val ssb = SpannableStringBuilder()
                    for (el in p.elements) {
                        when (el) {
                            is InlineElement.TextRun -> {
                                val st = ssb.length
                                ssb.append(el.text)
                                if (ssb.length > st) {
                                    ssb.setSpan(AbsoluteSizeSpan(el.fontSizePt.toInt().coerceIn(7, 22), false), st, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                    if (el.bold) ssb.setSpan(StyleSpan(Typeface.BOLD), st, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                            }
                            is InlineElement.ImageRun -> {
                                val bmp = decodeBitmapSafe(el.bytes, maxDim = 900)
                                if (bmp != null) {
                                    val aspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
                                    var iw = (el.widthPt ?: (innerW * 0.75f)).coerceAtMost(innerW.toFloat())
                                    var ih = (el.heightPt ?: (iw / aspect)).coerceAtMost(160f)
                                    if (ih > 160f) {
                                        ih = 160f
                                        iw = (ih * aspect).coerceAtMost(innerW.toFloat())
                                    }
                                    images.add(bmp to (iw to ih))
                                    cellH += ih + 4f
                                }
                            }
                            is InlineElement.PageBreak -> Unit
                        }
                    }
                    if (ssb.isNotEmpty()) {
                        val l = StaticLayout.Builder
                            .obtain(ssb, 0, ssb.length, basePaint, innerW)
                            .setAlignment(p.alignment)
                            .setLineSpacing(2f, 1.12f)
                            .setIncludePad(false)
                            .build()
                        layouts.add(l)
                        cellH += l.height + 3f
                    }
                }
                cellH += cellPad
                prepared.add(PreparedCell(leftX, cellW, layouts, images, cellH.coerceAtLeast(22f)))
                colOffset += span
            }

            val rowHeight = (prepared.maxOfOrNull { it.measuredHeight } ?: 22f).coerceAtMost(maxY - 60f)
            ensureSpace(rowHeight + 2f)

            val rowTop = getCursorY()
            val c = getCanvas()
            val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

            for (pc in prepared) {
                c.drawRect(pc.leftX, rowTop, pc.leftX + pc.cellW, rowTop + rowHeight, borderPaint)
                var cy = rowTop + cellPad
                for (l in pc.layouts) {
                    c.save()
                    c.translate(pc.leftX + cellPad, cy)
                    c.clipRect(0f, 0f, pc.cellW - cellPad * 2, (rowTop + rowHeight - cy).coerceAtLeast(0f))
                    l.draw(c)
                    c.restore()
                    cy += l.height + 3f
                }
                for ((bmp, dims) in pc.images) {
                    val (iw, ih) = dims
                    if (cy + ih <= rowTop + rowHeight + 2f) {
                        val ix = pc.leftX + (pc.cellW - iw) / 2f
                        c.drawBitmap(bmp, null, RectF(ix, cy, ix + iw, cy + ih), imgPaint)
                        cy += ih + 4f
                    }
                    bmp.recycle()
                }
            }

            setCursorY(rowTop + rowHeight)
            markContent()
        }
        setCursorY(getCursorY() + 8f)
    }

    // ==================== OOXML DOM Parsing Helpers ====================

    private fun readZipEntries(input: InputStream): Map<String, ByteArray> {
        val map = linkedMapOf<String, ByteArray>()
        ZipInputStream(input).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val normalizedName = entry.name.replace('\\', '/').trimStart('/')
                    map[normalizedName] = zis.readBytes()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return map
    }

    private fun parseRelationships(relsBytes: ByteArray?): Map<String, String> {
        if (relsBytes == null) return emptyMap()
        val result = mutableMapOf<String, String>()
        runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(relsBytes))
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                if (localNameOf(el) == "Relationship") {
                    val id = el.getAttribute("Id")
                    val target = el.getAttribute("Target")
                    if (id.isNotBlank() && target.isNotBlank()) {
                        val resolved = resolveWordTargetPath(target)
                        result[id] = resolved
                    }
                }
            }
        }
        return result
    }

    private fun resolveWordTargetPath(target: String): String {
        val clean = target.replace('\\', '/')
        return when {
            clean.startsWith("/") -> clean.trimStart('/')
            clean.startsWith("../") -> clean.removePrefix("../")
            clean.startsWith("word/") -> clean
            else -> "word/$clean"
        }
    }

    private fun collectContainerBlocks(
        container: Node,
        rels: Map<String, String>,
        entries: Map<String, ByteArray>,
        out: MutableList<DocxBlock>
    ) {
        val children = container.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (localNameOf(child)) {
                "p" -> {
                    val extraBlocks = mutableListOf<DocxBlock>()
                    val para = parseParagraph(child, rels, entries, extraBlocks)
                    out.add(para)
                    out.addAll(extraBlocks)
                }
                "tbl" -> {
                    val tbl = parseTable(child, rels, entries)
                    if (tbl.rows.isNotEmpty()) out.add(tbl)
                }
                "sdt" -> {
                    val sdtContent = findDirectChild(child, "sdtContent")
                    if (sdtContent != null) collectContainerBlocks(sdtContent, rels, entries, out)
                }
                "customXml", "ins", "smartTag" -> {
                    collectContainerBlocks(child, rels, entries, out)
                }
            }
        }
    }

    private fun parseParagraph(
        pEl: Element,
        rels: Map<String, String>,
        entries: Map<String, ByteArray>,
        extraBlocks: MutableList<DocxBlock>
    ): DocxBlock.Paragraph {
        var alignment = Layout.Alignment.ALIGN_NORMAL
        var spaceBefore = 0f
        var spaceAfter = 5f
        var pageBreakBefore = false
        var headingScale = 0f
        var headingBold = false

        val pPr = findDirectChild(pEl, "pPr")
        if (pPr != null) {
            findDirectChild(pPr, "jc")?.let { jc ->
                val v = attrValue(jc, "val").lowercase()
                alignment = when (v) {
                    "center" -> Layout.Alignment.ALIGN_CENTER
                    "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
                    else -> Layout.Alignment.ALIGN_NORMAL
                }
            }
            findDirectChild(pPr, "pStyle")?.let { ps ->
                val style = attrValue(ps, "val").lowercase()
                when {
                    "title" in style -> { headingScale = 18f; headingBold = true; spaceAfter = 10f }
                    style == "heading1" || style == "1" || "heading 1" in style -> { headingScale = 15.5f; headingBold = true; spaceBefore = 8f; spaceAfter = 6f }
                    style == "heading2" || style == "2" || "heading 2" in style -> { headingScale = 13.5f; headingBold = true; spaceBefore = 6f; spaceAfter = 5f }
                    style == "heading3" || style == "3" || "heading 3" in style -> { headingScale = 12f; headingBold = true; spaceBefore = 4f; spaceAfter = 4f }
                }
            }
            findDirectChild(pPr, "spacing")?.let { sp ->
                attrValue(sp, "before").toFloatOrNull()?.let { spaceBefore = (it / 20f).coerceIn(0f, 36f) }
                attrValue(sp, "after").toFloatOrNull()?.let { spaceAfter = (it / 20f).coerceIn(0f, 24f) }
            }
            if (findDirectChild(pPr, "pageBreakBefore") != null) {
                pageBreakBefore = true
            }
        }

        val elements = mutableListOf<InlineElement>()
        collectInlineElements(pEl, rels, entries, headingScale, headingBold, elements, extraBlocks)

        return DocxBlock.Paragraph(
            alignment = alignment,
            spaceBeforePt = spaceBefore,
            spaceAfterPt = spaceAfter,
            pageBreakBefore = pageBreakBefore,
            elements = elements
        )
    }

    private fun collectInlineElements(
        parent: Node,
        rels: Map<String, String>,
        entries: Map<String, ByteArray>,
        defaultSize: Float,
        defaultBold: Boolean,
        out: MutableList<InlineElement>,
        extraBlocks: MutableList<DocxBlock>
    ) {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (localNameOf(child)) {
                "r" -> parseRun(child, rels, entries, defaultSize, defaultBold, out, extraBlocks)
                "hyperlink", "ins", "smartTag", "fldSimple" -> {
                    collectInlineElements(child, rels, entries, defaultSize, defaultBold, out, extraBlocks)
                }
                "sdt" -> {
                    findDirectChild(child, "sdtContent")?.let {
                        collectInlineElements(it, rels, entries, defaultSize, defaultBold, out, extraBlocks)
                    }
                }
                "AlternateContent" -> {
                    val choice = findDirectChild(child, "Choice")
                    val fallback = findDirectChild(child, "Fallback")
                    val beforeSize = out.size + extraBlocks.size
                    if (choice != null) {
                        collectInlineElements(choice, rels, entries, defaultSize, defaultBold, out, extraBlocks)
                    }
                    if (out.size + extraBlocks.size == beforeSize && fallback != null) {
                        collectInlineElements(fallback, rels, entries, defaultSize, defaultBold, out, extraBlocks)
                    }
                }
            }
        }
    }

    private fun parseRun(
        rEl: Element,
        rels: Map<String, String>,
        entries: Map<String, ByteArray>,
        defaultSize: Float,
        defaultBold: Boolean,
        out: MutableList<InlineElement>,
        extraBlocks: MutableList<DocxBlock>
    ) {
        var fontSize = if (defaultSize > 0f) defaultSize else 10.5f
        var bold = defaultBold
        var italic = false
        var underline = false
        var color = Color.BLACK

        val rPr = findDirectChild(rEl, "rPr")
        if (rPr != null) {
            findDirectChild(rPr, "b")?.let { b ->
                val v = attrValue(b, "val")
                bold = v != "0" && !v.equals("false", ignoreCase = true)
            }
            findDirectChild(rPr, "i")?.let { iEl ->
                val v = attrValue(iEl, "val")
                italic = v != "0" && !v.equals("false", ignoreCase = true)
            }
            findDirectChild(rPr, "u")?.let { u ->
                val v = attrValue(u, "val")
                underline = !v.equals("none", ignoreCase = true)
            }
            findDirectChild(rPr, "sz")?.let { sz ->
                attrValue(sz, "val").toFloatOrNull()?.let { halfPts ->
                    fontSize = (halfPts / 2f).coerceIn(7f, 36f)
                }
            }
            findDirectChild(rPr, "color")?.let { col ->
                val hex = attrValue(col, "val")
                if (hex.length == 6 && !hex.equals("auto", ignoreCase = true)) {
                    hex.toIntOrNull(16)?.let { rgb -> color = (0xFF shl 24) or rgb }
                }
            }
        }

        val children = rEl.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (localNameOf(child)) {
                "t" -> {
                    val txt = child.textContent.orEmpty()
                    if (txt.isNotEmpty()) {
                        out.add(InlineElement.TextRun(txt, fontSize, bold, italic, underline, color))
                    }
                }
                "tab" -> out.add(InlineElement.TextRun("    ", fontSize, bold, italic, underline, color))
                "cr" -> out.add(InlineElement.TextRun("\n", fontSize, bold, italic, underline, color))
                "br" -> {
                    val brType = attrValue(child, "type")
                    if (brType.equals("page", ignoreCase = true)) {
                        out.add(InlineElement.PageBreak)
                    } else {
                        out.add(InlineElement.TextRun("\n", fontSize, bold, italic, underline, color))
                    }
                }
                "drawing", "pict", "object" -> {
                    extractDrawingsAndTextboxes(child, rels, entries, out, extraBlocks)
                }
                "AlternateContent" -> {
                    val choice = findDirectChild(child, "Choice")
                    val fallback = findDirectChild(child, "Fallback")
                    val beforeCount = out.size + extraBlocks.size
                    if (choice != null) extractDrawingsAndTextboxes(choice, rels, entries, out, extraBlocks)
                    if (out.size + extraBlocks.size == beforeCount && fallback != null) {
                        extractDrawingsAndTextboxes(fallback, rels, entries, out, extraBlocks)
                    }
                }
            }
        }
    }

    private fun extractDrawingsAndTextboxes(
        root: Element,
        rels: Map<String, String>,
        entries: Map<String, ByteArray>,
        outInline: MutableList<InlineElement>,
        extraBlocks: MutableList<DocxBlock>
    ) {
        // Extract dimensions from <wp:extent cx="..." cy="..."/> or <a:ext cx="..." cy="..."/> (12700 EMU = 1pt)
        var widthPt: Float? = null
        var heightPt: Float? = null
        val extentEl = findFirstElementByLocalName(root, "extent")
            ?: findFirstElementByLocalName(root, "ext")
        if (extentEl != null) {
            val cx = extentEl.getAttribute("cx").toLongOrNull()
            val cy = extentEl.getAttribute("cy").toLongOrNull()
            if (cx != null && cx > 0) widthPt = cx / 12700f
            if (cy != null && cy > 0) heightPt = cy / 12700f
        }

        // Find all <a:blip> and <v:imagedata> elements
        val seenRelIds = mutableSetOf<String>()
        val allNodes = root.getElementsByTagName("*")
        for (i in 0 until allNodes.length) {
            val el = allNodes.item(i) as? Element ?: continue
            val lname = localNameOf(el)
            if (lname == "blip") {
                val rId = attrValue(el, "embed").ifEmpty { attrValue(el, "link") }
                if (rId.isNotEmpty() && seenRelIds.add(rId)) {
                    val mediaPath = rels[rId]
                    val bytes = mediaPath?.let { entries[it] }
                    if (mediaPath != null && bytes != null) {
                        outInline.add(InlineElement.ImageRun(mediaPath, bytes, widthPt, heightPt))
                    }
                }
            } else if (lname == "imagedata") {
                val rId = attrValue(el, "id").ifEmpty { attrValue(el, "relid") }
                if (rId.isNotEmpty() && seenRelIds.add(rId)) {
                    val mediaPath = rels[rId]
                    val bytes = mediaPath?.let { entries[it] }
                    if (mediaPath != null && bytes != null) {
                        outInline.add(InlineElement.ImageRun(mediaPath, bytes, widthPt, heightPt))
                    }
                }
            } else if (lname == "txbxContent") {
                // Text inside a Word shape/textbox
                collectContainerBlocks(el, rels, entries, extraBlocks)
            }
        }
    }

    private fun parseTable(
        tblEl: Element,
        rels: Map<String, String>,
        entries: Map<String, ByteArray>
    ): DocxBlock.Table {
        val rows = mutableListOf<List<TableCell>>()
        val children = tblEl.childNodes
        for (i in 0 until children.length) {
            val tr = children.item(i) as? Element ?: continue
            if (localNameOf(tr) != "tr") continue
            val cells = mutableListOf<TableCell>()
            val trChildren = tr.childNodes
            for (j in 0 until trChildren.length) {
                val tc = trChildren.item(j) as? Element ?: continue
                if (localNameOf(tc) != "tc") continue

                val gridSpan = findDirectChild(tc, "tcPr")
                    ?.let { findDirectChild(it, "gridSpan") }
                    ?.let { attrValue(it, "val").toIntOrNull() }
                    ?: 1

                val cellBlocks = mutableListOf<DocxBlock>()
                collectContainerBlocks(tc, rels, entries, cellBlocks)
                val paras = cellBlocks.filterIsInstance<DocxBlock.Paragraph>()
                cells.add(TableCell(paras, gridSpan))
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return DocxBlock.Table(rows)
    }

    private fun localNameOf(el: Element): String {
        return el.localName ?: el.nodeName.substringAfter(':')
    }

    private fun findDirectChild(parent: Node, targetLocalName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            if (localNameOf(el) == targetLocalName) return el
        }
        return null
    }

    private fun findFirstElementByLocalName(root: Element, targetLocalName: String): Element? {
        if (localNameOf(root) == targetLocalName) return root
        val nodes = root.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (localNameOf(el) == targetLocalName) return el
        }
        return null
    }

    private fun attrValue(el: Element, localAttrName: String): String {
        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            val lname = attr.localName ?: attr.nodeName.substringAfter(':')
            if (lname == localAttrName) return attr.nodeValue.orEmpty()
        }
        return ""
    }

    private fun countTextChars(blocks: List<DocxBlock>): Int {
        var total = 0
        for (b in blocks) {
            when (b) {
                is DocxBlock.Paragraph -> {
                    for (e in b.elements) {
                        if (e is InlineElement.TextRun) total += e.text.trim().length
                    }
                }
                is DocxBlock.Table -> {
                    for (row in b.rows) {
                        for (cell in row) {
                            total += countTextChars(cell.paragraphs)
                        }
                    }
                }
                is DocxBlock.PageBreak -> Unit
            }
        }
        return total
    }

    private fun countImages(blocks: List<DocxBlock>): Int {
        var total = 0
        for (b in blocks) {
            when (b) {
                is DocxBlock.Paragraph -> total += b.elements.count { it is InlineElement.ImageRun }
                is DocxBlock.Table -> {
                    for (row in b.rows) {
                        for (cell in row) {
                            total += countImages(cell.paragraphs)
                        }
                    }
                }
                is DocxBlock.PageBreak -> Unit
            }
        }
        return total
    }

    private fun decodeBitmapSafe(bytes: ByteArray, maxDim: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }

    private fun naturalSortKey(path: String): String {
        return Regex("\\d+").replace(path.lowercase()) { it.value.padStart(6, '0') }
    }
}
