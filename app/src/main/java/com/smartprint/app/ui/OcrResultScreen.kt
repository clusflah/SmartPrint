package com.smartprint.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.TextSnippet
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.smartprint.app.ui.theme.BrandIndigo

/**
 * Offline Chinese + English OCR Result Editor & Multi-Format Exporter:
 * - Edit & Copy text
 * - Export .docx (Word)
 * - Export .txt
 * - Export Dual-Layer Searchable PDF (original scan image + invisible selectable OCR text layer)
 * - Re-typeset & Print clean A4 document
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OcrResultScreen(
    uiState: PrintUiState,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onTextChange: (String) -> Unit,
    onCopied: () -> Unit,
    onExportDocx: () -> Unit,
    onExportTxt: () -> Unit,
    onExportSearchablePdf: () -> Unit,
    onPrintCleanA4: () -> Unit
) {
    val en = uiState.isEnglish
    val clipboard = LocalClipboardManager.current

    BackHandler(enabled = !uiState.isExportingScan) {
        onBack()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    Column {
                        Text(
                            text = if (en) "Offline OCR Result" else "离线 OCR 文字识别",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (en) {
                                "${uiState.ocrEditableText.length} chars · Editable"
                            } else {
                                "共识别 ${uiState.ocrEditableText.length} 字 · 可直接校对编辑"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(uiState.ocrEditableText))
                            onCopied()
                        }
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 4.dp, shadowElevation = 8.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (uiState.isExportingScan) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    // Export Row: Word (.docx) | TXT | Dual-layer Searchable PDF
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val compactPad = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        OutlinedButton(
                            onClick = onExportDocx,
                            enabled = !uiState.isExportingScan && uiState.ocrEditableText.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = compactPad
                        ) {
                            Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Word", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onExportTxt,
                            enabled = !uiState.isExportingScan && uiState.ocrEditableText.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = compactPad
                        ) {
                            Icon(Icons.Default.TextSnippet, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("TXT", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onExportSearchablePdf,
                            enabled = !uiState.isExportingScan && uiState.scannedPages.isNotEmpty(),
                            modifier = Modifier.weight(1.25f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = compactPad
                        ) {
                            Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (en) "Search PDF" else "双层PDF", maxLines = 1)
                        }
                    }

                    // Primary CTA: Copy or Re-typeset & Print clean A4
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(uiState.ocrEditableText))
                                onCopied()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (en) "Copy All" else "复制全文")
                        }
                        Button(
                            onClick = onPrintCleanA4,
                            enabled = !uiState.isExportingScan && uiState.ocrEditableText.isNotBlank(),
                            modifier = Modifier
                                .weight(1.2f)
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = BrandIndigo)
                        ) {
                            Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (en) "Typeset & Print" else "排版并直接打印", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            OutlinedTextField(
                value = uiState.ocrEditableText,
                onValueChange = onTextChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                shape = RoundedCornerShape(16.dp),
                placeholder = {
                    Text(if (en) "Recognized text will appear here..." else "识别出的文字将显示在此处，可直接编辑校对...")
                }
            )
        }
    }
}
