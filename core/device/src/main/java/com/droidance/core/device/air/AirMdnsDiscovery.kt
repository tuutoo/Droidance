// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.air

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.nio.ByteBuffer
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

internal class AirMdnsDiscovery(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val serviceType: String,
    private val onResolved: (List<InetSocketAddress>) -> Unit,
    private val onDiagnostic: (String) -> Unit = {},
    private val loopbackOnly: Boolean = false,
    private val resolver: AirNsdResolver = AirNsdResolver(),
    private val onLocalServiceLost: (() -> Unit)? = null,
    private val onLocalPortFound: (() -> Unit)? = null
) {
    private val nsdManager: NsdManager
        get() = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val visibleServices = mutableSetOf<String>()
    private val localServices = mutableSetOf<String>()
    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            nsdDiscoveryRequested = false
            onDiagnostic("nsd_start_failed service=$serviceType code=$errorCode")
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            onDiagnostic("nsd_stop_failed service=$serviceType code=$errorCode")
        }
        override fun onDiscoveryStarted(serviceType: String) {
            registered = true
            onDiagnostic("nsd_started service=$serviceType")
        }
        override fun onDiscoveryStopped(serviceType: String) {
            registered = false
            nsdDiscoveryRequested = false
            onDiagnostic("nsd_stopped service=$serviceType")
        }
        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val lostLocalService = synchronized(this@AirMdnsDiscovery) {
                if (!running || onLocalServiceLost == null) return
                val name = serviceInfo.serviceName
                visibleServices.remove(name)
                resolveQueue.removeAll { it.serviceName == name }
                localServices.remove(name)
            }
            if (lostLocalService) onLocalServiceLost?.invoke()
        }
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            synchronized(this@AirMdnsDiscovery) {
                if (!running || discovered) return
                if (onLocalServiceLost != null) visibleServices.add(serviceInfo.serviceName)
                onDiagnostic("service_found service=$serviceType")
                resolveQueue.addLast(serviceInfo)
                processQueue()
            }
        }
    }

    @Volatile private var running = false
    @Volatile private var registered = false
    @Volatile private var nsdDiscoveryRequested = false
    @Volatile private var discovered = false
    @Volatile private var isResolving = false
    @Volatile private var rawMdnsJob: Job? = null
    private var rawMdnsSocket: MulticastSocket? = null
    private val endpointProbes = mutableMapOf<Int, EndpointProbe>()

    private class EndpointProbe(val addresses: MutableSet<InetAddress>) {
        var job: Job? = null
    }
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null

    @Synchronized
    fun start() {
        if (running) return
        running = true
        discovered = false
        nsdDiscoveryRequested = true
        runCatching {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.onFailure { error ->
            nsdDiscoveryRequested = false
            onDiagnostic(
                "nsd_start_exception service=$serviceType ${error::class.java.simpleName}"
            )
        }
        // Early connect discovery watches NSD for disappearance. The regular search also uses raw mDNS.
        if (onLocalServiceLost == null) startRawMdnsListener()
    }

    @Synchronized
    fun stop() {
        running = false
        resolveQueue.clear()
        visibleServices.clear()
        localServices.clear()
        isResolving = false
        if (nsdDiscoveryRequested || registered) {
            runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
                .onFailure { error ->
                    onDiagnostic(
                        "nsd_stop_exception service=$serviceType ${error::class.java.simpleName}"
                    )
                }
        }
        registered = false
        nsdDiscoveryRequested = false
        rawMdnsJob?.cancel()
        rawMdnsJob = null
        rawMdnsSocket?.close()
        rawMdnsSocket = null
        endpointProbes.values.forEach { it.job?.cancel() }
        endpointProbes.clear()
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun processQueue() {
        if (isResolving || !running || discovered) return
        val serviceInfo = resolveQueue.removeFirstOrNull() ?: return
        isResolving = true
        appScope.launch {
            try {
                val resolved = resolver.resolve(nsdManager, serviceInfo,
                    isCurrent = { running && !discovered },
                    onDiagnostic = { onDiagnostic("$it service=$serviceType") }
                ) ?: return@launch
                val hosts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    resolved.hostAddresses
                } else {
                    @Suppress("DEPRECATION")
                    listOfNotNull(resolved.host)
                }
                probeLocalEndpointsWhenReady(resolved.port, hosts, serviceInfo.serviceName)
            } finally {
                synchronized(this@AirMdnsDiscovery) {
                    isResolving = false
                    processQueue()
                }
            }
        }
    }

    private fun notifyResolved(endpoints: List<InetSocketAddress>) {
        synchronized(this) {
            if (!running || discovered) return
            if (onLocalServiceLost == null) {
                discovered = true
                stop()
            }
        }
        val addresses = endpoints.joinToString(",") { it.address.localAdbAddressKind() }
        onDiagnostic("resolved service=$serviceType addresses=$addresses port=${endpoints.first().port}")
        onResolved(endpoints)
    }

    private fun probeLocalEndpointsWhenReady(port: Int, hosts: List<InetAddress>, serviceName: String? = null) {
        if (port !in 1..65535 || !running || discovered) return
        val addresses = localAdbCandidates(hosts, localWifiAddresses(context), loopbackOnly)
        if (addresses.isEmpty()) {
            onDiagnostic("resolved_no_local_address service=$serviceType")
            return
        }
        synchronized(this) {
            if (!running || discovered) return
            if (onLocalServiceLost != null) {
                if (serviceName == null || serviceName !in visibleServices) return
                localServices.add(serviceName)
            }
            onLocalPortFound?.invoke()
            endpointProbes[port]?.let {
                it.addresses.addAll(addresses)
                return
            }
            if (endpointProbes.size >= MAX_PENDING_PORTS) return
            val probe = EndpointProbe(addresses.toMutableSet())
            endpointProbes[port] = probe
            probe.job = appScope.launch(Dispatchers.IO) {
                try {
                    repeat(ENDPOINT_READY_ATTEMPTS) { attempt ->
                        val candidates = synchronized(this@AirMdnsDiscovery) {
                            if (!running || discovered) return@launch
                            probe.addresses.map { InetSocketAddress(it, port) }
                        }
                        // Binding detects a local listener without opening a connection to the pairing server.
                        val ready = candidates.filter(::isLocalPortOccupied)
                        if (ready.isNotEmpty()) {
                            notifyResolved(ready)
                            return@launch
                        }
                        if (attempt == 0) onDiagnostic("endpoint_not_ready service=$serviceType port=$port")
                        delay(ENDPOINT_READY_RETRY_MS)
                    }
                    onDiagnostic("endpoint_probe_exhausted service=$serviceType port=$port")
                } finally {
                    synchronized(this@AirMdnsDiscovery) { endpointProbes.remove(port, probe) }
                }
            }
        }
    }

    private fun startRawMdnsListener() {
        acquireMulticastLock()
        rawMdnsJob?.cancel()
        rawMdnsJob = appScope.launch(Dispatchers.IO) {
            var socket: MulticastSocket? = null
            try {
                val group = InetAddress.getByName(MDNS_ADDR)
                socket = MulticastSocket(MDNS_PORT)
                synchronized(this@AirMdnsDiscovery) {
                    if (!running) return@launch
                    rawMdnsSocket = socket
                }
                socket.joinGroup(group)
                val buffer = ByteArray(RAW_MDNS_PACKET_SIZE)
                val packet = DatagramPacket(buffer, buffer.size)
                while (running && !discovered) {
                    packet.length = buffer.size
                    socket.receive(packet)
                    val port = parseMdnsResponse(packet.data, packet.length)
                    if (port > 0) probeLocalEndpointsWhenReady(port, listOf(packet.address))
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                if (running) onDiagnostic(
                    "raw_listener_failed service=$serviceType ${error::class.java.simpleName}"
                )
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifiManager?.createMulticastLock("droidance_air_mdns")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
                .onFailure { error ->
                    onDiagnostic(
                        "multicast_lock_failed service=$serviceType ${error::class.java.simpleName}"
                    )
                }
        }
    }

    private fun isLocalPortOccupied(endpoint: InetSocketAddress): Boolean {
        val family = if (endpoint.address is Inet4Address) OsConstants.AF_INET else OsConstants.AF_INET6
        return try {
            val socket = Os.socket(family, OsConstants.SOCK_STREAM, 0)
            try {
                Os.bind(socket, endpoint.address, endpoint.port)
                false
            } finally {
                Os.close(socket)
            }
        } catch (error: ErrnoException) {
            error.errno == OsConstants.EADDRINUSE
        }
    }

    private fun parseMdnsResponse(data: ByteArray, length: Int): Int {
        if (length < DNS_HEADER_LENGTH) return -1
        val packet = data.copyOf(length)
        val buffer = ByteBuffer.wrap(packet)
        buffer.short
        val flags = buffer.short.toInt() and 0xffff
        if ((flags and DNS_RESPONSE_FLAG) == 0) return -1
        val questionCount = buffer.short.toInt() and 0xffff
        val answerCount = buffer.short.toInt() and 0xffff
        val authorityCount = buffer.short.toInt() and 0xffff
        val additionalCount = buffer.short.toInt() and 0xffff

        repeat(questionCount) {
            if (!skipDnsName(buffer) || buffer.remaining() < 4) return -1
            buffer.position(buffer.position() + 4)
        }

        val expectedSuffix = serviceType
            .lowercase(Locale.ROOT)
            .removeSuffix(".local")
            .let { "$it.local" }
        repeat(answerCount + authorityCount + additionalCount) {
            if (buffer.remaining() < 12) return -1
            val name = readDnsName(packet, buffer)?.lowercase(Locale.ROOT) ?: return -1
            if (buffer.remaining() < 10) return -1
            val type = buffer.short.toInt() and 0xffff
            buffer.short
            val ttl = buffer.int
            val dataLength = buffer.short.toInt() and 0xffff
            if (buffer.remaining() < dataLength) return -1
            val dataStart = buffer.position()
            if (type == DNS_TYPE_SRV && ttl != 0 && name.endsWith(expectedSuffix) && dataLength >= 6) {
                buffer.short
                buffer.short
                return buffer.short.toInt() and 0xffff
            }
            buffer.position(dataStart + dataLength)
        }
        return -1
    }

    private fun skipDnsName(buffer: ByteBuffer): Boolean {
        while (buffer.hasRemaining()) {
            val len = buffer.get().toInt() and 0xff
            when {
                len == 0 -> return true
                (len and DNS_POINTER_MASK) == DNS_POINTER_MASK -> {
                    if (!buffer.hasRemaining()) return false
                    buffer.get()
                    return true
                }
                buffer.remaining() < len -> return false
                else -> buffer.position(buffer.position() + len)
            }
        }
        return false
    }

    private fun readDnsName(data: ByteArray, buffer: ByteBuffer): String? {
        val labels = mutableListOf<String>()
        var offset = buffer.position()
        var jumped = false
        var jumpReturn = -1
        repeat(MAX_DNS_NAME_LABELS) {
            if (offset >= data.size) return null
            val len = data[offset].toInt() and 0xff
            when {
                len == 0 -> {
                    offset += 1
                    buffer.position(if (jumped && jumpReturn >= 0) jumpReturn else offset)
                    return labels.joinToString(".")
                }
                (len and DNS_POINTER_MASK) == DNS_POINTER_MASK -> {
                    if (offset + 1 >= data.size) return null
                    if (!jumped) jumpReturn = offset + 2
                    offset = ((len and DNS_POINTER_VALUE_MASK) shl 8) or (data[offset + 1].toInt() and 0xff)
                    jumped = true
                }
                else -> {
                    val start = offset + 1
                    val end = start + len
                    if (end > data.size) return null
                    labels += String(data, start, len, Charsets.UTF_8)
                    offset = end
                    if (!jumped) buffer.position(offset)
                }
            }
        }
        return null
    }

    private companion object {
        const val MDNS_ADDR = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val DNS_HEADER_LENGTH = 12
        const val DNS_RESPONSE_FLAG = 0x8000
        const val DNS_POINTER_MASK = 0xc0
        const val DNS_POINTER_VALUE_MASK = 0x3f
        const val DNS_TYPE_SRV = 33
        const val MAX_DNS_NAME_LABELS = 64
        const val RAW_MDNS_PACKET_SIZE = 1500
        const val ENDPOINT_READY_ATTEMPTS = 20
        const val ENDPOINT_READY_RETRY_MS = 150L
        const val MAX_PENDING_PORTS = 8
    }
}

internal fun localWifiAddresses(context: Context): List<InetAddress> = runCatching {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION") // The phone can have Wi-Fi even when it is not the default network.
    connectivity.allNetworks.flatMap { network ->
        val wifi = connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        if (wifi) connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
        else emptyList()
    }.distinct()
}.getOrDefault(emptyList())

internal fun localAdbCandidates(
    advertised: List<InetAddress>,
    wifi: List<InetAddress>,
    loopbackOnly: Boolean
): List<InetAddress> {
    val local = advertised.filter { it.isLoopbackAddress || it in wifi }
    if (local.isEmpty()) return emptyList()
    // Keep the existing IPv4 loopback path first. Retain the verified address and its IPv6 scope.
    val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    return if (loopbackOnly) listOf(loopback) else (listOf(loopback) + local).distinct()
}

internal fun InetAddress.localAdbAddressKind(): String = if (isLoopbackAddress) "loopback" else "wifi"

/** Android's legacy NSD backend allows a single active resolution per client. */
@Singleton
class AirNsdResolver @Inject constructor() {
    private val mutex = Mutex()

    @Suppress("DEPRECATION") // The oldest supported Android versions use ResolveListener.
    suspend fun resolve(
        manager: NsdManager,
        service: NsdServiceInfo,
        isCurrent: () -> Boolean,
        onDiagnostic: (String) -> Unit
    ): NsdServiceInfo? = mutex.withLock {
        repeat(3) { attempt ->
            if (!isCurrent()) return@withLock null
            val result = CompletableDeferred<Resolution>()
            try {
                manager.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                        result.complete(Resolution(errorCode = errorCode))
                    }

                    override fun onServiceResolved(service: NsdServiceInfo) {
                        result.complete(Resolution(service = service))
                    }
                })
            } catch (error: Exception) {
                onDiagnostic("nsd_resolve_exception ${error.javaClass.simpleName}")
                return@withLock null
            }
            val response = withTimeoutOrNull(6_000L) { result.await() }
            if (!isCurrent()) return@withLock null
            if (response == null) {
                onDiagnostic("nsd_resolve_timeout")
                return@withLock null
            }
            response.service?.let { return@withLock it }
            onDiagnostic("nsd_resolve_failed code=${response.errorCode}")
            if (response.errorCode != NsdManager.FAILURE_ALREADY_ACTIVE || attempt == 2) return@withLock null
            delay(250L)
        }
        null
    }

    private data class Resolution(val service: NsdServiceInfo? = null, val errorCode: Int? = null)
}
