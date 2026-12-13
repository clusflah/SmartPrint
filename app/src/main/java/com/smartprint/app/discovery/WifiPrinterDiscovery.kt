package com.smartprint.app.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.smartprint.app.driver.DriverSelectionEngine
import com.smartprint.app.model.ConnectionType
import com.smartprint.app.model.DiscoveredPrinter
import com.smartprint.app.model.PrinterBrand
import com.smartprint.app.model.PrinterCapabilities
import com.smartprint.app.protocol.ipp.IppClient
import com.smartprint.app.transport.RawTcpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Discovers Wi-Fi / LAN printers using:
 * 1. Android NsdManager (mDNS / Bonjour): _ipp._tcp, _ipps._tcp, _pdl-datastream._tcp
 * 2. Fast bounded LAN /24 active port probe (IPP 631 / RAW 9100) for routers that block mDNS multicast
 *
 * Uses a bounded scan window (8 seconds) so the UI spinner completes cleanly instead of spinning forever.
 */
class WifiPrinterDiscovery(
    context: Context,
    private val ippClient: IppClient
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolveMutex = Mutex()

    private val _printers = MutableStateFlow<List<DiscoveredPrinter>>(emptyList())
    val printers: StateFlow<List<DiscoveredPrinter>> = _printers.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredPrinter>()
    private val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var scanWindowJob: Job? = null

    fun startDiscovery() {
        stopDiscovery()
        _isScanning.value = true

        runCatching {
            multicastLock = wifiManager?.createMulticastLock("SmartPrintMdns")?.apply {
                setReferenceCounted(true)
                acquire()
            }
        }

        val serviceTypes = listOf(
            SERVICE_IPP,
            SERVICE_IPPS,
            SERVICE_PDL_DATASTREAM
        )

        serviceTypes.forEach { serviceType ->
            val listener = createDiscoveryListener(serviceType)
            runCatching {
                nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                activeListeners.add(listener)
            }.onFailure {
                Log.w(TAG, "Failed to start NSD for $serviceType", it)
            }
        }

        // Run a bounded scan window: fast active LAN probe + auto-stop spinner after SCAN_WINDOW_MS
        scanWindowJob = scope.launch {
            val subnetJob = launch { scanLocalSubnetPrinters() }
            delay(SCAN_WINDOW_MS)
            subnetJob.cancel()
            _isScanning.value = false
            // Release multicast lock after active sweep so battery isn't drained
            runCatching {
                if (multicastLock?.isHeld == true) multicastLock?.release()
            }
            multicastLock = null
        }
    }

    fun stopDiscovery() {
        scanWindowJob?.cancel()
        scanWindowJob = null
        _isScanning.value = false
        activeListeners.forEach { listener ->
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        activeListeners.clear()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    fun addManualPrinter(printer: DiscoveredPrinter) {
        discoveredMap[printer.id] = printer
        publishPrinters()
    }

    fun removePrinter(printerId: String) {
        discoveredMap.remove(printerId)
        publishPrinters()
    }

    /**
     * Fast parallel probe on the local Wi-Fi /24 subnet for ports 631 (IPP) and 9100 (RAW)
     * in case the Wi-Fi router drops mDNS multicast packets.
     */
    private suspend fun scanLocalSubnetPrinters() = withContext(Dispatchers.IO) {
        val localIp = findWifiIpv4Address() ?: return@withContext
        val prefix = localIp.substringBeforeLast('.', "")
        if (prefix.isEmpty()) return@withContext

        val semaphore = Semaphore(28)
        val tasks = (1..254).map { lastOctet ->
            val candidateIp = "$prefix.$lastOctet"
            async {
                if (candidateIp == localIp) return@async
                // Skip if already discovered via mDNS
                if (discoveredMap.values.any { it.host == candidateIp }) return@async

                semaphore.withPermit {
                    val has631 = RawTcpTransport.probePort(candidateIp, 631, timeoutMs = 280)
                    if (has631) {
                        probeKnownHostIpp(candidateIp, 631, isManual = false)
                        return@withPermit
                    }
                    val has9100 = RawTcpTransport.probePort(candidateIp, 9100, timeoutMs = 250)
                    if (has9100 && discoveredMap.values.none { it.host == candidateIp }) {
                        val printer = DriverSelectionEngine.enrich(
                            DiscoveredPrinter(
                                id = "wifi_raw_${candidateIp}_9100",
                                name = "局域网打印机 ($candidateIp)",
                                brand = PrinterBrand.GENERIC,
                                model = "TCP/IP RAW 打印机 (Port 9100)",
                                connectionType = ConnectionType.WIFI_RAW_9100,
                                host = candidateIp,
                                port = 9100,
                                resourcePath = "",
                                capabilities = PrinterCapabilities(
                                    supportsColor = true,
                                    supportsDuplex = false,
                                    duplexCapabilityKnown = false,
                                    supportedDpis = listOf(300, 600),
                                    rawCommandSets = listOf("PCL")
                                ),
                                isOnline = true,
                                isManuallyAdded = false
                            )
                        )
                        discoveredMap[printer.id] = printer
                        publishPrinters()
                    }
                }
            }
        }
        tasks.awaitAll()
    }

    private suspend fun probeKnownHostIpp(host: String, port: Int, isManual: Boolean): DiscoveredPrinter? {
        val paths = listOf("/ipp/print", "/ipp/printer", "/ipp", "/")
        for (path in paths) {
            val httpUrl = "http://$host:$port$path"
            val ippUri = "ipp://$host:$port$path"
            val capResult = ippClient.queryCapabilities(httpUrl, ippUri)
            if (capResult.isSuccess) {
                val (caps, packet) = capResult.getOrThrow()
                val model = caps.firmwareOrMakeModel
                    ?: packet.findFirstString("printer-name")
                    ?: "网络打印机 ($host)"
                val brand = PrinterBrand.detect(model)
                val printer = DriverSelectionEngine.enrich(
                    DiscoveredPrinter(
                        id = "wifi_ipp_${host}_$port",
                        name = packet.findFirstString("printer-info")?.takeIf { it.isNotBlank() } ?: model,
                        brand = brand,
                        model = model,
                        connectionType = ConnectionType.WIFI_IPP,
                        host = host,
                        port = port,
                        resourcePath = path,
                        capabilities = caps,
                        isOnline = true,
                        isManuallyAdded = isManual
                    )
                )
                discoveredMap[printer.id] = printer
                discoveredMap.keys.filter { it == "wifi_raw_${host}_9100" }.forEach { discoveredMap.remove(it) }
                publishPrinters()
                return printer
            }
        }
        return null
    }

    private fun findWifiIpv4Address(): String? {
        val cm = connectivityManager ?: return null
        val activeNet = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(activeNet) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) {
            return null
        }
        val lp: LinkProperties = cm.getLinkProperties(activeNet) ?: return null
        return lp.linkAddresses
            .map { it.address }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }

    /**
     * Intelligently probes a user-entered IP address (e.g. "192.168.1.50" or "192.168.1.50:631")
     * across IPP, IPPS, and RAW 9100 to automatically detect protocol & capabilities.
     */
    suspend fun probeManualIp(rawInput: String): Result<DiscoveredPrinter> = withContext(Dispatchers.IO) {
        runCatching {
            val cleaned = rawInput.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .removePrefix("ipp://")
                .removePrefix("ipps://")
            val hostPart = cleaned.substringBefore('/').substringBefore(':')
            val explicitPort = cleaned.substringBefore('/').substringAfter(':', "").toIntOrNull()
            val explicitPath = if ('/' in cleaned) "/" + cleaned.substringAfter('/') else null

            require(hostPart.isNotBlank()) { "请输入有效的打印机 IP 地址或主机名" }

            val candidatePaths = listOfNotNull(
                explicitPath,
                "/ipp/print",
                "/ipp/printer",
                "/ipp",
                "/printers/default",
                "/"
            ).distinct()

            // 1. Try IPP (port 631 or user port)
            val ippPort = explicitPort ?: 631
            for (path in candidatePaths) {
                val httpUrl = "http://$hostPart:$ippPort$path"
                val ippUri = "ipp://$hostPart:$ippPort$path"
                val capResult = ippClient.queryCapabilities(httpUrl, ippUri)
                if (capResult.isSuccess) {
                    val (caps, packet) = capResult.getOrThrow()
                    val model = caps.firmwareOrMakeModel
                        ?: packet.findFirstString("printer-name")
                        ?: "网络打印机 ($hostPart)"
                    val brand = PrinterBrand.detect(model)
                    val printer = DriverSelectionEngine.enrich(
                        DiscoveredPrinter(
                            id = "wifi_ipp_${hostPart}_$ippPort",
                            name = packet.findFirstString("printer-info")?.takeIf { it.isNotBlank() } ?: model,
                            brand = brand,
                            model = model,
                            connectionType = ConnectionType.WIFI_IPP,
                            host = hostPart,
                            port = ippPort,
                            resourcePath = path,
                            capabilities = caps,
                            isOnline = true,
                            isManuallyAdded = true
                        )
                    )
                    addManualPrinter(printer)
                    return@runCatching printer
                }
            }

            // 2. Try IPPS (port 631 or 443)
            for (ippsPort in listOfNotNull(explicitPort, 631, 443).distinct()) {
                for (path in candidatePaths.take(3)) {
                    val httpUrl = "https://$hostPart:$ippsPort$path"
                    val ippUri = "ipps://$hostPart:$ippsPort$path"
                    val capResult = ippClient.queryCapabilities(httpUrl, ippUri)
                    if (capResult.isSuccess) {
                        val (caps, packet) = capResult.getOrThrow()
                        val model = caps.firmwareOrMakeModel
                            ?: packet.findFirstString("printer-name")
                            ?: "安全网络打印机 ($hostPart)"
                        val brand = PrinterBrand.detect(model)
                        val printer = DriverSelectionEngine.enrich(
                            DiscoveredPrinter(
                                id = "wifi_ipps_${hostPart}_$ippsPort",
                                name = packet.findFirstString("printer-info")?.takeIf { it.isNotBlank() } ?: model,
                                brand = brand,
                                model = model,
                                connectionType = ConnectionType.WIFI_IPPS,
                                host = hostPart,
                                port = ippsPort,
                                resourcePath = path,
                                capabilities = caps,
                                isOnline = true,
                                isManuallyAdded = true
                            )
                        )
                        addManualPrinter(printer)
                        return@runCatching printer
                    }
                }
            }

            // 3. Fallback to RAW TCP Port 9100 (JetDirect)
            val rawPort = explicitPort ?: 9100
            if (RawTcpTransport.probePort(hostPart, rawPort)) {
                val printer = DriverSelectionEngine.enrich(
                    DiscoveredPrinter(
                        id = "wifi_raw_${hostPart}_$rawPort",
                        name = "局域网打印机 ($hostPart)",
                        brand = PrinterBrand.GENERIC,
                        model = "TCP/IP RAW 打印机 (Port $rawPort)",
                        connectionType = ConnectionType.WIFI_RAW_9100,
                        host = hostPart,
                        port = rawPort,
                        resourcePath = "",
                        capabilities = PrinterCapabilities(
                            supportsColor = true,
                            supportsDuplex = false,
                            duplexCapabilityKnown = false,
                            supportedDpis = listOf(300, 600),
                            rawCommandSets = listOf("PCL")
                        ),
                        isOnline = true,
                        isManuallyAdded = true
                    )
                )
                addManualPrinter(printer)
                return@runCatching printer
            }

            throw IllegalStateException("未在 $hostPart 探测到 IPP (631) 或 RAW (9100) 打印服务，请确认打印机与手机在同一 Wi-Fi 下且已开机")
        }
    }

    private fun createDiscoveryListener(serviceType: String): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                scope.launch {
                    resolveAndInspect(serviceInfo, serviceType)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                val toRemove = discoveredMap.values.filter {
                    !it.isManuallyAdded && it.name.equals(name, ignoreCase = true)
                }
                toRemove.forEach { discoveredMap.remove(it.id) }
                publishPrinters()
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Start discovery failed ($serviceType): $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
    }

    private suspend fun resolveAndInspect(serviceInfo: NsdServiceInfo, serviceType: String) {
        val resolved = resolveMutex.withLock {
            resolveServiceBlocking(serviceInfo)
        } ?: return

        @Suppress("DEPRECATION")
        val hostAddress = resolved.host?.hostAddress ?: return
        val port = resolved.port.takeIf { it > 0 } ?: when (serviceType) {
            SERVICE_PDL_DATASTREAM -> 9100
            else -> 631
        }

        val txt = parseTxtAttributes(resolved)
        val rp = txt["rp"]?.let { if (it.startsWith("/")) it else "/$it" } ?: "/ipp/print"
        val pdlFormats = txt["pdl"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val tyModel = txt["ty"] ?: txt["product"]?.trim('(', ')') ?: resolved.serviceName
        val mfgHint = listOfNotNull(txt["usb_MFG"], txt["ty"], resolved.serviceName).joinToString(" ")
        val brand = PrinterBrand.detect(mfgHint)

        val connType = when (serviceType) {
            SERVICE_IPPS -> ConnectionType.WIFI_IPPS
            SERVICE_PDL_DATASTREAM -> ConnectionType.WIFI_RAW_9100
            else -> ConnectionType.WIFI_IPP
        }

        val printerId = "wifi_${hostAddress}_${connType.name}"
        if (connType == ConnectionType.WIFI_RAW_9100 &&
            discoveredMap.values.any { it.host == hostAddress && it.connectionType != ConnectionType.WIFI_RAW_9100 }
        ) {
            return
        }

        val duplexTxt = txt["Duplex"]
        val initialCaps = PrinterCapabilities(
            supportedFormats = pdlFormats,
            supportsColor = txt["Color"]?.equals("T", ignoreCase = true) ?: true,
            supportsDuplex = duplexTxt?.equals("T", ignoreCase = true) ?: false,
            duplexCapabilityKnown = duplexTxt != null,
            supportedDpis = listOf(300, 600),
            location = txt["note"],
            firmwareOrMakeModel = tyModel
        )

        var printer = DriverSelectionEngine.enrich(
            DiscoveredPrinter(
                id = printerId,
                name = resolved.serviceName.ifBlank { tyModel },
                brand = brand,
                model = tyModel,
                connectionType = connType,
                host = hostAddress,
                port = port,
                resourcePath = rp,
                capabilities = initialCaps,
                isOnline = true
            )
        )

        discoveredMap[printer.id] = printer
        publishPrinters()

        if (connType == ConnectionType.WIFI_IPP || connType == ConnectionType.WIFI_IPPS) {
            val result = ippClient.queryCapabilities(printer.httpEndpointUrl, printer.ippUri)
            if (result.isSuccess) {
                val (liveCaps, _) = result.getOrThrow()
                val mergedFormats = (liveCaps.supportedFormats + pdlFormats).distinct()
                val mergedCaps = liveCaps.copy(
                    supportedFormats = mergedFormats,
                    firmwareOrMakeModel = liveCaps.firmwareOrMakeModel ?: tyModel
                )
                val updatedModel = mergedCaps.firmwareOrMakeModel ?: printer.model
                printer = DriverSelectionEngine.enrich(
                    printer.copy(
                        model = updatedModel,
                        brand = PrinterBrand.detect("$updatedModel ${mergedCaps.ieee1284DeviceId.orEmpty()}"),
                        capabilities = mergedCaps,
                        lastSeenMs = System.currentTimeMillis()
                    )
                )
                discoveredMap[printer.id] = printer
                discoveredMap.keys.filter { it == "wifi_${hostAddress}_${ConnectionType.WIFI_RAW_9100.name}" }
                    .forEach { discoveredMap.remove(it) }
                publishPrinters()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceBlocking(serviceInfo: NsdServiceInfo): NsdServiceInfo? {
        val latch = CountDownLatch(1)
        var result: NsdServiceInfo? = null
        try {
            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    latch.countDown()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    result = info
                    latch.countDown()
                }
            })
            latch.await(4, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "resolveService failed", e)
        }
        return result
    }

    private fun parseTxtAttributes(info: NsdServiceInfo): Map<String, String> {
        val out = mutableMapOf<String, String>()
        runCatching {
            info.attributes?.forEach { (k, v) ->
                if (v != null) {
                    out[k] = String(v, StandardCharsets.UTF_8)
                }
            }
        }
        return out
    }

    private fun publishPrinters() {
        _printers.update {
            discoveredMap.values.sortedWith(
                compareBy<DiscoveredPrinter> {
                    when (it.connectionType) {
                        ConnectionType.WIFI_IPP -> 0
                        ConnectionType.WIFI_IPPS -> 1
                        ConnectionType.WIFI_RAW_9100 -> 2
                        else -> 3
                    }
                }.thenBy { it.name.lowercase() }
            )
        }
    }

    companion object {
        private const val TAG = "WifiPrinterDiscovery"
        private const val SCAN_WINDOW_MS = 8_000L
        private const val SERVICE_IPP = "_ipp._tcp."
        private const val SERVICE_IPPS = "_ipps._tcp."
        private const val SERVICE_PDL_DATASTREAM = "_pdl-datastream._tcp."
    }
}
