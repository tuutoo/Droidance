// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.air

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.LocaleManagerCompat
import androidx.core.content.ContextCompat
import com.droidance.core.agent.debug.DebugLogAppender
import com.droidance.core.agent.di.ApplicationScope
import com.droidance.core.device.agent.device.DeviceConnectionMethod
import com.droidance.core.device.agent.device.RootConnectionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton


/**
 * From Android 17 an app may read 0 for development_settings_enabled and adb_wifi_enabled while
 * they are on, so a 0 there is unknown rather than off.
 */
const val DEBUG_SETTINGS_MASKED_SDK = 37

@Singleton
class AirModePairingManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val appScope: CoroutineScope,
    private val notificationController: AirModeNotificationController,
    private val debugLogAppender: DebugLogAppender,
    private val lifecycleGate: AdbLifecycleGate,
    private val rootConnection: RootConnectionManager,
    private val nsdResolver: AirNsdResolver
) {
    enum class PairingState { IDLE, DISCOVERING, AWAITING_CODE, PAIRING, CONNECTING, CONNECTED }
    enum class PairingInput { NOTIFICATION, APP }
    enum class PairingTrustState { UNPAIRED, PAIRED, PAIRING_REQUIRED }
    enum class ShellHealthState { UNKNOWN, READY, DOWN }

    data class ActiveAirEndpoint(
        val host: String,
        val port: Int,
        val source: String,
        val endpointId: String = "$host:$port"
    )

    data class ShellHealthSnapshot(
        val state: ShellHealthState,
        val ready: Boolean,
        val lastFailure: String,
        val lastCheckedAtMs: Long,
        val probeOutput: String,
        val pairingState: PairingState,
        val pairingTrustState: PairingTrustState,
        val previouslyPaired: Boolean,
        val wifiTransportAvailable: Boolean?,
        val secureSettingsGranted: Boolean,
        val wirelessDebuggingEnabled: Boolean?,
        val activeEndpoint: ActiveAirEndpoint?,
        val persistenceEnabled: Boolean,
        val localPort: Int?,
        val usbDebuggingEnabled: Boolean?,
        val adbdEvidence: String,
        val pairingFailure: AirPairingFailure?,
        val notificationAvailability: AirPairingNotificationAvailability
    )

    private companion object {
        const val AIR_HEALTH_CHECK_MARKER = "droidance_air_ready"
        const val AIR_HEALTH_CHECK_COMMAND = "echo $AIR_HEALTH_CHECK_MARKER"
        const val LOCAL_ADB_HOST = "127.0.0.1"
        const val TLS_PAIRING_SERVICE = "_adb-tls-pairing._tcp"
        const val TLS_CONNECT_SERVICE = "_adb-tls-connect._tcp"
        const val PAIRING_DISCOVERY_REFRESH_MS = 8_000L
        const val PAIRING_DISCOVERY_RESTART_GAP_MS = 250L
        const val RECONNECT_DELAY_MS = 1_500L
        const val CONNECT_RETRY_DELAY_MS = 5_000L
        const val KEY_AIR_PAIRED = "air_paired"
        const val KEY_AIR_PAIRING_REQUIRED = "air_pairing_required"
        const val KEY_PERSISTENCE = "air_adb_persistence"
        const val KEY_LOCAL_PORT = "air_local_adb_port"
        const val KEY_LOCAL_PORT_BOOT = "air_local_adb_boot"
        const val LOCAL_PORT_SOURCE = "local_tcpip"
        const val ADBD_EVIDENCE_COMMAND = "echo adbd_state=\$(getprop init.svc.adbd) " +
            "adbd_start_boottime_ns=\$(getprop ro.boottime.adbd) tcp_port=\$(getprop service.adb.tcp.port) " +
            "usb=\$(settings get global adb_enabled) wireless=\$(settings get global adb_wifi_enabled); " +
            "ps -A -o PID,STIME,ETIME,NAME | grep '[a]dbd$'; cat /proc/uptime"

    }

    private val prefs = context.getSharedPreferences("droidance_settings", Context.MODE_PRIVATE)
    private val pairingEvents = ArrayDeque<String>()
    private val _persistenceEnabled = MutableStateFlow(prefs.getBoolean(KEY_PERSISTENCE, false))
    val persistenceEnabled: StateFlow<Boolean> = _persistenceEnabled.asStateFlow()
    val shouldMaintainResidentChannel: Boolean get() = !automaticReconnectSuspended
    val hasLocalAdbPort: Boolean get() = _persistenceEnabled.value && savedLocalPort() != null
    @Volatile private var automaticReconnectSuspended = false
    @Volatile private var lastAdbdEvidence = ""
    @Volatile private var persistenceJob: Job? = null
    private val _state = MutableStateFlow(PairingState.IDLE)
    val state: StateFlow<PairingState> = _state.asStateFlow()
    private val _pairingTrustState = MutableStateFlow(initialPairingTrustState())
    val pairingTrustState: StateFlow<PairingTrustState> = _pairingTrustState.asStateFlow()
    val isPairingRequired: Boolean
        get() = _pairingTrustState.value == PairingTrustState.PAIRING_REQUIRED
    val isConnected: Boolean get() = isShellReady
    val isShellReady: Boolean
        get() = _state.value == PairingState.CONNECTED &&
            shellHealthState == ShellHealthState.READY &&
            activeConnection != null

    // 带超时的 shell 在独立线程跑阻塞的 conn.shell；超时后任务可能仍占用线程，故用可回收的 cached 池
    private val shellTimeoutExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "air-shell-timeout").apply { isDaemon = true }
    }

    private val _failure = MutableStateFlow<AirPairingFailure?>(null)
    val failure: StateFlow<AirPairingFailure?> = _failure.asStateFlow()

    val isPreviouslyPaired: Boolean
        get() = _pairingTrustState.value == PairingTrustState.PAIRED && privateKeyFile().exists()

    @Volatile private var pairingInput = PairingInput.NOTIFICATION
    @Volatile private var pairingClient: AirPairingClient? = null
    private var inAppPairingWindows = 0
    private var pendingPairingEndpoints = emptyList<InetSocketAddress>()
    private var earlyConnectDiscovery: AirMdnsDiscovery? = null
    private var earlyConnectTimeout: Job? = null
    private var earlyConnectEndpoints = emptyList<InetSocketAddress>()
    @Volatile private var activeConnection: AirAdbClient? = null
    @Volatile private var activeEndpoint: ActiveAirEndpoint? = null
    @Volatile private var pairingTimeoutJob: Job? = null
    @Volatile private var discoveryTimeoutJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var queuedPairCode: String? = null
    @Volatile private var shellHealthState: ShellHealthState = ShellHealthState.UNKNOWN
    @Volatile private var lastShellFailure: String = ""
    @Volatile private var lastShellCheckedAtMs: Long = 0L
    @Volatile private var lastShellProbeOutput: String = ""
    @Volatile private var shellSessionGeneration: Long = 0L
    // A callback has not established Wi-Fi availability at process startup.
    @Volatile private var wifiTransportAvailable: Boolean? = null

    @Volatile private var pairingDiscovery: AirMdnsDiscovery? = null
    @Volatile private var pairingDiscoveryRefreshJob: Job? = null
    private val pairingDiscoveryGeneration = AtomicLong(0L)
    private val pairingAttemptGeneration = AtomicLong(0L)
    @Volatile private var connectDiscovery: AirMdnsDiscovery? = null
    @Volatile private var connectScanJob: Job? = null
    private val connectionMutex = Mutex()
    private val connectAttemptGeneration = AtomicLong()

    init {
        if (isPairingRequired) {
            prefs.edit().remove(KEY_AIR_PAIRED).putBoolean(KEY_AIR_PAIRING_REQUIRED, true).apply()
            _failure.value = AirPairingFailure.PAIRING_REQUIRED
            if (rootConnection.currentMethod == DeviceConnectionMethod.WIRELESS &&
                notificationController.currentPairingSession() == null) {
                runCatching { notificationController.showPairingRequired() }
            }
        } else if (isPreviouslyPaired) {
            runCatching { notificationController.cancel() }
            appScope.launch(Dispatchers.IO) { ensureConnectedIfPaired() }
        }
    }

    private fun bootCount(): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun savedLocalPort(): Int? = prefs.getInt(KEY_LOCAL_PORT, -1)
        .takeIf { it in 49152..65535 && bootCount() >= 0 && prefs.getInt(KEY_LOCAL_PORT_BOOT, -2) == bootCount() }

    fun isUsbDebuggingEnabled(): Boolean? = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED) == 1
    }.getOrNull()

    fun enableAdbPersistence() {
        prefs.edit().putBoolean(KEY_PERSISTENCE, true).apply()
        _persistenceEnabled.value = true
        automaticReconnectSuspended = false
        ensureConnectedIfPaired()
    }

    /** Waits for the task lane, closes the listener before stopping the sidecar, then drops trust. */
    suspend fun stopAdbPersistence(resetTrust: Boolean, stopSidecar: () -> Unit): Boolean = lifecycleGate.whileIdle {
        automaticReconnectSuspended = true
        persistenceJob?.cancel()
        stopConnectAttempt()
        connectionMutex.withLock {
            val port = savedLocalPort()
            if (port != null && !closeLocalListener(port)) {
                _failure.value = AirPairingFailure.LOCAL_PORT_CLOSE_FAILED
                logPairingEvent("AIR local_tcpip close_failed port=$port; key and port retained")
                automaticReconnectSuspended = false
                markShellDown("AIR local TCP listener close failed", scheduleReconnect = false)
                scheduleReconnectIfPaired()
                return@withLock false
            }
            prefs.edit().putBoolean(KEY_PERSISTENCE, false).remove(KEY_LOCAL_PORT).remove(KEY_LOCAL_PORT_BOOT).apply()
            _persistenceEnabled.value = false
            stopSidecar()
            if (resetTrust) resetPairing() else disconnect()
            _failure.value = null
            true
        }
    }

    private fun listenerHasClosed(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(LOCAL_ADB_HOST, port), 250) }
    }.isFailure

    private fun localTcpProperty(): String? = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", "service.adb.tcp.port").start()
        if (!process.waitFor(2, TimeUnit.SECONDS)) { process.destroyForcibly(); null }
        else process.inputStream.bufferedReader().use { it.readText().trim() }
    }.getOrNull()

    private fun closeLocalListener(port: Int): Boolean {
        if (localTcpProperty() == "0" && listenerHasClosed(port)) return true
        val candidates = mutableListOf<AirAdbClient>()
        activeConnection?.let { candidates.add(it) }
        // TLS remains useful when the first classic-ADB approval has not been granted yet.
        if (isWifiTransportAvailable()) {
            AirAdbPortPolicy.connectPorts(
                prefs.getInt("air_last_connect_port", -1).takeIf { it in 1..65535 }, getAdbWifiPort()
            ).forEach { candidates.add(AirAdbClient(LOCAL_ADB_HOST, it, loadOrCreateAdbKey())) }
        }
        candidates.add(AirAdbClient(LOCAL_ADB_HOST, port, loadOrCreateAdbKey(), true))
        try {
            for (connection in candidates) {
                val response = runCatching { connection.restartUsb() }
                logPairingEvent("AIR local_tcpip close_response port=$port response=${response.getOrNull()?.take(160)} error=${response.exceptionOrNull()?.javaClass?.simpleName}")
                if (response.getOrNull()?.contains("restarting in USB mode") != true && localTcpProperty() != "0") continue
                // A response acknowledges the request; wait for the old listener to close too.
                repeat(20) {
                    if (listenerHasClosed(port)) return true
                    Thread.sleep(250)
                }
            }
            return false
        } finally {
            candidates.filter { it !== activeConnection }.forEach { it.close() }
        }
    }

    /** A real authenticated connection per periodic job refreshes the system's key usage time. */
    suspend fun keepAlive() {
        if (rootConnection.currentMethod != DeviceConnectionMethod.WIRELESS) return
        if (!isPreviouslyPaired || automaticReconnectSuspended) return
        val port = savedLocalPort()?.takeIf { _persistenceEnabled.value }
        if (port != null) {
            val probe = AirAdbClient(LOCAL_ADB_HOST, port, loadOrCreateAdbKey(), true)
            try {
                probe.connect()
                check(probe.shell(AIR_HEALTH_CHECK_COMMAND).contains(AIR_HEALTH_CHECK_MARKER))
                recordLocalAttempt(port, "keepalive_ready", probe)
            } catch (error: Exception) {
                recordLocalAttempt(port, "keepalive_failed:${error.javaClass.simpleName}:${error.message.orEmpty().take(120)}")
            } finally { probe.close() }
        }
        ensureConnectedIfPaired()
    }

    private fun recordLocalAttempt(port: Int, result: String, connection: AirAdbClient? = null) {
        lastAdbdEvidence = runCatching {
            if (connection != null) connection.shell(ADBD_EVIDENCE_COMMAND) else {
                val process = ProcessBuilder("/system/bin/sh", "-c", ADBD_EVIDENCE_COMMAND).redirectErrorStream(true).start()
                if (!process.waitFor(2, TimeUnit.SECONDS)) { process.destroyForcibly(); "adbd evidence timed out" }
                else process.inputStream.bufferedReader().use { it.readText().take(1200) }
            }
        }.getOrElse { "adbd evidence unavailable: ${it.javaClass.simpleName}" }.take(1200)
        logPairingEvent("AIR local_tcpip attempt at_ms=${System.currentTimeMillis()} boot=${bootCount()} port=$port result=$result evidence=[$lastAdbdEvidence]")
    }

    private fun privateKeyFile(): File = File(context.filesDir, "air_key")
    private fun publicKeyFile(): File = File(context.filesDir, "air_key.pub")

    private fun initialPairingTrustState(): PairingTrustState = when {
        prefs.getBoolean(KEY_AIR_PAIRING_REQUIRED, false) -> PairingTrustState.PAIRING_REQUIRED
        prefs.getBoolean(KEY_AIR_PAIRED, false) && privateKeyFile().exists() -> PairingTrustState.PAIRED
        prefs.getBoolean(KEY_AIR_PAIRED, false) -> PairingTrustState.PAIRING_REQUIRED
        else -> PairingTrustState.UNPAIRED
    }

    private fun loadOrCreateAdbKey(replaceInvalidKey: Boolean = false): AirAdbKey =
        AirAdbKey.loadOrCreate(privateKeyFile(), publicKeyFile(), replaceInvalidKey) { reason ->
            logPairingEvent("AIR local key rejected: $reason")
        }

    fun shellHealthSnapshot(): ShellHealthSnapshot = ShellHealthSnapshot(
        state = shellHealthState,
        ready = isShellReady,
        lastFailure = lastShellFailure,
        lastCheckedAtMs = lastShellCheckedAtMs,
        probeOutput = lastShellProbeOutput,
        pairingState = _state.value,
        pairingTrustState = _pairingTrustState.value,
        previouslyPaired = isPreviouslyPaired,
        wifiTransportAvailable = wifiTransportAvailable,
        secureSettingsGranted = hasSecureSettingsPermission(),
        wirelessDebuggingEnabled = isWirelessDebuggingEnabled(),
        activeEndpoint = activeEndpoint,
        persistenceEnabled = _persistenceEnabled.value,
        localPort = savedLocalPort(),
        usbDebuggingEnabled = isUsbDebuggingEnabled(),
        adbdEvidence = lastAdbdEvidence,
        pairingFailure = _failure.value,
        notificationAvailability = notificationAvailability()
    )

    /**
     * Identity of the live ADB shell connection. It changes on every successful reconnect even
     * when wireless debugging happens to reuse the same endpoint address and port.
     */
    fun currentShellSessionId(): String? = activeEndpoint
        ?.takeIf { isShellReady }
        ?.let { endpoint -> "air-shell:${endpoint.endpointId}:$shellSessionGeneration" }

    fun notificationAvailability(): AirPairingNotificationAvailability =
        notificationController.availability()

    @Synchronized
    fun startDiscovery(input: PairingInput = PairingInput.NOTIFICATION): Boolean {
        val looking = _state.value in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE)
        if (!looking && _state.value != PairingState.IDLE) return false
        if (input == PairingInput.NOTIFICATION) {
            val availability = notificationController.availability()
            if (availability != AirPairingNotificationAvailability.AVAILABLE) {
                if (!looking || pairingInput == input) _failure.value = pairingNotificationFailure(availability)
                return false
            }
        }
        if (!looking) {
            automaticReconnectSuspended = false
            _failure.value = null
            clearPendingPairingEndpoint()
            stopConnectAttempt()
            _state.value = PairingState.DISCOVERING
        }
        if (pairingInput != input) _failure.value = null
        pairingInput = input
        if (input == PairingInput.APP) {
            notificationController.cancel()
        } else if (!showPairingCodeNotification(alert = false)) {
            return false
        }
        if (!looking) logPairingEvent("AIR pairing discovery started input=${input.name.lowercase()}")
        startEarlyConnectDiscovery()
        if (_state.value == PairingState.DISCOVERING && pairingDiscoveryRefreshJob?.isActive != true) {
            startPairingDiscovery()
        }
        return true
    }

    /** Opening system Settings normally creates a new pairing dialog on a new port. */
    @Synchronized
    fun prepareInAppPairingSettings() {
        if (pairingInput != PairingInput.APP ||
            _state.value !in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE)) return
        clearPendingPairingEndpoint()
        _state.value = PairingState.DISCOVERING
        startPairingDiscovery()
        startEarlyConnectDiscovery()
    }

    @Synchronized
    fun openInAppPairing() {
        inAppPairingWindows += 1
        if (!isPreviouslyPaired) startDiscovery(PairingInput.APP)
    }

    /** Close unused in-app discovery after the last keypad leaves. A submitted code can finish. */
    @Synchronized
    fun closeInAppPairing() {
        inAppPairingWindows = (inAppPairingWindows - 1).coerceAtLeast(0)
        if (inAppPairingWindows == 0 && pairingInput == PairingInput.APP &&
            _state.value in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE)) stopDiscovery()
    }

    @Synchronized
    fun submitInAppPairingCode(code: String): Boolean {
        if (pairingInput != PairingInput.APP || !isPairingCode(code)) return false
        return requestPairing(code)
    }

    private fun isPairingCode(code: String): Boolean = code.length == 6 && code.all { it in '0'..'9' }

    private fun waitingForPairingEndpoint(): Boolean = pendingPairingEndpoints.isEmpty() &&
        (_state.value == PairingState.DISCOVERING || (_state.value == PairingState.PAIRING && queuedPairCode != null))

    private fun startPairingDiscovery() {
        pairingDiscoveryRefreshJob?.cancel()
        installPairingDiscovery()
        pairingDiscoveryRefreshJob = appScope.launch {
            repeat(6) {
                delay(PAIRING_DISCOVERY_REFRESH_MS)
                synchronized(this@AirModePairingManager) {
                    if (!waitingForPairingEndpoint()) return@launch
                    pairingDiscoveryGeneration.incrementAndGet()
                    pairingDiscovery?.stop()
                    pairingDiscovery = null
                }
                delay(PAIRING_DISCOVERY_RESTART_GAP_MS)
                synchronized(this@AirModePairingManager) {
                    if (!waitingForPairingEndpoint()) return@launch
                    installPairingDiscovery()
                }
            }
            synchronized(this@AirModePairingManager) {
                if (_state.value == PairingState.DISCOVERING) stopPairingDiscovery()
            }
        }
    }

    private fun stopPairingDiscovery() {
        pairingDiscoveryGeneration.incrementAndGet()
        pairingDiscoveryRefreshJob?.cancel()
        pairingDiscoveryRefreshJob = null
        pairingDiscovery?.stop()
        pairingDiscovery = null
    }

    private fun installPairingDiscovery() {
        val generation = pairingDiscoveryGeneration.incrementAndGet()
        pairingDiscovery?.stop()
        pairingDiscovery = AirMdnsDiscovery(
            context = context,
            appScope = appScope,
            serviceType = TLS_PAIRING_SERVICE,
            onResolved = { endpoints ->
                synchronized(this) {
                    if (!waitingForPairingEndpoint() || generation != pairingDiscoveryGeneration.get()) {
                        return@AirMdnsDiscovery
                    }
                    val queued = queuedPairCode
                    if (queued != null) {
                        doExecutePairing(endpoints, queued, rediscoverOnEndpointFailure = false)
                    } else {
                        pendingPairingEndpoints = endpoints
                        moveToAwaitingCode()
                    }
                }
            },
            onDiagnostic = { detail -> logPairingEvent("AIR pairing mDNS: $detail") },
            resolver = nsdResolver
        ).also { it.start() }
    }

    /** Gather the connection port while Settings is open. TCP starts only after pairing succeeds. */
    private fun startEarlyConnectDiscovery() {
        if (earlyConnectDiscovery != null || wifiTransportAvailable == false) return
        lateinit var discovery: AirMdnsDiscovery
        discovery = AirMdnsDiscovery(
            context, appScope, TLS_CONNECT_SERVICE,
            onResolved = { endpoints ->
                synchronized(this) {
                    if (earlyConnectDiscovery === discovery) earlyConnectEndpoints = endpoints
                }
            },
            onDiagnostic = { logPairingEvent("AIR early connection mDNS: $it") },
            resolver = nsdResolver,
            onLocalServiceLost = {
                synchronized(this) {
                    if (earlyConnectDiscovery === discovery) stopEarlyConnectDiscovery()
                }
            }
        )
        earlyConnectDiscovery = discovery
        discovery.start()
        earlyConnectTimeout = appScope.launch {
            delay(60_000L)
            synchronized(this@AirModePairingManager) {
                if (earlyConnectDiscovery === discovery) stopEarlyConnectDiscovery()
            }
        }
    }

    private fun stopEarlyConnectDiscovery() {
        earlyConnectTimeout?.cancel()
        earlyConnectTimeout = null
        earlyConnectDiscovery?.stop()
        earlyConnectDiscovery = null
        earlyConnectEndpoints = emptyList()
    }

    @Synchronized
    fun stopDiscovery() {
        if (_state.value !in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE, PairingState.PAIRING)) return
        clearPairingAttempt()
        stopEarlyConnectDiscovery()
        notificationController.cancel()
        _state.value = PairingState.IDLE
    }

    private fun clearPairingAttempt() {
        pairingAttemptGeneration.incrementAndGet()
        pairingClient?.runCatching { close() }
        pairingClient = null
        pairingTimeoutJob?.cancel()
        pairingTimeoutJob = null
        discoveryTimeoutJob?.cancel()
        discoveryTimeoutJob = null
        queuedPairCode = null
        clearPendingPairingEndpoint()
        stopPairingDiscovery()
    }

    fun reconnect(port: Int? = null): Boolean {
        if (port != null && port !in 1..65535) {
            _failure.value = AirPairingFailure.INVALID_DEBUG_PORT
            return false
        }
        if (port != null && isPreviouslyPaired && _state.value == PairingState.CONNECTING) {
            stopConnectAttempt()
            _state.value = PairingState.IDLE
        }
        if (!isPreviouslyPaired || _state.value != PairingState.IDLE) return false
        automaticReconnectSuspended = false
        if (!hasLocalAdbPort && !isWifiTransportAvailable()) {
            if (wifiTransportAvailable == false) _failure.value = AirPairingFailure.WIFI_UNAVAILABLE
            return false
        }
        _failure.value = null
        _state.value = PairingState.CONNECTING
        startConnectDiscovery(manualPort = port)
        return true
    }

    fun ensureConnectedIfPaired() {
        if (rootConnection.currentMethod != DeviceConnectionMethod.WIRELESS) return
        if (!isPreviouslyPaired || automaticReconnectSuspended) return
        if (isShellReady) {
            preparePersistenceIfNeeded()
        } else if (_state.value == PairingState.IDLE) reconnect()
    }

    @Synchronized
    fun onWifiNetworkChanged(trigger: String, wifiAvailable: Boolean) {
        wifiTransportAvailable = wifiAvailable
        stopEarlyConnectDiscovery()
        if (wifiAvailable && _state.value in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE, PairingState.PAIRING)) {
            startEarlyConnectDiscovery()
        }
        if (rootConnection.currentMethod != DeviceConnectionMethod.WIRELESS) return
        debugLogAppender.appendEvent(
            "AIR wifi_transport_changed(trigger=${trigger.take(40)}, available=$wifiAvailable, " +
                "state=${_state.value.name.lowercase()}, trust=${_pairingTrustState.value.name.lowercase()})"
        )
        if (!isPreviouslyPaired) return
        // The classic local listener is independent of wireless debugging and its network callbacks.
        if (activeEndpoint?.source == LOCAL_PORT_SOURCE) return
        stopConnectAttempt()
        markShellDown(
            "AIR WiFi transport changed: trigger=${trigger.take(40)} available=$wifiAvailable",
            scheduleReconnect = false
        )
        if (hasLocalAdbPort || wifiAvailable) {
            _failure.value = null
            scheduleReconnectIfPaired(delayMs = 0)
        } else _failure.value = AirPairingFailure.WIFI_UNAVAILABLE
    }

    fun hasSecureSettingsPermission(): Boolean =
        context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    private fun isWifiTransportAvailable(): Boolean = wifiTransportAvailable == true

    /** Android 17 can report 0 to apps whatever the switch is, so 0 there means unknown. */
    fun isWirelessDebuggingEnabled(): Boolean? = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled") == 1
    }.getOrNull()?.takeIf { it || android.os.Build.VERSION.SDK_INT < DEBUG_SETTINGS_MASKED_SDK }

    /**
     * 首次 ADB 连通后已经授予 WRITE_SECURE_SETTINGS；以后 App/保活服务可以在本机恢复无线调试。
     * 这里只恢复开关，不伪造端口：设备重启后的动态端口仍由 Settings/mDNS 发现。
     */
    fun ensureWirelessDebuggingEnabled(): Boolean {
        if (!isPreviouslyPaired || !isWifiTransportAvailable() || !hasSecureSettingsPermission() ||
            activeEndpoint?.source == LOCAL_PORT_SOURCE) return false
        if (isWirelessDebuggingEnabled() == true) return true
        return runCatching {
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
        }.getOrDefault(false)
    }

    @Synchronized
    fun requestPairingFromNotification(
        session: String?,
        input: String?,
        hasResults: Boolean
    ) {
        fun record(result: String) = logPairingEvent(
            "AIR pairing notification input: result=$result " +
                "has_results=$hasResults input_length=${input?.length ?: -1} " +
                "system_locales=${LocaleManagerCompat.getSystemLocales(context).toLanguageTags()} " +
                "app_locales=${ContextCompat.getContextForLanguage(context).resources.configuration.locales.toLanguageTags()} " +
                "sdk=${android.os.Build.VERSION.SDK_INT}"
        )
        if (pairingInput != PairingInput.NOTIFICATION || session == null ||
            session != notificationController.currentPairingSession()) {
            record("stale_session")
            return
        }
        if (_state.value in setOf(PairingState.PAIRING, PairingState.CONNECTING, PairingState.CONNECTED)) {
            record("already_in_progress")
            return
        }
        val code = input?.trim()
        val failure = when {
            input == null -> AirPairingFailure.NOTIFICATION_INPUT_MISSING
            code == null || !isPairingCode(code) -> AirPairingFailure.INVALID_PAIRING_CODE
            else -> null
        }
        if (failure != null) {
            record(if (!hasResults) "missing_results" else if (input == null) "missing_field" else "invalid_input")
            _failure.value = failure
            notificationController.cancel()
            showPairingCodeNotification(alert = true)
            return
        }
        if (_state.value == PairingState.IDLE && !isPreviouslyPaired) {
            automaticReconnectSuspended = false
            stopConnectAttempt()
            _state.value = PairingState.DISCOVERING
            record("session_restored")
        } else {
            record("received")
        }
        requestPairing(checkNotNull(code))
    }

    private fun requestPairing(code: String): Boolean {
        if (_state.value !in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE)) return false
        _failure.value = null
        startEarlyConnectDiscovery()
        val endpoints = pendingPairingEndpoints
        if (endpoints.isNotEmpty()) {
            doExecutePairing(endpoints, code, rediscoverOnEndpointFailure = true)
        } else {
            waitForPairingService(code)
        }
        return true
    }

    private fun waitForPairingService(code: String) {
        queuedPairCode = code
        clearPendingPairingEndpoint()
        _state.value = PairingState.PAIRING
        if (pairingInput == PairingInput.NOTIFICATION) {
            runCatching { notificationController.showPairingWaitingForService() }
        }
        val generation = pairingAttemptGeneration.get()
        discoveryTimeoutJob?.cancel()
        discoveryTimeoutJob = appScope.launch {
            delay(35_000L)
            synchronized(this@AirModePairingManager) {
                if (pairingAttemptGeneration.get() == generation && queuedPairCode != null) {
                    resumePairingDiscovery(AirPairingFailure.PAIRING_SERVICE_NOT_FOUND,
                        "AIR pairing endpoint discovery timed out after code submission")
                }
            }
        }
        startPairingDiscovery()
    }

    private fun moveToAwaitingCode() {
        if (pairingInput == PairingInput.NOTIFICATION && !showPairingCodeNotification(alert = true)) return
        stopPairingDiscovery()
        _state.value = PairingState.AWAITING_CODE
    }

    private fun showPairingCodeNotification(alert: Boolean): Boolean {
        val postResult = notificationController.showPairingRequest(_failure.value, alert = alert)
        if (postResult.posted) {
            return true
        } else {
            _failure.value = pairingNotificationFailure(postResult.availability)
            logPairingEvent(
                "AIR pairing code notification unavailable: ${postResult.availability.name.lowercase()} " +
                    postResult.detail.take(160)
            )
            stopDiscovery()
            return false
        }
    }

    @Synchronized
    fun refreshPairingNotificationIfAwaiting(): Boolean {
        if (pairingInput != PairingInput.NOTIFICATION) return false
        if (_state.value !in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE) || queuedPairCode != null) return false
        // Discovery can remain active after rejection or an invalid code. Restore RemoteInput
        // immediately without requiring another settings navigation or reusing a stale endpoint.
        return showPairingCodeNotification(alert = false)
    }

    private fun pairingNotificationFailure(
        availability: AirPairingNotificationAvailability
    ): AirPairingFailure = when (availability) {
            AirPairingNotificationAvailability.PERMISSION_REQUIRED ->
                AirPairingFailure.NOTIFICATION_PERMISSION_REQUIRED
            AirPairingNotificationAvailability.APP_NOTIFICATIONS_DISABLED ->
                AirPairingFailure.APP_NOTIFICATIONS_DISABLED
            AirPairingNotificationAvailability.CHANNEL_DISABLED ->
                AirPairingFailure.NOTIFICATION_CHANNEL_DISABLED
            AirPairingNotificationAvailability.POST_FAILED,
            AirPairingNotificationAvailability.AVAILABLE ->
                AirPairingFailure.NOTIFICATION_POST_FAILED
        }

    /** Includes recent state transitions, with pairing codes and credentials held outside the log. */
    fun pairingDiagnostic(): String = synchronized(pairingEvents) {
        ("Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})" +
            " | state=${_state.value} | trust=${_pairingTrustState.value} | failure=${_failure.value}" +
            " | wireless=${isWirelessDebuggingEnabled()}") + "\n" + pairingEvents.joinToString("\n")
    }

    private fun logPairingEvent(event: String) {
        val diagnostic = "$event [state=${_state.value} trust=${_pairingTrustState.value} " +
            "failure=${_failure.value} wifi=$wifiTransportAvailable]"
        synchronized(pairingEvents) {
            if (pairingEvents.size >= 32) pairingEvents.removeFirst()
            pairingEvents.addLast(diagnostic)
        }
        debugLogAppender.appendEvent(diagnostic)
        debugLogAppender.appendPersistentEvent("air-pairing", diagnostic)
    }

    private fun clearPendingPairingEndpoint() {
        pendingPairingEndpoints = emptyList()
    }

    private fun resumePairingDiscovery(failure: AirPairingFailure, diagnostic: String) {
        clearPairingAttempt()
        _failure.value = failure
        _state.value = PairingState.DISCOVERING
        logPairingEvent(diagnostic)
        if (pairingInput == PairingInput.NOTIFICATION) showPairingCodeNotification(alert = true)
        if (_state.value == PairingState.DISCOVERING) startPairingDiscovery()
    }

    private fun doExecutePairing(endpoints: List<InetSocketAddress>, code: String, rediscoverOnEndpointFailure: Boolean) {
        clearPairingAttempt()
        val generation = pairingAttemptGeneration.get()
        _failure.value = null
        _state.value = PairingState.PAIRING
        if (pairingInput == PairingInput.NOTIFICATION) runCatching { notificationController.showPairingSubmitted() }
        pairingTimeoutJob = appScope.launch {
            delay(20_000L)
            synchronized(this@AirModePairingManager) {
                if (pairingAttemptGeneration.get() == generation) {
                    resumePairingDiscovery(AirPairingFailure.PAIRING_TIMEOUT, "AIR pairing protocol timed out")
                }
            }
        }
        appScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val adbKey = loadOrCreateAdbKey(replaceInvalidKey = true)
                var endpointError: PairingEndpointException? = null
                for (endpoint in endpoints) {
                    val host = checkNotNull(endpoint.address.hostAddress)
                    val port = endpoint.port
                    val client = AirPairingClient(host, port, code, adbKey)
                    synchronized(this@AirModePairingManager) {
                        if (pairingAttemptGeneration.get() != generation) {
                            client.close()
                            return@launch
                        }
                        pairingClient = client
                    }
                    try {
                        logPairingEvent("AIR pairing protocol started address=${endpoint.address.localAdbAddressKind()} port=$port")
                        return@runCatching client.pair()
                    } catch (error: PairingEndpointException) {
                        endpointError = error
                    }
                }
                throw checkNotNull(endpointError)
            }
            synchronized(this@AirModePairingManager) {
                if (pairingAttemptGeneration.get() != generation) return@launch
                clearPairingAttempt()
                val error = result.exceptionOrNull()
                when {
                    result.getOrNull() == true -> {
                        markPairingTrusted()
                        if (pairingInput == PairingInput.NOTIFICATION) {
                            runCatching { notificationController.showPairingConnecting() }
                        }
                        val advertised = earlyConnectEndpoints
                        stopEarlyConnectDiscovery()
                        _state.value = PairingState.CONNECTING
                        startConnectDiscovery(earlyEndpoints = advertised, justPaired = true)
                    }
                    error is PairingEndpointException && rediscoverOnEndpointFailure -> waitForPairingService(code)
                    error is InvalidAdbPrivateKeyException -> resumePairingDiscovery(
                        AirPairingFailure.ADB_KEY_UNAVAILABLE, "AIR pairing key unavailable: ${error.diagnostic}")
                    error != null -> resumePairingDiscovery(
                        AirPairingFailure.PAIRING_CONNECTION_FAILED, "AIR pairing failed: ${error.javaClass.simpleName}")
                    else -> resumePairingDiscovery(AirPairingFailure.PAIRING_REJECTED, "AIR pairing code rejected")
                }
            }
        }
    }

    private fun getAdbWifiPort(): Int? = runCatching {
        android.provider.Settings.Global.getString(context.contentResolver, "adb_wifi_port")
            ?.toIntOrNull()?.takeIf { it > 0 }
    }.getOrNull()

    private fun isConnectionBlockedByPairingRequirement(): Boolean =
        !isPreviouslyPaired || _state.value in setOf(
            PairingState.DISCOVERING,
            PairingState.AWAITING_CODE,
            PairingState.PAIRING
        )

    private fun failConnection(
        connection: AirAdbClient?,
        failure: AirPairingFailure,
        diagnostic: String
    ) {
        markShellDown(diagnostic, connection, scheduleReconnect = false)
        _failure.value = failure
        logPairingEvent(diagnostic)
        runCatching { notificationController.showConnectionFailure(failure) }
    }

    private fun markPairingRequired(connection: AirAdbClient?, diagnostic: String) {
        reconnectJob?.cancel()
        reconnectJob = null
        connectScanJob?.cancel()
        connectScanJob = null
        connectDiscovery?.stop()
        connectDiscovery = null
        markShellDown(diagnostic, connection, scheduleReconnect = false)
        prefs.edit()
            .remove(KEY_AIR_PAIRED)
            .putBoolean(KEY_AIR_PAIRING_REQUIRED, true)
            .apply()
        _pairingTrustState.value = PairingTrustState.PAIRING_REQUIRED
        _failure.value = AirPairingFailure.PAIRING_REQUIRED
        logPairingEvent("AIR pairing authorization rejected; explicit re-pairing required")
        runCatching { notificationController.showPairingRequired() }
    }

    private fun markPairingTrusted(connectPort: Int? = null) {
        val editor = prefs.edit()
            .putBoolean(KEY_AIR_PAIRED, true)
            .remove(KEY_AIR_PAIRING_REQUIRED)
        if (connectPort != null) editor.putInt("air_last_connect_port", connectPort)
        editor.apply()
        _pairingTrustState.value = PairingTrustState.PAIRED
    }

    fun notifyPairingRequiredIfNeeded(): Boolean {
        if (rootConnection.currentMethod != DeviceConnectionMethod.WIRELESS) return false
        if (!isPairingRequired) return false
        runCatching { notificationController.showPairingRequired() }
        return true
    }

    private fun markShellReady(probeOutput: String) {
        shellHealthState = ShellHealthState.READY
        lastShellFailure = ""
        lastShellCheckedAtMs = System.currentTimeMillis()
        lastShellProbeOutput = probeOutput.take(800)
    }

    private fun stopConnectAttempt() {
        connectAttemptGeneration.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        connectScanJob?.cancel()
        connectScanJob = null
        connectDiscovery?.stop()
        connectDiscovery = null
    }

    private fun markShellDown(
        message: String,
        connection: AirAdbClient? = activeConnection,
        scheduleReconnect: Boolean = true
    ) {
        if (connection != null && activeConnection != null && connection !== activeConnection) {
            connection.runCatching { close() }
            return
        }
        shellHealthState = ShellHealthState.DOWN
        lastShellFailure = message.take(240)
        lastShellCheckedAtMs = System.currentTimeMillis()
        lastShellProbeOutput = ""
        activeConnection?.runCatching { close() }
        if (connection !== activeConnection) {
            connection?.runCatching { close() }
        }
        activeConnection = null
        activeEndpoint = null
        _state.value = PairingState.IDLE
        if (scheduleReconnect) scheduleReconnectIfPaired()
    }

    private fun scheduleReconnectIfPaired(delayMs: Long = RECONNECT_DELAY_MS) {
        if (!isPreviouslyPaired || automaticReconnectSuspended || (!hasLocalAdbPort && !isWifiTransportAvailable()) || reconnectJob?.isActive == true) return
        reconnectJob = appScope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (_state.value != PairingState.IDLE || !isPreviouslyPaired || automaticReconnectSuspended) return@launch
            _state.value = PairingState.CONNECTING
            startConnectDiscovery()
        }
    }

    private fun preparePersistenceIfNeeded() {
        if (!_persistenceEnabled.value || activeEndpoint?.source == LOCAL_PORT_SOURCE ||
            !isWifiTransportAvailable() || isUsbDebuggingEnabled() != true || persistenceJob?.isActive == true) return
        persistenceJob = appScope.launch(Dispatchers.IO) {
            connectionMutex.withLock {
                val connection = activeConnection ?: return@withLock
                val endpoint = activeEndpoint ?: return@withLock
                if (endpoint.source == LOCAL_PORT_SOURCE) return@withLock
                val switched = runCatching { openLocalListener(connection) }
                if (switched.isFailure) {
                    logPairingEvent("AIR local_tcpip setup_failed: ${switched.exceptionOrNull()?.javaClass?.simpleName}")
                    markShellDown("AIR local TCP listener setup failed")
                } else if (switched.getOrDefault(false)) {
                    markShellDown("AIR adbd restarting for local TCP listener", scheduleReconnect = false)
                    scheduleReconnectIfPaired(delayMs = 0)
                }
            }
        }
    }

    private fun chooseLocalPort(): Int {
        val random = SecureRandom()
        repeat(32) {
            val candidate = 49152 + random.nextInt(16384)
            if (runCatching {
                ServerSocket().use { it.bind(InetSocketAddress(LOCAL_ADB_HOST, candidate)) }
            }.isSuccess) return candidate
        }
        error("No available high TCP port")
    }

    /** Called with the connection lock. A busy task defers this mutation without blocking recovery. */
    private suspend fun openLocalListener(connection: AirAdbClient): Boolean {
        if (!_persistenceEnabled.value || !isWifiTransportAvailable() || isUsbDebuggingEnabled() != true) return false
        return lifecycleGate.tryWhileIdle {
            withContext(NonCancellable) {
                if (!_persistenceEnabled.value || automaticReconnectSuspended || !isWifiTransportAvailable() ||
                    isUsbDebuggingEnabled() != true) return@withContext false
                val port = savedLocalPort() ?: chooseLocalPort().also {
                    check(bootCount() >= 0) { "Cannot identify the current boot" }
                    check(prefs.edit().putInt(KEY_LOCAL_PORT, it).putInt(KEY_LOCAL_PORT_BOOT, bootCount()).commit())
                }
                val current = connection.shell("getprop service.adb.tcp.port").trim().toIntOrNull()
                if (current == port) return@withContext true
                _state.value = PairingState.CONNECTING
                // Persist before the command: adbd can restart before it returns a response.
                logPairingEvent("AIR local_tcpip opening port=$port boot=${bootCount()}")
                val response = runCatching { connection.restartTcpip(port) }
                logPairingEvent("AIR local_tcpip open_response port=$port response=${response.getOrNull()?.take(160)} error=${response.exceptionOrNull()?.javaClass?.simpleName}")
                // Keep task admission closed while the asynchronous daemon restart settles.
                repeat(3) {
                    delay(1_000)
                    val probe = AirAdbClient(LOCAL_ADB_HOST, port, loadOrCreateAdbKey(), true)
                    try {
                        probe.connect()
                        check(probe.shell("getprop service.adb.tcp.port").trim() == port.toString())
                        recordLocalAttempt(port, "opened", probe)
                        return@withContext true
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        recordLocalAttempt(port, "open_probe_failed:${error.javaClass.simpleName}:${error.message.orEmpty().take(120)}")
                    } finally { probe.close() }
                }
                true
            }
        } ?: false
    }

    /** Checks a cached socket before recovery; CONNECTED alone cannot detect an adbd restart. */
    fun probeConnection() {
        if (automaticReconnectSuspended) return
        if (!isShellReady) { ensureConnectedIfPaired(); return }
        val output = shell(AIR_HEALTH_CHECK_COMMAND, 3_000)
        if (!output.contains(AIR_HEALTH_CHECK_MARKER) && isShellReady) markShellDown("AIR recovery probe failed")
    }

    private suspend fun doConnect(host: String, port: Int, source: String, generation: Long): Unit = connectionMutex.withLock {
        currentCoroutineContext().ensureActive()
        check(generation == connectAttemptGeneration.get() && !automaticReconnectSuspended && !isConnectionBlockedByPairingRequirement()) {
            "ADB pairing authorization must be restored before reconnecting"
        }
        if (isShellReady) {
            return
        }
        val adbKey = loadOrCreateAdbKey()
        activeConnection?.runCatching { close() }
        activeConnection = null
        activeEndpoint = null
        val endpoint = ActiveAirEndpoint(host = host, port = port, source = source)
        val local = source == LOCAL_PORT_SOURCE
        val connection = AirAdbClient(host, port, adbKey, allowUserAuthorization = local, requireTls = !local)
        try {
            connection.connect()
            currentCoroutineContext().ensureActive()
            val healthOutput = runCatching {
                connection.shell(AIR_HEALTH_CHECK_COMMAND)
            }.getOrElse { error ->
                failConnection(
                    connection,
                    AirPairingFailure.ADB_HEALTH_CHECK_FAILED,
                    "ADB health check failed: ${error::class.java.simpleName}: ${error.message.orEmpty().take(120)}"
                )
                throw error
            }
            if (!healthOutput.contains(AIR_HEALTH_CHECK_MARKER)) {
                failConnection(
                    connection,
                    AirPairingFailure.ADB_HEALTH_RESPONSE_MISSING,
                    "ADB health check did not return the ready marker"
                )
                throw IllegalStateException("ADB health check did not return ready marker")
            }
            val identityOutput = runCatching {
                connection.shell("id")
            }.getOrElse { error ->
                failConnection(
                    connection,
                    AirPairingFailure.ADB_IDENTITY_CHECK_FAILED,
                    "ADB shell identity check failed: ${error::class.java.simpleName}: ${error.message.orEmpty().take(120)}"
                )
                throw error
            }
            if (!identityOutput.startsWith("uid=2000(") || !identityOutput.contains("gid=2000(")) {
                failConnection(connection, AirPairingFailure.ADB_WRONG_IDENTITY, "ADB did not start as Android shell")
                throw IllegalStateException("ADB shell identity required")
            }
            val packageName = context.packageName
            val permissionOutput = runCatching {
                connection.shell("pm grant $packageName android.permission.WRITE_SECURE_SETTINGS")
                connection.shell(
                    "cmd package check-permission android.permission.WRITE_SECURE_SETTINGS $packageName 0"
                )
            }.getOrDefault("")
            if (permissionOutput.contains("granted", ignoreCase = true) || hasSecureSettingsPermission()) {
                prefs.edit().putBoolean("air_secure_settings_granted", true).apply()
            }
            currentCoroutineContext().ensureActive()
            check(generation == connectAttemptGeneration.get()) { "ADB connection attempt was superseded" }
            if (!local) prefs.edit().putInt("air_last_connect_port", port).apply()
            if (!local && openLocalListener(connection)) {
                connection.close()
                markShellDown("AIR adbd restarting for local TCP listener", scheduleReconnect = false)
                scheduleReconnectIfPaired(delayMs = RECONNECT_DELAY_MS)
                return
            }
            currentCoroutineContext().ensureActive()
            check(generation == connectAttemptGeneration.get()) { "ADB connection attempt was superseded" }
            if (local) recordLocalAttempt(port, "connected", connection)
            activeConnection = connection
            activeEndpoint = ActiveAirEndpoint(
                host = endpoint.host,
                port = endpoint.port,
                source = endpoint.source,
                endpointId = endpoint.endpointId
            )
            shellSessionGeneration += 1L
            markShellReady("$healthOutput\n$identityOutput")
            connectDiscovery?.stop()
            connectDiscovery = null
            // Keep TLS bootstrap candidates separate from the opt-in classic TCP listener.
            markPairingTrusted(connectPort = port.takeUnless { local })
            pairingTimeoutJob?.cancel()
            pairingTimeoutJob = null
            _failure.value = null
            _state.value = PairingState.CONNECTED
            runCatching { notificationController.showPairingSucceeded() }
        } finally {
            if (activeConnection !== connection) connection.close()
        }
    }

    private fun startConnectDiscovery(
        manualPort: Int? = null,
        earlyEndpoints: List<InetSocketAddress> = emptyList(),
        justPaired: Boolean = false
    ) {
        if (isConnectionBlockedByPairingRequirement() || automaticReconnectSuspended) return
        val generation = connectAttemptGeneration.incrementAndGet()
        connectScanJob?.cancel()
        connectDiscovery?.stop()
        connectDiscovery = null
        connectScanJob = appScope.launch(Dispatchers.IO) {
            fun isCurrent() = generation == connectAttemptGeneration.get() &&
                _state.value == PairingState.CONNECTING &&
                !isConnectionBlockedByPairingRequirement() && !automaticReconnectSuspended

            var rejectedCurrentEndpoint = false
            suspend fun tryEndpoint(host: String, port: Int, source: String, confirmed: Boolean = false): Boolean {
                if (!isCurrent()) return false
                var retryAuthorization = confirmed && justPaired
                while (true) {
                    currentCoroutineContext().ensureActive()
                    try {
                        doConnect(host, port, source, generation)
                        return isShellReady
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        val rejected = confirmed && AirAdbConnectionFailurePolicy.requiresPairing(error)
                        if (rejected && retryAuthorization) {
                            retryAuthorization = false
                            delay(650L)
                            if (!isCurrent()) return false
                            continue
                        }
                        if (rejected) rejectedCurrentEndpoint = true
                        logPairingEvent("AIR connect attempt failed: source=$source port=$port reason=${error.javaClass.simpleName}")
                        return false
                    }
                }
            }

            try {
                val localPort = savedLocalPort()?.takeIf { _persistenceEnabled.value }
                if (localPort != null && tryEndpoint(LOCAL_ADB_HOST, localPort, LOCAL_PORT_SOURCE)) return@launch
                if (!isCurrent()) return@launch
                if (!isWifiTransportAvailable()) {
                    _state.value = PairingState.IDLE
                    _failure.value = if (localPort != null) AirPairingFailure.LOCAL_ADB_CONNECTION_FAILED else AirPairingFailure.WIFI_UNAVAILABLE
                    scheduleReconnectIfPaired(CONNECT_RETRY_DELAY_MS)
                    return@launch
                }

                // Only the bootstrap path restores wireless debugging. Local reconnect never needs it.
                ensureWirelessDebuggingEnabled()
                val settingsPort = getAdbWifiPort()
                val ports = (listOfNotNull(manualPort) + AirAdbPortPolicy.connectPorts(
                    lastPort = prefs.getInt("air_last_connect_port", -1).takeIf { it in 1..65535 },
                    settingsPort = settingsPort
                )).distinct()
                val advertised = Channel<List<InetSocketAddress>>(Channel.CONFLATED)
                synchronized(this@AirModePairingManager) {
                    if (!isCurrent()) return@launch
                    connectDiscovery = AirMdnsDiscovery(
                        context, appScope, TLS_CONNECT_SERVICE,
                        onResolved = { advertised.trySend(it) },
                        onDiagnostic = { logPairingEvent("AIR connection mDNS: $it") },
                        resolver = nsdResolver
                    ).also { it.start() }
                }
                for (port in ports) {
                    val confirmed = port == manualPort || port == settingsPort
                    val source = if (port == manualPort) "manual" else "known_port"
                    val hosts = (listOf(LOCAL_ADB_HOST) + localWifiAddresses(context).mapNotNull { it.hostAddress }).distinct()
                    for (host in hosts) if (tryEndpoint(host, port, source, confirmed)) return@launch
                }
                for (endpoint in earlyEndpoints) {
                    val host = endpoint.address.hostAddress ?: continue
                    if (tryEndpoint(host, endpoint.port, "pairing_mdns")) return@launch
                }
                if (!isCurrent()) return@launch
                val endpoints = withTimeoutOrNull(20_000L) { advertised.receive() }.orEmpty()
                val foundEndpoint = ports.isNotEmpty() || earlyEndpoints.isNotEmpty() || endpoints.isNotEmpty()
                for (endpoint in endpoints) {
                    val host = endpoint.address.hostAddress ?: continue
                    if (tryEndpoint(host, endpoint.port, "mdns", confirmed = true)) return@launch
                }
                synchronized(this@AirModePairingManager) {
                    if (!isCurrent()) return@launch
                    if (rejectedCurrentEndpoint) {
                        markPairingRequired(null, "AIR current wireless endpoint rejected authorization")
                    } else {
                        val failure = if (foundEndpoint) AirPairingFailure.ADB_CONNECTION_FAILED else AirPairingFailure.ADB_ENDPOINT_NOT_FOUND
                        _failure.value = failure
                        _state.value = PairingState.IDLE
                        logPairingEvent("AIR connect discovery ended: failure=$failure")
                        runCatching { notificationController.showConnectionFailure(failure) }
                        scheduleReconnectIfPaired(CONNECT_RETRY_DELAY_MS)
                    }
                }
            } finally {
                synchronized(this@AirModePairingManager) {
                    if (generation == connectAttemptGeneration.get()) {
                        connectDiscovery?.stop()
                        connectDiscovery = null
                    }
                }
            }
        }
    }

    fun shell(command: String, service: String = "shell"): String {
        val conn = activeConnection ?: run {
            markShellDown("AIR shell disconnected: no active ADB connection")
            return "[AIR_DISCONNECTED]"
        }
        return runCatching { conn.shell(command, service) }
            .getOrElse {
                val message = "AIR shell error: ${it.message.orEmpty().ifBlank { it::class.java.simpleName }}"
                markShellDown(message, conn)
                "[AIR_ERROR] ${it.message}"
            }
    }

    /**
     * 带硬超时的 shell：ADB over TLS 的 socket 读在弱网/异常页（如反爬验证页）下可能长时间阻塞，
     * 截图等对时延敏感的调用用此版本兜底，超时返回 [AIR_TIMEOUT]，避免整个执行循环被一次截图挂死几十秒。
     */
    fun shell(command: String, timeoutMs: Long, service: String = "shell"): String {
        if (timeoutMs <= 0) return shell(command, service)
        val conn = activeConnection ?: run {
            markShellDown("AIR shell disconnected: no active ADB connection")
            return "[AIR_DISCONNECTED]"
        }
        val future = shellTimeoutExecutor.submit<String> { conn.shell(command, service) }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            markShellDown("AIR shell timeout after ${timeoutMs}ms", conn)
            "[AIR_TIMEOUT] shell exceeded ${timeoutMs}ms"
        } catch (e: Exception) {
            markShellDown("AIR shell error: ${e.cause?.message ?: e.message}", conn)
            "[AIR_ERROR] ${e.cause?.message ?: e.message}"
        }
    }

    @Synchronized
    fun disconnect() {
        automaticReconnectSuspended = true
        clearPairingAttempt()
        stopEarlyConnectDiscovery()
        stopConnectAttempt()
        markShellDown("AIR bridge disconnected", scheduleReconnect = false)
        notificationController.cancel()
    }

    private fun resetPairing() {
        disconnect()
        prefs.edit()
            .remove(KEY_AIR_PAIRED)
            .remove(KEY_AIR_PAIRING_REQUIRED)
            .remove("air_secure_settings_granted")
            .remove("air_last_connect_port")
            .apply()
        privateKeyFile().delete()
        publicKeyFile().delete()
        _pairingTrustState.value = PairingTrustState.UNPAIRED
        _failure.value = null
    }

    @Synchronized
    fun startRequiredPairing(input: PairingInput = PairingInput.NOTIFICATION): Boolean {
        if (!isPairingRequired) return false
        disconnect()
        return startDiscovery(input)
    }
}
