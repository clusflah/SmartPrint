package com.smartprint.app.discovery

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.smartprint.app.driver.DriverSelectionEngine
import com.smartprint.app.model.ConnectionType
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.PrinterBrand
import com.smartprint.app.model.PrinterCapabilities
import com.smartprint.app.transport.UsbDeviceTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Discovers USB OTG connected printers (USB Class 7), manages USB runtime permission grants,
 * reads IEEE 1284 Device IDs, and probes IPP-over-USB capabilities automatically.
 */
class UsbPrinterDiscovery(
    context: Context,
    private val usbTransport: UsbDeviceTransport
) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _printers = MutableStateFlow<List<DiscoveredPrinter>>(emptyList())
    val printers: StateFlow<List<DiscoveredPrinter>> = _printers.asStateFlow()

    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    android.util.Log.i("UsbPrinterDiscovery", "ACTION_USB_PERMISSION granted=$granted")
                    refresh()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refresh()
                }
            }
        }
    }

    fun startListening() {
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true
        }
        refresh()
    }

    fun stopListening() {
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
    }

    fun findUsbDeviceById(deviceId: Int): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.deviceId == deviceId }
    }

    fun requestPermission(deviceId: Int) {
        val device = findUsbDeviceById(deviceId) ?: return
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        val pendingIntent = PendingIntent.getBroadcast(appContext, deviceId, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    fun refresh() {
        scope.launch {
            val usbDevices = usbManager.deviceList.values.filter { isPrinterDevice(it) }
            val results = usbDevices.map { device -> inspectUsbDevice(device) }
            _printers.value = results
        }
    }

    private suspend fun inspectUsbDevice(device: UsbDevice): DiscoveredPrinter {
        val hasPerm = usbManager.hasPermission(device)
        val endpoints = usbTransport.findPrinterEndpoints(device)
        val isIppUsb = endpoints?.isIppUsb == true

        val mfgName = device.manufacturerName.orEmpty()
        val prodName = device.productName.orEmpty()
        var model = prodName.ifBlank { "USB 打印机 (VID:${device.vendorId.toString(16)})" }
        var brand = PrinterBrand.detect("$mfgName $prodName", device.vendorId)
        var capabilities = PrinterCapabilities(
            supportsColor = !isLikelyMonoLaser(model),
            supportsDuplex = detectLikelyDuplex(model, null),
            duplexCapabilityKnown = false,
            supportedDpis = listOf(300, 600)
        )
        var connectionType = if (isIppUsb) ConnectionType.USB_IPP else ConnectionType.USB_RAW

        if (hasPerm) {
            val ieee = usbTransport.readIeee1284DeviceId(device)
            if (ieee != null) {
                if (!ieee.model.isNullOrBlank()) model = ieee.model
                brand = PrinterBrand.detect("${ieee.manufacturer.orEmpty()} $model", device.vendorId)
                capabilities = capabilities.copy(
                    supportsColor = !isLikelyMonoLaser(model),
                    supportsDuplex = detectLikelyDuplex(model, ieee.raw),
                    ieee1284DeviceId = ieee.raw,
                    rawCommandSets = ieee.commandSets,
                    firmwareOrMakeModel = model
                )
            }

            if (isIppUsb) {
                val ippCaps = usbTransport.queryIppUsbCapabilities(device)
                if (ippCaps.isSuccess) {
                    val live = ippCaps.getOrThrow()
                    capabilities = live.copy(
                        ieee1284DeviceId = live.ieee1284DeviceId ?: capabilities.ieee1284DeviceId,
                        rawCommandSets = (live.rawCommandSets + capabilities.rawCommandSets).distinct()
                    )
                    if (!live.firmwareOrMakeModel.isNullOrBlank()) {
                        model = live.firmwareOrMakeModel
                    }
                } else {
                    // Printer advertised protocol 4 but didn't answer IPP-over-USB cleanly: keep USB_RAW fallback ready
                    connectionType = ConnectionType.USB_RAW
                }
            }
        }

        val displayName = if (mfgName.isNotBlank() && !model.contains(mfgName, ignoreCase = true)) {
            "$mfgName $model"
        } else {
            model
        }

        return DriverSelectionEngine.enrich(
            DiscoveredPrinter(
                id = "usb_${device.vendorId}_${device.productId}_${device.deviceId}",
                name = displayName,
                brand = brand,
                model = model,
                connectionType = connectionType,
                usbDeviceId = device.deviceId,
                usbDeviceName = device.deviceName,
                usbVendorId = device.vendorId,
                usbProductId = device.productId,
                hasUsbPermission = hasPerm,
                capabilities = capabilities,
                isOnline = true
            )
        )
    }

    private fun isPrinterDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_PRINTER) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_PRINTER) {
                return true
            }
        }
        return false
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.smartprint.app.USB_PERMISSION"

        /**
         * Detects automatic duplex capability from common printer model naming conventions
         * (e.g., Brother HL-2240D, HL-2270DW, DCP-7080D, HP M404dn, M227fdw, Canon LBP223dw).
         */
        internal fun detectLikelyDuplex(model: String, ieee1284Raw: String?): Boolean {
            val combined = "$model ${ieee1284Raw.orEmpty()}"
            if (combined.contains("duplex", ignoreCase = true)) return true
            // Model token ending with D, DN, DW, DTN, DNW, FDN, FDW, CDW, SDW after digits
            val regex = Regex("""\b[A-Za-z]{0,4}\d{2,5}(?:[A-Za-z]?)(?:dn|dw|dtn|dnw|fdn|fdw|cdw|sdw|adn|adw|d)\b""", RegexOption.IGNORE_CASE)
            return regex.containsMatchIn(model)
        }

        internal fun isLikelyMonoLaser(model: String): Boolean {
            val lower = model.lowercase()
            if ("color" in lower || "colour" in lower || "cdw" in lower || "clx" in lower || "clp" in lower || "deskjet" in lower || "officejet" in lower || "pixma" in lower || "ecotank" in lower || "ink" in lower || "tank" in lower) {
                return false
            }
            return "hl-" in lower || "laserjet" in lower || "m404" in lower || "m102" in lower || "m227" in lower || "p2500" in lower || "m6500" in lower
        }
    }
}
