package com.github.libretube.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.w3c.dom.Element
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Finds Chromecasts (mDNS) and DLNA TVs (SSDP) on the Wi-Fi network while it runs. */
class CastDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val found = ConcurrentHashMap<String, CastDevice>()
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    val devices: StateFlow<List<CastDevice>> = _devices

    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private val resolveExecutor = Executors.newSingleThreadExecutor()
    private val seenLocations = ConcurrentHashMap.newKeySet<String>()

    fun start() {
        multicastLock = wifi?.createMulticastLock("libretube-cast")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        startNsd()
        scope.launch {
            while (isActive) {
                runCatching { searchSsdp() }.onFailure { Log.w(TAG, "SSDP search failed: ${it.message}") }
                delay(4_000)
            }
        }
    }

    fun stop() {
        scope.cancel()
        nsdListener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        nsdListener = null
        resolveExecutor.shutdownNow()
        runCatching { multicastLock?.release() }
    }

    private fun add(device: CastDevice) {
        found[device.id] = device
        _devices.update { found.values.sortedBy { it.name.lowercase() } }
    }

    // Chromecast

    private fun startNsd() {
        val nsd = nsd ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS discovery failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                // resolving one service at a time: older Android versions refuse parallel resolves
                // a TV can still turn up, or be half resolved, while the picker closes
                runCatching {
                    resolveExecutor.execute {
                        runCatching { resolve(serviceInfo) }
                            .onFailure { Log.w(TAG, "resolving ${serviceInfo.serviceName} failed: $it") }
                    }
                }
            }
        }
        nsdListener = listener
        runCatching { nsd.discoverServices(CHROMECAST_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    @Suppress("DEPRECATION")
    private fun resolve(serviceInfo: NsdServiceInfo) {
        val nsd = nsd ?: return
        val done = java.util.concurrent.CountDownLatch(1)
        nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = done.countDown()
            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    info.hostAddresses.firstOrNull { it is java.net.Inet4Address } ?: info.hostAddresses.firstOrNull()
                } else {
                    info.host
                }
                val attributes = info.attributes
                fun attribute(key: String) = attributes[key]?.toString(Charsets.UTF_8)
                if (host != null) {
                    add(
                        CastDevice.Chromecast(
                            id = "cast:" + (attribute("id") ?: info.serviceName),
                            name = attribute("fn") ?: info.serviceName,
                            host = host.hostAddress!!,
                            port = info.port,
                            model = attribute("md"),
                        )
                    )
                }
                done.countDown()
            }
        })
        done.await(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    // DLNA

    private fun searchSsdp() {
        DatagramSocket().use { socket ->
            socket.soTimeout = 1_000
            val group = InetAddress.getByName("239.255.255.250")
            for (target in listOf(RENDERER, AV_TRANSPORT)) {
                val message = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $target\r\n\r\n"
                val bytes = message.toByteArray(Charsets.US_ASCII)
                socket.send(DatagramPacket(bytes, bytes.size, group, 1900))
            }
            val buffer = ByteArray(4096)
            val until = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < until) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val location = String(packet.data, 0, packet.length, Charsets.UTF_8).lineSequence()
                    .firstOrNull { it.startsWith("location:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim() ?: continue
                if (seenLocations.add(location)) {
                    scope.launch {
                        runCatching { describe(location)?.let(::add) }
                            .onFailure { seenLocations.remove(location) }
                    }
                }
            }
        }
    }

    private fun describe(location: String): CastDevice.Dlna? {
        val connection = URL(location).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        val xml = try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
        return parseDescription(location, xml)
    }

    companion object {
        private const val TAG = "CastDiscovery"
        private const val CHROMECAST_SERVICE = "_googlecast._tcp"
        private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
        private const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"

        /** Reads a UPnP device description; null if the device has no AVTransport service. */
        fun parseDescription(location: String, xml: ByteArray): CastDevice.Dlna? {
            val document = DlnaPlayer.parse(xml)
            val base = document.getElementsByTagNameNS("*", "URLBase").item(0)?.textContent
                ?.trim()?.takeIf { it.isNotEmpty() } ?: location
            val devices = document.getElementsByTagNameNS("*", "device")
            for (i in 0 until devices.length) {
                val device = devices.item(i) as Element
                val services = device.getElementsByTagNameNS("*", "service")
                var transport: Pair<String, String>? = null
                var rendering: Pair<String, String>? = null
                for (j in 0 until services.length) {
                    val service = services.item(j) as Element
                    // only this device's own services, not those of devices inside it
                    if (service.parentNode?.parentNode != device) continue
                    val type = service.text("serviceType") ?: continue
                    val control = service.text("controlURL") ?: continue
                    val url = URI(base).resolve(control.trim()).toString()
                    when {
                        type.contains(":AVTransport:") -> transport = url to type
                        type.contains(":RenderingControl:") -> rendering = url to type
                    }
                }
                val (transportUrl, transportType) = transport ?: continue
                return CastDevice.Dlna(
                    id = "dlna:" + (device.text("UDN") ?: location),
                    name = device.text("friendlyName") ?: URI(location).host,
                    avTransportUrl = transportUrl,
                    avTransportType = transportType,
                    renderingControlUrl = rendering?.first,
                    renderingControlType = rendering?.second,
                )
            }
            return null
        }

        private fun Element.text(tag: String): String? {
            val children = childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                if ((child.localName ?: child.tagName) == tag) return child.textContent?.trim()
            }
            return null
        }
    }
}
