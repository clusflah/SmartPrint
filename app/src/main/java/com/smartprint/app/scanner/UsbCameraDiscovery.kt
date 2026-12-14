package com.smartprint.app.scanner

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DiscoveredDocCamera(
    val deviceId: Int,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
    val supportedResolutions: List<UvcDescriptorParser.UvcFrameOption> = emptyList()
)

enum class UvcAuthRequestResult {
    DEVICE_NOT_FOUND,
    MISSING_CAMERA_PERMISSION,
    ALREADY_GRANTED,
    DIALOG_REQUESTED,
    FAILED
}

data class UvcPermissionResultEvent(
    val deviceId: Int?,
    val deviceName: String?,
    val granted: Boolean,
    val errorMessage: String? = null
)

/**
 * Discovers USB UVC Document Cameras (高拍仪 / USB Video Class 0x0E) connected via OTG
 * and handles runtime USB permission requests.
 */
class UsbCameraDiscovery(
    context: Context,
    private val uvcEngine: UvcCameraEngine
) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _cameras = MutableStateFlow<List<DiscoveredDocCamera>>(emptyList())
    val cameras: StateFlow<List<DiscoveredDocCamera>> = _cameras.asStateFlow()

    private val _permissionEvents = MutableSharedFlow<UvcPermissionResultEvent>(extraBufferCapacity = 8)
    val permissionEvents: SharedFlow<UvcPermissionResultEvent> = _permissionEvents.asSharedFlow()

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_UVC_PERMISSION -> {
                    val dev = extractUsbDevice(intent)
                    val extraGranted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val actualGranted = if (dev != null) {
                        extraGranted && usbManager.hasPermission(dev)
                    } else {
                        extraGranted
                    }
                    Log.i(
                        TAG,
                        "ACTION_UVC_PERMISSION received: dev=${dev?.deviceId}, extraGranted=$extraGranted, actualGranted=$actualGranted"
                    )
                    _permissionEvents.tryEmit(
                        UvcPermissionResultEvent(
                            deviceId = dev?.deviceId,
                            deviceName = dev?.productName ?: dev?.manufacturerName,
                            granted = actualGranted,
                            errorMessage = if (!actualGranted) {
                                if (!hasCameraPermission()) "未授予相机权限，系统拦截了 USB 高拍仪授权"
                                else "用户取消或系统拒绝了 USB 高拍仪访问权限"
                            } else null
                        )
                    )
                    refresh()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> refresh()
            }
        }
    }

    fun startListening() {
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_UVC_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // System process (system_server) delivers PendingIntent callbacks & USB attach/detach broadcasts
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
            registered = true
        }
        refresh()
    }

    fun stopListening() {
        if (registered) {
            runCatching { appContext.unregisterReceiver(receiver) }
            registered = false
        }
    }

    fun findDevice(deviceId: Int): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.deviceId == deviceId }
    }

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun requestPermission(deviceId: Int): UvcAuthRequestResult {
        val dev = findDevice(deviceId) ?: return UvcAuthRequestResult.DEVICE_NOT_FOUND
        if (usbManager.hasPermission(dev)) {
            refresh()
            return UvcAuthRequestResult.ALREADY_GRANTED
        }
        if (!hasCameraPermission()) {
            Log.w(TAG, "Cannot request USB UVC permission without Manifest.permission.CAMERA")
            return UvcAuthRequestResult.MISSING_CAMERA_PERMISSION
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_UVC_PERMISSION).setPackage(appContext.packageName)
        val pi = PendingIntent.getBroadcast(appContext, deviceId + 9000, intent, flags)
        return try {
            usbManager.requestPermission(dev, pi)
            UvcAuthRequestResult.DIALOG_REQUESTED
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException requesting USB UVC permission", e)
            _permissionEvents.tryEmit(
                UvcPermissionResultEvent(
                    deviceId = dev.deviceId,
                    deviceName = dev.productName ?: dev.manufacturerName,
                    granted = false,
                    errorMessage = "系统安全策略拦截了 USB 高拍仪权限请求：${e.message}"
                )
            )
            UvcAuthRequestResult.FAILED
        } catch (e: Exception) {
            Log.e(TAG, "Failed requesting USB UVC permission", e)
            UvcAuthRequestResult.FAILED
        }
    }

    fun refresh() {
        scope.launch {
            val uvcDevices = usbManager.deviceList.values.filter { isUvcCamera(it) }
            _cameras.value = uvcDevices.map { dev ->
                val hasPerm = usbManager.hasPermission(dev)
                val resolutions = if (hasPerm) {
                    uvcEngine.inspectConfig(dev)?.mjpegFrames.orEmpty()
                } else emptyList()

                val mfg = dev.manufacturerName.orEmpty().trim()
                val prod = dev.productName.orEmpty().trim()
                val displayName = when {
                    prod.isNotEmpty() && mfg.isNotEmpty() && !prod.contains(mfg, ignoreCase = true) -> "$mfg $prod"
                    prod.isNotEmpty() -> prod
                    mfg.isNotEmpty() -> "$mfg 高拍仪"
                    else -> "USB UVC 高拍仪 (VID:${dev.vendorId.toString(16)})"
                }

                DiscoveredDocCamera(
                    deviceId = dev.deviceId,
                    name = displayName,
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    hasPermission = hasPerm,
                    supportedResolutions = resolutions
                )
            }
        }
    }

    fun isUvcCamera(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                return true
            }
        }
        return false
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        private const val TAG = "UsbCameraDiscovery"
        const val ACTION_UVC_PERMISSION = "com.smartprint.app.UVC_CAMERA_PERMISSION"
    }
}
