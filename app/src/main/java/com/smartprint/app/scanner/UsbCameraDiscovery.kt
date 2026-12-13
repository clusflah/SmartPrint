package com.smartprint.app.scanner

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DiscoveredDocCamera(
    val deviceId: Int,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
    val supportedResolutions: List<UvcDescriptorParser.UvcFrameOption> = emptyList()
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

    private val _cameras = MutableStateFlow<List<DiscoveredDocCamera>>(emptyList())
    val cameras: StateFlow<List<DiscoveredDocCamera>> = _cameras.asStateFlow()

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_UVC_PERMISSION,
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
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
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

    fun requestPermission(deviceId: Int) {
        val dev = findDevice(deviceId) ?: return
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_UVC_PERMISSION).setPackage(appContext.packageName)
        val pi = PendingIntent.getBroadcast(appContext, deviceId + 9000, intent, flags)
        usbManager.requestPermission(dev, pi)
    }

    fun refresh() {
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

    private fun isUvcCamera(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                return true
            }
        }
        return false
    }

    companion object {
        const val ACTION_UVC_PERMISSION = "com.smartprint.app.UVC_CAMERA_PERMISSION"
    }
}
