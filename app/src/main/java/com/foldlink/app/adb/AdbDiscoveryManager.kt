package com.foldlink.app.adb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class DiscoveredUsbDevice(
    val device: UsbDevice,
    val displayName: String,
    val manufacturer: String,
    val hasPermission: Boolean,
    val isSamsung: Boolean
)

data class DiscoveredWifiDevice(
    val serviceName: String,
    val host: String,
    val port: Int,
    val isPairingService: Boolean
)

data class SavedWifiEndpoint(
    val name: String,
    val host: String,
    val port: Int,
    val isFold8: Boolean = false,
    val lastConnectedMs: Long = System.currentTimeMillis()
)

/**
 * Discovers Android devices automatically via USB-C (UsbManager) and Wi-Fi mDNS:
 *  - _adb-tls-connect._tcp. (Wireless Debugging dynamic ports)
 *  - _adb-tls-pairing._tcp. (6-digit pairing ports)
 *  - _foldlink-companion._tcp. (FoldLink Companion app on the phone)
 *
 * Uses modern NsdManager.registerServiceInfoCallback on Android 14+ (API 34+) to avoid
 * deprecated resolveService races on Android 17 / Googlebook OS (fixes F5).
 */
class AdbDiscoveryManager(private val context: Context) {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val prefs = context.getSharedPreferences("foldlink_saved_devices", Context.MODE_PRIVATE)
    private val nsdExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FoldLink-NsdCallback").apply { isDaemon = true }
    }

    private val _usbDevices = MutableStateFlow<List<DiscoveredUsbDevice>>(emptyList())
    val usbDevices: StateFlow<List<DiscoveredUsbDevice>> = _usbDevices.asStateFlow()

    private val _wifiConnectDevices = MutableStateFlow<List<DiscoveredWifiDevice>>(emptyList())
    val wifiConnectDevices: StateFlow<List<DiscoveredWifiDevice>> = _wifiConnectDevices.asStateFlow()

    private val _wifiPairingDevices = MutableStateFlow<List<DiscoveredWifiDevice>>(emptyList())
    val wifiPairingDevices: StateFlow<List<DiscoveredWifiDevice>> = _wifiPairingDevices.asStateFlow()

    private val _companionDevices = MutableStateFlow<List<DiscoveredWifiDevice>>(emptyList())
    val companionDevices: StateFlow<List<DiscoveredWifiDevice>> = _companionDevices.asStateFlow()

    private val _savedDevices = MutableStateFlow<List<SavedWifiEndpoint>>(loadSavedDevices())
    val savedDevices: StateFlow<List<SavedWifiEndpoint>> = _savedDevices.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectListener: NsdManager.DiscoveryListener? = null
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var companionListener: NsdManager.DiscoveryListener? = null
    private val activeInfoCallbacks = ConcurrentHashMap<String, Any>()
    private var onUsbPermissionGranted: ((UsbDevice) -> Unit)? = null
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = extractUsbDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    refreshUsbDevices()
                    if (granted && device != null) {
                        onUsbPermissionGranted?.invoke(device)
                        onUsbPermissionGranted = null
                    }
                }

                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsbDevices()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    fun start() {
        registerUsbReceiver()
        refreshUsbDevices()
        startMdnsDiscovery()
    }

    fun stop() {
        stopMdnsDiscovery()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
    }

    private fun registerUsbReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    fun refreshUsbDevices() {
        val found = usbManager.deviceList.values
            .filter { UsbAdbClient.findAdbInterface(it) != null }
            .map { dev ->
                val mfg = dev.manufacturerName?.trim().orEmpty()
                val prod = dev.productName?.trim().orEmpty()
                val label = when {
                    prod.isNotEmpty() && mfg.isNotEmpty() && !prod.contains(mfg, ignoreCase = true) -> "$mfg $prod"
                    prod.isNotEmpty() -> prod
                    mfg.isNotEmpty() -> "$mfg Android (${dev.deviceId})"
                    else -> "Dispositivo Android USB (${dev.vendorId.toString(16)}:${dev.productId.toString(16)})"
                }
                DiscoveredUsbDevice(
                    device = dev,
                    displayName = label,
                    manufacturer = mfg,
                    hasPermission = usbManager.hasPermission(dev),
                    isSamsung = dev.vendorId == SAMSUNG_VENDOR_ID || mfg.contains("samsung", ignoreCase = true)
                )
            }
            .sortedByDescending { it.isSamsung }
        _usbDevices.value = found
    }

    fun requestUsbPermission(device: UsbDevice, onGranted: (UsbDevice) -> Unit) {
        if (usbManager.hasPermission(device)) {
            onGranted(device)
            return
        }
        onUsbPermissionGranted = onGranted
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
        usbManager.requestPermission(device, pi)
    }

    fun getUsbManager(): UsbManager = usbManager

    fun startMdnsDiscovery() {
        stopMdnsDiscovery()
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("FoldLinkMdns")?.apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "MulticastLock unavailable: ${e.message}")
        }

        connectListener = createNsdListener(SERVICE_ADB_TLS_CONNECT, isPairing = false, targetFlow = _wifiConnectDevices)
        pairingListener = createNsdListener(SERVICE_ADB_TLS_PAIRING, isPairing = true, targetFlow = _wifiPairingDevices)
        companionListener = createNsdListener(SERVICE_FOLDLINK_COMPANION, isPairing = false, targetFlow = _companionDevices)

        listOf(
            SERVICE_ADB_TLS_CONNECT to connectListener,
            SERVICE_ADB_TLS_PAIRING to pairingListener,
            SERVICE_FOLDLINK_COMPANION to companionListener
        ).forEach { (serviceType, listener) ->
            try {
                nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Exception) {
                DiagnosticLogBuffer.w(TAG, "mDNS start failed ($serviceType): ${e.message}")
            }
        }
    }

    fun stopMdnsDiscovery() {
        listOf(connectListener, pairingListener, companionListener).forEach { l ->
            l?.let {
                try {
                    nsdManager.stopServiceDiscovery(it)
                } catch (_: Exception) {
                }
            }
        }
        connectListener = null
        pairingListener = null
        companionListener = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activeInfoCallbacks.values.forEach { cb ->
                try {
                    nsdManager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                } catch (_: Exception) {
                }
            }
        }
        activeInfoCallbacks.clear()

        try {
            multicastLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun createNsdListener(
        typeKey: String,
        isPairing: Boolean,
        targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                DiagnosticLogBuffer.w(TAG, "mDNS start failed ($serviceType): $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveService(typeKey, serviceInfo, isPairing, targetFlow)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val cbKey = "$typeKey|${serviceInfo.serviceName}"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    (activeInfoCallbacks.remove(cbKey) as? NsdManager.ServiceInfoCallback)?.let { cb ->
                        try {
                            nsdManager.unregisterServiceInfoCallback(cb)
                        } catch (_: Exception) {
                        }
                    }
                }
                targetFlow.value = targetFlow.value.filterNot { it.serviceName == serviceInfo.serviceName }
            }
        }
    }

    private fun resolveService(
        typeKey: String,
        serviceInfo: NsdServiceInfo,
        isPairing: Boolean,
        targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cbKey = "$typeKey|${serviceInfo.serviceName}"
            if (activeInfoCallbacks.containsKey(cbKey)) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    activeInfoCallbacks.remove(cbKey)
                }

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val addr = info.hostAddresses.firstOrNull { it is Inet4Address }
                        ?: info.hostAddresses.firstOrNull()
                        ?: return
                    val host = addr.hostAddress ?: return
                    val port = info.port
                    if (port <= 0) return
                    publishResolvedDevice(info.serviceName, host, port, isPairing, targetFlow)
                }

                override fun onServiceLost() {
                    activeInfoCallbacks.remove(cbKey)
                    targetFlow.value = targetFlow.value.filterNot { it.serviceName == serviceInfo.serviceName }
                }

                override fun onServiceInfoCallbackUnregistered() {
                    activeInfoCallbacks.remove(cbKey)
                }
            }
            activeInfoCallbacks[cbKey] = callback
            try {
                nsdManager.registerServiceInfoCallback(serviceInfo, nsdExecutor, callback)
            } catch (e: Exception) {
                activeInfoCallbacks.remove(cbKey)
                DiagnosticLogBuffer.w(TAG, "registerServiceInfoCallback error: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress ?: return
                        val port = info.port
                        if (port <= 0) return
                        publishResolvedDevice(info.serviceName, host, port, isPairing, targetFlow)
                    }
                })
            } catch (e: Exception) {
                DiagnosticLogBuffer.w(TAG, "Legacy resolveService error: ${e.message}")
            }
        }
    }

    private fun publishResolvedDevice(
        serviceName: String,
        host: String,
        port: Int,
        isPairing: Boolean,
        targetFlow: MutableStateFlow<List<DiscoveredWifiDevice>>
    ) {
        val entry = DiscoveredWifiDevice(
            serviceName = serviceName,
            host = host,
            port = port,
            isPairingService = isPairing
        )
        val updated = targetFlow.value
            .filterNot { it.serviceName == entry.serviceName || (it.host == host && it.port == port) } + entry
        targetFlow.value = updated
    }

    fun saveWifiEndpoint(name: String, host: String, port: Int, isFold8: Boolean) {
        val current = _savedDevices.value.filterNot { it.host == host && it.port == port }.toMutableList()
        current.add(0, SavedWifiEndpoint(name, host, port, isFold8, System.currentTimeMillis()))
        val trimmed = current.take(8)
        _savedDevices.value = trimmed
        persistSavedDevices(trimmed)
    }

    fun removeSavedEndpoint(endpoint: SavedWifiEndpoint) {
        val updated = _savedDevices.value.filterNot { it.host == endpoint.host && it.port == endpoint.port }
        _savedDevices.value = updated
        persistSavedDevices(updated)
    }

    private fun loadSavedDevices(): List<SavedWifiEndpoint> {
        val raw = prefs.getString("endpoints_json", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        SavedWifiEndpoint(
                            name = o.optString("name", "Android"),
                            host = o.getString("host"),
                            port = o.getInt("port"),
                            isFold8 = o.optBoolean("isFold8", false),
                            lastConnectedMs = o.optLong("ts", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistSavedDevices(list: List<SavedWifiEndpoint>) {
        val arr = JSONArray()
        list.forEach { ep ->
            arr.put(
                JSONObject().apply {
                    put("name", ep.name)
                    put("host", ep.host)
                    put("port", ep.port)
                    put("isFold8", ep.isFold8)
                    put("ts", ep.lastConnectedMs)
                }
            )
        }
        prefs.edit().putString("endpoints_json", arr.toString()).apply()
    }

    companion object {
        private const val TAG = "AdbDiscoveryManager"
        private const val ACTION_USB_PERMISSION = "com.foldlink.app.USB_ADB_PERMISSION"
        private const val SERVICE_ADB_TLS_CONNECT = "_adb-tls-connect._tcp."
        private const val SERVICE_ADB_TLS_PAIRING = "_adb-tls-pairing._tcp."
        private const val SERVICE_FOLDLINK_COMPANION = "_foldlink-companion._tcp."
        private const val SAMSUNG_VENDOR_ID = 0x04E8
    }
}
