package com.smartprint.app

import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.smartprint.app.ui.SmartPrintRootScreen
import com.smartprint.app.ui.SmartPrintViewModel
import com.smartprint.app.ui.theme.SmartPrintTheme
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: SmartPrintViewModel by viewModels()
    private var pendingCameraFile: File? = null

    private val openDocOrImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.loadUris(listOf(uri))
        }
    }

    private val openImagesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.loadUris(uris)
        }
    }

    private val openImageForOcrLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.runOcrOnPickedImage(uri)
        }
    }

    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success: Boolean ->
        val file = pendingCameraFile
        pendingCameraFile = null
        if (success && file != null) {
            viewModel.onCameraPageCaptured(file)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            SmartPrintTheme {
                SmartPrintRootScreen(
                    viewModel = viewModel,
                    onPickDocumentOrImage = {
                        openDocOrImageLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "image/*",
                                "text/plain",
                                "text/markdown",
                                "text/*"
                            )
                        )
                    },
                    onPickImages = {
                        openImagesLauncher.launch(arrayOf("image/*"))
                    },
                    onPickImageForOcr = {
                        openImageForOcrLauncher.launch(arrayOf("image/*"))
                    },
                    onLaunchCameraScan = {
                        val (file, uri) = viewModel.createCameraCaptureTarget()
                        pendingCameraFile = file
                        takePictureLauncher.launch(uri)
                    },
                    onShareFile = { uri, mime ->
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = mime
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(shareIntent, "分享扫描文档"))
                    },
                    onOpenSystemPrintSettings = {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
                        }
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                viewModel.refreshPrinters()
            }

            Intent.ACTION_VIEW -> {
                intent.data?.let { viewModel.loadUris(listOf(it)) }
            }

            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    viewModel.loadUris(listOf(uri))
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    viewModel.loadUris(uris)
                }
            }
        }
    }
}
