// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.air

import android.content.Context
import com.droidance.core.device.agent.device.DeviceConnectionMethod
import com.droidance.core.device.agent.device.RootConnectionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Reuses an existing classic ADB listener on loopback, independently of wireless pairing. */
@Singleton
class NetworkAdb @Inject constructor(
    @ApplicationContext private val context: Context,
    private val selection: RootConnectionManager,
    private val nsdResolver: AirNsdResolver
) {
    sealed interface Result {
        data object Ready : Result
        data class NeedsAuthorization(val port: Int) : Result
        data object Unavailable : Result
        data object WrongIdentity : Result
        data object KeyUnavailable : Result
        data object StartFailed : Result
    }

    private val prefs = context.getSharedPreferences("droidance_network_adb", Context.MODE_PRIVATE)
    val savedPort: Int? get() = validPort(prefs.getInt("port", 0))
    private val connections = Mutex()
    private val active = AtomicReference<Session?>()
    val isReady: Boolean get() = active.get()?.ready == true
    private val shellExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "network-adb-shell").apply { isDaemon = true }
    }

    private class Session(val client: AirAdbClient) {
        @Volatile var ready = true
            private set

        fun close() {
            ready = false
            client.close()
        }
    }

    /**
     * A verified session stays open during [start]. Commit it only when the caller has
     * switched successfully, otherwise restore the previous session.
     */
    inner class VerifiedConnection internal constructor(private val port: Int, client: AirAdbClient) {
        private val session = Session(client)
        internal var accepted = false
            private set

        fun activate(start: () -> Boolean): Boolean {
            val previous = active.getAndSet(session)
            try {
                if (!start() || active.get() != session || !session.ready) return false
                prefs.edit().putInt("port", port).apply()
                accepted = true
                return true
            } finally {
                if (accepted) previous?.close()
                else if (!active.compareAndSet(session, previous)) previous?.close()
            }
        }
    }

    /** Public-key submission requires an explicit action directed at one port. */
    suspend fun connect(
        port: Int? = null,
        allowAuthorization: Boolean = false,
        onVerified: suspend (VerifiedConnection) -> Unit
    ): Result = withContext(Dispatchers.IO) {
        require(port == null || validPort(port) != null)
        require(!allowAuthorization || port != null)
        connections.withLock {
            val key = runCatching {
                AirAdbKey.loadOrCreate(File(context.filesDir, "network_adb_key"), File(context.filesDir, "network_adb_key.pub"))
            }.getOrElse { return@withLock Result.KeyUnavailable }

            suspend fun tryPort(candidate: Int): Result {
                ensureActive()
                val client = AirAdbClient("127.0.0.1", candidate, key, allowAuthorization, classicOnly = true)
                val verified = VerifiedConnection(candidate, client)
                try {
                    try {
                        client.connect()
                        val identity = client.shell("id -u; id -g").trim().lines()
                        if (identity != listOf("2000", "2000")) return Result.WrongIdentity
                    } catch (_: AirAdbAuthorizationException) {
                        return Result.NeedsAuthorization(candidate)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        return Result.Unavailable
                    }
                    ensureActive()
                    onVerified(verified)
                    return if (verified.accepted) Result.Ready else Result.StartFailed
                } finally {
                    if (!verified.accepted) client.close()
                }
            }

            if (port != null) return@withLock tryPort(port)
            val candidates = listOfNotNull(savedPort, systemPort("service.adb.tcp.port"),
                systemPort("persist.adb.tcp.port"), 5555).distinct()
            var failure: Result = Result.Unavailable
            for (candidate in candidates) {
                when (val result = tryPort(candidate)) {
                    Result.Ready, Result.StartFailed -> return@withLock result
                    is Result.NeedsAuthorization -> if (failure !is Result.NeedsAuthorization) failure = result
                    Result.WrongIdentity -> if (failure == Result.Unavailable) failure = result
                    else -> Unit
                }
            }
            if (failure is Result.NeedsAuthorization) return@withLock failure
            val advertised = discoverPort()?.takeUnless { it in candidates } ?: return@withLock failure
            val discovered = tryPort(advertised)
            if (discovered == Result.Unavailable) failure else discovered
        }
    }

    suspend fun reconnectIfSelected() {
        if (selection.currentMethod != DeviceConnectionMethod.NETWORK || isReady) return
        val port = savedPort ?: return
        connect(port) { verified ->
            if (!isReady && selection.currentMethod == DeviceConnectionMethod.NETWORK) {
                verified.activate { selection.currentMethod == DeviceConnectionMethod.NETWORK }
            }
        }
    }

    fun shell(command: String, timeoutMs: Long, service: String): String {
        val session = active.get()?.takeIf { it.ready } ?: return "[NETWORK_ADB_DISCONNECTED]"
        val result = shellExecutor.submit<String> { session.client.shell(command, service) }
        return try {
            result.get(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            session.close()
            result.cancel(true)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            if (error is TimeoutException) "[NETWORK_ADB_TIMEOUT]" else "[NETWORK_ADB_ERROR]"
        }
    }

    fun disconnect() {
        active.getAndSet(null)?.close()
    }

    private fun systemPort(property: String): Int? = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", property).start()
        try {
            if (!process.waitFor(1, TimeUnit.SECONDS)) null
            else process.inputStream.bufferedReader().use { validPort(it.readText().trim().toIntOrNull()) }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrNull()

    private suspend fun discoverPort(): Int? = coroutineScope {
        val found = CompletableDeferred<Int>()
        val discovery = AirMdnsDiscovery(context, this, "_adb._tcp",
            onResolved = { endpoints -> found.complete(endpoints.first().port) },
            loopbackOnly = true, resolver = nsdResolver)
        try {
            discovery.start()
            withTimeoutOrNull(2_500L) { found.await() }
        } finally {
            discovery.stop()
        }
    }

    private fun validPort(port: Int?): Int? = port?.takeIf { it in 1..65535 }
}
