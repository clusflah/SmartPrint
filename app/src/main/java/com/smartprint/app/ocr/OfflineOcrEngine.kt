package com.smartprint.app.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.smartprint.app.model.ScannedPage
import com.smartprint.app.scanner.ScanDocumentExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class OcrLineBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

data class OcrPageResult(
    val pageIndex: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val fullText: String,
    val lines: List<OcrLineBox>
)

/**
 * 100% On-device Offline Chinese + English OCR powered by bundled ML Kit.
 * Requires no internet connection and no Google Play Services (GMS).
 */
class OfflineOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    suspend fun recognizeFile(imageFile: File, pageIndex: Int = 0): Result<OcrPageResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bmp = decodeForOcr(imageFile)
                    ?: throw IOException("无法解码待识别的图像文件")
                try {
                    val width = bmp.width
                    val height = bmp.height
                    val visionText = runRecognizer(InputImage.fromBitmap(bmp, 0))
                    val lines = mutableListOf<OcrLineBox>()
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val box: Rect = line.boundingBox ?: continue
                            val txt = line.text.trim()
                            if (txt.isNotEmpty()) {
                                lines.add(OcrLineBox(txt, box.left, box.top, box.right, box.bottom))
                            }
                        }
                    }
                    // Sort lines naturally top-to-bottom, left-to-right
                    val sortedLines = lines.sortedWith(compareBy<OcrLineBox> { it.top / 18 }.thenBy { it.left })
                    val combinedText = visionText.text.ifBlank {
                        sortedLines.joinToString("\n") { it.text }
                    }
                    OcrPageResult(
                        pageIndex = pageIndex,
                        imageWidth = width,
                        imageHeight = height,
                        fullText = combinedText,
                        lines = sortedLines
                    )
                } finally {
                    bmp.recycle()
                }
            }
        }

    suspend fun recognizePages(
        pages: List<ScannedPage>,
        onProgress: (Int, Int) -> Unit
    ): Result<List<OcrPageResult>> = withContext(Dispatchers.IO) {
        runCatching {
            require(pages.isNotEmpty()) { "没有可识别的页面" }
            val results = mutableListOf<OcrPageResult>()
            pages.forEachIndexed { idx, page ->
                onProgress(idx + 1, pages.size)
                val res = recognizeFile(page.displayFile, idx).getOrThrow()
                results.add(res)
            }
            results
        }
    }

    private suspend fun runRecognizer(inputImage: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            recognizer.process(inputImage)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { err ->
                    if (cont.isActive) cont.resumeWithException(err)
                }
        }

    private fun decodeForOcr(file: File): Bitmap? {
        return ScanDocumentExporter.decodeUprightScaled(file, maxDim = 2400)
    }

    fun close() {
        runCatching { recognizer.close() }
    }
}
