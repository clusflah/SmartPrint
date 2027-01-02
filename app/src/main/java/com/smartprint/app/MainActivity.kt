package com.smartprint.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.smartprint.app.ui.SmartPrintRootScreen
import com.smartprint.app.ui.SmartPrintViewModel
import com.smartprint.app.ui.theme.SmartPrintTheme
import com.smartprint.app.update.appUpdater
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: SmartPrintViewModel by viewModels()
    private var pendingCameraFile: File? = null
    private var pendingPhoneCameraScan: Boolean = false

    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        val permanentlyDenied = !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        if (pendingPhoneCameraScan) {
            pendingPhoneCameraScan = false
            if (granted) {
                launchPhoneCameraScan()
            } else {
                viewModel.onCameraPermissionResult(granted = false, permanentlyDenied = permanentlyDenied)
            }
        } else {
            viewModel.onCameraPermissionResult(granted = granted, permanentlyDenied = permanentlyDenied)
        }
    }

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

    private fun launchPhoneCameraScan() {
        val (file, uri) = viewModel.createCameraCaptureTarget()
        pendingCameraFile = file
        takePictureLauncher.launch(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.requestCameraPermissionTrigger.collect {
                    pendingPhoneCameraScan = false
                    requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }

        setContent {
            SmartPrintTheme {
                SmartPrintRootScreen(
                    viewModel = viewModel,
                    appVersion = appUpdater.currentVersion(this),
                    onPickDocumentOrImage = {
                        openDocOrImageLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/msword",
                                "application/vnd.ms-word",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/wps-office.doc",
                                "application/wps-office.docx",
                                "application/rtf",
                                "text/rtf",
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
                        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            launchPhoneCameraScan()
                        } else {
                            pendingPhoneCameraScan = true
                            requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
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
                    },
                    onOpenAppSettings = {
                        runCatching {
                            val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", packageName, null)
                            }
                            startActivity(settingsIntent)
                        }
                    },
                    onCheckUpdate = {
                        appUpdater.checkNow(this, isEnglish = viewModel.uiState.value.isEnglish)
                    }
                )
            }
        }
        // 有新版本时提示（每 20 小时最多自动检查一次）
        appUpdater.autoCheck(this, isEnglish = viewModel.uiState.value.isEnglish)
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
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
                val attachedDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                viewModel.onUsbDeviceAttached(attachedDevice)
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
