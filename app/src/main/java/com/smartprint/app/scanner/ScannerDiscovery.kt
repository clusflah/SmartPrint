package com.smartprint.app.scanner

import android.content.Context
import android.hardware.usb.UsbDevice
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.smartprint.app.model.DiscoveredScanner
import com.smartprint.app.model.PrinterBrand
import com.smartprint.app.model.ScannerConnectionType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Discovers eSCL / AirScan scanners over:
 * 1. Wi-Fi mDNS (_uscan._tcp. & _uscans._tcp.)
 * 2. Companion probe on discovered Wi-Fi printer IP hosts (/eSCL)
 * 3. IPP-over-USB multifunction devices (/eSCL over USB Bulk)
 */
class ScannerDiscovery(
    context: Context,
    private val esclClient: EsclScannerClient
) {
    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolveMutex = Mutex()

    private val _scanners = MutableStateFlow<List<DiscoveredScanner>>(emptyList())
    val scanners: StateFlow<List<DiscoveredScanner>> = _scanners.asStateFlow()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredScanner>()
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()

    fun startDiscovery() {
        stopDiscovery()
        listOf(SERVICE_USCAN, SERVICE_USCANS).forEach { type ->
            val listener = createListener(type)
            runCatching {
                nsdManager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                listeners.add(listener)
            }.onFailure {
                Log.w(TAG, "Failed to start scanner NSD for $type", it)
            }
        }
    }

    fun stopDiscovery() {
        listeners.forEach { runCatching { nsdManager.stopServiceDiscovery(it) } }
        listeners.clear()
    }

    /**
     * Probes an IP host (e.g. a discovered Wi-Fi printer) to check if it also hosts an eSCL scanner.
     */
    fun probeHostForEscl(host: String, fallbackName: String? = null) {
        if (discoveredMap.values.any { it.host == host }) return
        scope.launch {
            val candidates = listOf(
                Triple("http://$host:80/eSCL", ScannerConnectionType.WIFI_ESCL, 80),
                Triple("http://$host:8080/eSCL", ScannerConnectionType.WIFI_ESCL, 8080),
                Triple("https://$host:443/eSCL", ScannerConnectionType.WIFI_ESCLS, 443)
            )
            for ((baseUrl, connType, _) in candidates) {
                val res = esclClient.queryWifiCapabilities(baseUrl)
                if (res.isSuccess) {
                    val caps = res.getOrThrow()
                    val model = caps.makeAndModel ?: fallbackName ?: "网络扫描仪 ($host)"
                    val scanner = DiscoveredScanner(
                        id = "scan_wifi_$host",
                        name = model,
                        brand = PrinterBrand.detect(model),
                        model = model,
                        connectionType = connType,
                        baseUrl = baseUrl,
                        host = host,
                        capabilities = caps
                    )
                    discoveredMap[scanner.id] = scanner
                    publish()
                    break
                }
            }
        }
    }

    /**
     * Probes a connected USB multifunction printer for IPP-over-USB eSCL scanner capability.
     */
    fun probeUsbDeviceForEscl(device: UsbDevice, hasPermission: Boolean) {
        if (!hasPermission) return
        scope.launch {
            val res = esclClient.queryUsbCapabilities(device)
            if (res.isSuccess) {
                val caps = res.getOrThrow()
                val model = caps.makeAndModel ?: device.productName ?: "USB 多功能扫描仪"
                val scanner = DiscoveredScanner(
                    id = "scan_usb_${device.vendorId}_${device.productId}_${device.deviceId}",
                    name = model,
                    brand = PrinterBrand.detect("${device.manufacturerName.orEmpty()} $model", device.vendorId),
                    model = model,
                    connectionType = ScannerConnectionType.USB_ESCL,
                    usbDeviceId = device.deviceId,
                    hasUsbPermission = true,
                    capabilities = caps
                )
                discoveredMap[scanner.id] = scanner
                publish()
            }
        }
    }

    fun removeDisconnectedUsbScanners(activeDeviceIds: Set<Int>) {
        var changed = false
        discoveredMap.values
            .filter { it.connectionType == ScannerConnectionType.USB_ESCL && it.usbDeviceId !in activeDeviceIds }
            .forEach {
                discoveredMap.remove(it.id)
                changed = true
            }
        if (changed) publish()
    }

    private fun createListener(serviceType: String): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                scope.launch { resolveAndQuery(serviceInfo, serviceType) }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                discoveredMap.values.filter { it.name.equals(name, ignoreCase = true) }
                    .forEach { discoveredMap.remove(it.id) }
                publish()
            }
        }
    }

    private suspend fun resolveAndQuery(serviceInfo: NsdServiceInfo, serviceType: String) {
        val resolved = resolveMutex.withLock { resolveBlocking(serviceInfo) } ?: return
        @Suppress("DEPRECATION")
        val host = resolved.host?.hostAddress ?: return
        val port = resolved.port.takeIf { it > 0 } ?: if (serviceType == SERVICE_USCANS) 443 else 80
        val txt = parseTxt(resolved)
        val rs = txt["rs"]?.trim('/')?.ifEmpty { "eSCL" } ?: "eSCL"
        val scheme = if (serviceType == SERVICE_USCANS) "https" else "http"
        val baseUrl = "$scheme://$host:$port/$rs"
        val connType = if (serviceType == SERVICE_USCANS) ScannerConnectionType.WIFI_ESCLS else ScannerConnectionType.WIFI_ESCL

        val capsRes = esclClient.queryWifiCapabilities(baseUrl)
        val caps = capsRes.getOrNull() ?: return
        val model = caps.makeAndModel ?: txt["ty"] ?: resolved.serviceName
        val scanner = DiscoveredScanner(
            id = "scan_wifi_$host",
            name = resolved.serviceName.ifBlank { model },
            brand = PrinterBrand.detect(model),
            model = model,
            connectionType = connType,
            baseUrl = baseUrl,
            host = host,
            capabilities = caps
        )
        discoveredMap[scanner.id] = scanner
        publish()
    }

    @Suppress("DEPRECATION")
    private fun resolveBlocking(info: NsdServiceInfo): NsdServiceInfo? {
        val latch = CountDownLatch(1)
        var out: NsdServiceInfo? = null
        runCatching {
            nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = latch.countDown()
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    out = serviceInfo
                    latch.countDown()
                }
            })
            latch.await(4, TimeUnit.SECONDS)
        }
        return out
    }

    private fun parseTxt(info: NsdServiceInfo): Map<String, String> {
        val map = mutableMapOf<String, String>()
        runCatching {
            info.attributes?.forEach { (k, v) ->
                if (v != null) map[k] = String(v, StandardCharsets.UTF_8)
            }
        }
        return map
    }

    private fun publish() {
        _scanners.update {
            discoveredMap.values.sortedWith(
                compareBy<DiscoveredScanner> {
                    if (it.connectionType == ScannerConnectionType.USB_ESCL) 0 else 1
                }.thenBy { it.name.lowercase() }
            )
        }
    }

    companion object {
        private const val TAG = "ScannerDiscovery"
        private const val SERVICE_USCAN = "_uscan._tcp."
        private const val SERVICE_USCANS = "_uscans._tcp."
    }
}
