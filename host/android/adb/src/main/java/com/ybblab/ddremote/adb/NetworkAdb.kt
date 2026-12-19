// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.adb

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Connects to an already-open classic ADB listener on this phone. Never changes adbd. */
class NetworkAdb(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") scope: CoroutineScope,
    private val log: PairingLog
) {
    sealed interface Result {
        data class Ready(val port: Int) : Result
        data class NeedsAuthorization(val port: Int) : Result
        data object Unavailable : Result
        data object WrongIdentity : Result
    }

    private val prefs = context.getSharedPreferences("ddremote_network_adb", Context.MODE_PRIVATE)
    private val _savedPort = MutableStateFlow(prefs.getInt("port", 0).takeIf { it in 1..65535 })
    val savedPort = _savedPort.asStateFlow()
    private val mutex = Mutex()

    fun rememberPort(port: Int) {
        require(port in 1..65535)
        prefs.edit().putInt("port", port).apply()
        _savedPort.value = port
    }

    /**
     * Only an explicit action can submit the public key for a system prompt, and only to a
     * particular port. Automatic attempts sign the challenge with the dedicated network ADB key.
     */
    suspend fun use(
        port: Int? = null,
        allowAuthorization: Boolean = false,
        onShell: (AirAdbClient) -> Unit = {}
    ): Result = withContext(Dispatchers.IO) {
        require(port == null || port in 1..65535)
        require(!allowAuthorization || port != null)
        mutex.withLock {
            val key = AirAdbKey.loadOrCreateNetworkKey(context.filesDir)
            val tried = mutableSetOf<Int>()
            var failure: Result = Result.Unavailable
            fun tryPort(candidate: Int): Result? {
                if (!tried.add(candidate)) return null
                val client = AirAdbClient("127.0.0.1", candidate, key, allowAuthorization, legacyOnly = true)
                client.use {
                    try {
                        it.connect()
                        if (it.shell("id -u").trim() != "2000") return Result.WrongIdentity
                    } catch (error: AirAdbAuthorizationException) {
                        return Result.NeedsAuthorization(candidate)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        log.event("network ADB port $candidate unavailable: ${error.javaClass.simpleName}")
                        return Result.Unavailable
                    }
                    ensureActive()
                    log.event("network ADB verified shell port=$candidate")
                    onShell(it)
                    return Result.Ready(candidate)
                }
            }

            // Once a port is verified and saved, only probe that saved port or system-owned adbd properties
            // (never unverified mDNS advertisements or blind fallback ports) to prevent local signing-oracle abuse.
            val saved = _savedPort.value
            val candidates = port?.let(::listOf)
                ?: if (saved != null) {
                    listOfNotNull(saved, propertyPort("service.adb.tcp.port"), propertyPort("persist.adb.tcp.port"))
                } else {
                    listOfNotNull(propertyPort("service.adb.tcp.port"), propertyPort("persist.adb.tcp.port"), 5555)
                }
            for (candidate in candidates) {
                ensureActive()
                when (val result = tryPort(candidate)) {
                    is Result.Ready -> return@withLock result
                    is Result.NeedsAuthorization, Result.WrongIdentity ->
                        if (failure == Result.Unavailable) failure = result
                    else -> Unit
                }
            }
            failure
        }
    }

    private fun propertyPort(name: String): Int? = runCatching {
        ProcessBuilder("/system/bin/getprop", name).start().inputStream.bufferedReader().use {
            it.readText().trim().toIntOrNull()?.takeIf { port -> port in 1..65535 }
        }
    }.getOrNull()
}
