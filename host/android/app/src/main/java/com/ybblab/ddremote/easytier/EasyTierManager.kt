// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.easytier

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.ybblab.ddremote.vault.KeystoreVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import kotlin.concurrent.thread

data class EasyTierConfig(
    val networkName: String = "",
    val networkSecret: String = "",
    val peers: List<String> = DEFAULT_PEERS,
    val ipv4: String = "",
    /** A network is saved but its secret cannot be read, so the owner must enter it again. */
    val secretUnreadable: Boolean = false,
    /** This phone left the public default network for one of its own, and no controller has joined that one yet. */
    val publicSecretReplaced: Boolean = false,
) {
    val isConfigured: Boolean
        get() = networkName.isNotBlank() && networkSecret.isNotBlank()

    val usesPublicSecret: Boolean
        get() = networkSecret.trim() == PUBLIC_SECRET

    companion object {
        /** The default secret of every 0.4.1-easytier install: anyone can join its network, so it is never used again. */
        private const val PUBLIC_SECRET = "DD-Remote_EasyTier"
        val DEFAULT_PEERS = listOf(
            // China: two that only help devices connect directly, then three that can also relay.
            "wss://bja-etpbc.teleseon.cn",
            "wss://et.w0m.top",
            "txt://net.qicwken.top",
            "txt://et.lctn.cc.cd",
            "tcp://easytier.weiai.org.cn:11010",
            // Overseas fallbacks that can relay.
            "ws://161.33.207.13:51011",
            "tcp://225284.xyz:11010",
        )

        /**
         * The default nodes up to 0.5.1-easytier. They were saved with every network, so a saved list that still
         * equals them was never edited and moves on to the current defaults.
         */
        private val PREVIOUS_DEFAULT_PEERS = listOf(
            "tcp://183.230.36.171:11010",
            "tcp://et1.fuis.top:11010",
            "tcp://easytier.weiai.org.cn:11010",
            "wss://bja-etpbc.teleseon.cn",
        )
        private val RETIRED_PEERS = setOf(
            "tcp://public.easytier.cn:11010",
            "tcp://public.easytier.top:11010",
        )

        fun parsePeers(raw: String): List<String> = raw
            .split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !RETIRED_PEERS.contains(it.lowercase()) }
            .distinct()
            .let { if (it == PREVIOUS_DEFAULT_PEERS) DEFAULT_PEERS else it }

        fun generateDefault(): EasyTierConfig {
            val rnd = SecureRandom()
            val netChars = "abcdefghijklmnopqrstuvwxyz0123456789"
            val secChars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
            val suffix = buildString {
                repeat(8) { append(netChars[rnd.nextInt(netChars.length)]) }
            }
            val secret = buildString {
                repeat(20) { append(secChars[rnd.nextInt(secChars.length)]) }
            }
            return EasyTierConfig(
                networkName = "dd-$suffix",
                networkSecret = secret,
                peers = DEFAULT_PEERS,
            )
        }
    }
}

/** What the embedded EasyTier userspace node is doing, as the app shows it. */
data class EasyTierState(
    val status: Status = Status.OFF,
    val addresses: List<String> = emptyList(),
    val hostname: String = "",
    val networkName: String = "",
    val online: Boolean = false,
    val peerCount: Int = 0,
    val message: String = "",
) {
    enum class Status { OFF, UNAVAILABLE, STARTING, RUNNING, ERROR }

    val address: String? get() = addresses.firstOrNull()

    companion object {
        /** [message] when the saved network secret cannot be read. */
        const val SECRET_UNREADABLE = "secret_unreadable"
    }
}

internal fun EasyTierState.after(line: String, configuredNetwork: String): EasyTierState {
    val event = runCatching { JSONObject(line) }.getOrNull() ?: return this
    return when (event.optString("type")) {
        "state" -> when (event.optString("state")) {
            "Starting" -> if (status == EasyTierState.Status.RUNNING) this else copy(
                status = EasyTierState.Status.STARTING,
                networkName = configuredNetwork,
                message = "",
            )
            else -> this
        }
        "up" -> {
            val ips = event.optJSONArray("ips")
            copy(
                status = EasyTierState.Status.RUNNING,
                addresses = List(ips?.length() ?: 0) { ips!!.getString(it) },
                hostname = event.optString("hostname").trim(),
                networkName = event.optString("networkName").trim().ifEmpty { configuredNetwork },
                online = event.optBoolean("online", false),
                peerCount = event.optInt("peerCount", 0),
                message = "",
            )
        }
        "status" -> {
            if (status != EasyTierState.Status.RUNNING) return this
            val ips = event.optJSONArray("ips")
            copy(
                addresses = if (ips != null) List(ips.length()) { ips.getString(it) } else addresses,
                hostname = event.optString("hostname").trim().ifEmpty { hostname },
                networkName = event.optString("networkName").trim().ifEmpty { networkName },
                online = event.optBoolean("online", online),
                peerCount = event.optInt("peerCount", peerCount),
            )
        }
        "error" -> copy(status = EasyTierState.Status.ERROR, message = event.optString("message").take(200))
        else -> this
    }
}

/**
 * Runs EasyTier inside the app in pure userspace (`no_tun = true`, smoltcp data-plane): no VPN permission,
 * no root required. The native helper joins the configured EasyTier mesh and forwards port 47820 to this
 * app's loopback HTTPS server using the 48-byte bridge preamble.
 */
class EasyTierManager(
    private val context: Context,
    private val bridgeSecret: ByteArray,
) {
    private val prefs = context.getSharedPreferences("remote_settings", Context.MODE_PRIVATE)
    private val secretVault by lazy { KeystoreVault(File(context.noBackupFilesDir, "vault"), SECRET_VAULT_NAME) }
    private val helper get() = File(context.applicationInfo.nativeLibraryDir, "libeasytier.so")
    private val _state = MutableStateFlow(
        EasyTierState(if (helper.canExecute()) EasyTierState.Status.OFF else EasyTierState.Status.UNAVAILABLE)
    )
    val state: StateFlow<EasyTierState> = _state.asStateFlow()
    private val _config = MutableStateFlow(readConfig())
    val config: StateFlow<EasyTierConfig> = _config.asStateFlow()

    @Volatile private var process: Process? = null
    @Volatile private var wanted = false
    @Volatile private var currentLocalServer = "127.0.0.1:47820"
    @Volatile private var helperStartedAt = 0L
    @Volatile private var networkBlocked = false
    private var rebindPending = false
    private var lastForceRebindAt = 0L
    private var nextStartAt = 0L

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
            if (!value) stop() else start(currentLocalServer)
        }

    val available: Boolean get() = helper.canExecute()

    private fun readConfig(): EasyTierConfig {
        val stored = loadConfig()
        if (!stored.usesPublicSecret) return stored
        val own = EasyTierConfig.generateDefault()
        val replacement = stored.copy(
            networkName = own.networkName, networkSecret = own.networkSecret, publicSecretReplaced = true,
        )
        // Stay off the public network even when the new secret cannot be saved yet; a later read tries again.
        return if (persist(replacement)) replacement else stored.copy(networkSecret = "", secretUnreadable = true)
    }

    private fun loadConfig(): EasyTierConfig {
        val net = prefs.getString(KEY_NETWORK_NAME, "").orEmpty().trim()
        val peersRaw = prefs.getString(KEY_PEERS, "").orEmpty()
        val parsedPeers = EasyTierConfig.parsePeers(peersRaw)
        val peers = parsedPeers.ifEmpty { EasyTierConfig.DEFAULT_PEERS }
        if (parsedPeers.isEmpty() && peersRaw.isNotBlank()) {
            prefs.edit().putString(KEY_PEERS, peers.joinToString(",")).apply()
        }
        val ipv4 = prefs.getString(KEY_IPV4, "").orEmpty().trim()
        val secret = prefs.getString(KEY_NETWORK_SECRET_SEALED, null)?.let { sealed ->
            runCatching { secretVault.openText(sealed) }
                .onFailure { Log.w(TAG, "could not read the saved EasyTier secret", it) }
                .getOrNull()
        }.orEmpty()
        return EasyTierConfig(
            networkName = net, networkSecret = secret, peers = peers, ipv4 = ipv4,
            // A name is only ever saved together with a secret.
            secretUnreadable = net.isNotEmpty() && secret.isBlank(),
            publicSecretReplaced = prefs.getBoolean(KEY_PUBLIC_SECRET_REPLACED, false),
        )
    }

    /** Saves [cfg], or changes nothing and returns false when its secret cannot be sealed. */
    private fun persist(cfg: EasyTierConfig): Boolean {
        val sealed = runCatching { secretVault.sealText(cfg.networkSecret) }.getOrElse {
            Log.w(TAG, "could not seal the EasyTier secret", it)
            return false
        }
        prefs.edit()
            .putString(KEY_NETWORK_NAME, cfg.networkName)
            .putString(KEY_PEERS, cfg.peers.joinToString(","))
            .putString(KEY_IPV4, cfg.ipv4)
            .putString(KEY_NETWORK_SECRET_SEALED, sealed)
            .putBoolean(KEY_PUBLIC_SECRET_REPLACED, cfg.publicSecretReplaced)
            .apply()
        return true
    }

    /**
     * The saved network, or a new one with its own random secret on first use. Null when neither can be stored, or
     * when a network is saved but unreadable: replacing that one is the owner's decision.
     */
    @Synchronized
    fun ensureDefaultConfig(): EasyTierConfig? {
        if (_config.value.secretUnreadable) _config.value = readConfig()
        val current = _config.value
        if (current.isConfigured) return current
        if (current.secretUnreadable) return null
        return if (saveConfig(EasyTierConfig.generateDefault(), startIfEnabled = false)) _config.value else null
    }

    /** False when nothing was saved: the secret is incomplete, public, or could not be sealed. */
    @Synchronized
    fun updateConfig(newConfig: EasyTierConfig, enableAndStart: Boolean = enabled): Boolean =
        saveConfig(newConfig, startIfEnabled = enableAndStart)

    /** A controller joined the network that replaced the public one, so the owner needs no more reminding. */
    @Synchronized
    fun controllerJoined() {
        if (!_config.value.publicSecretReplaced) return
        prefs.edit().remove(KEY_PUBLIC_SECRET_REPLACED).apply()
        _config.value = _config.value.copy(publicSecretReplaced = false)
    }

    @Synchronized
    private fun saveConfig(newConfig: EasyTierConfig, startIfEnabled: Boolean): Boolean {
        val cleaned = EasyTierConfig(
            networkName = newConfig.networkName.trim(),
            networkSecret = newConfig.networkSecret.trim(),
            peers = EasyTierConfig.parsePeers(newConfig.peers.joinToString(",")).ifEmpty { EasyTierConfig.DEFAULT_PEERS },
            ipv4 = newConfig.ipv4.trim(),
            // Saving the same network again, as the switch does, still leaves the controllers to be moved over.
            publicSecretReplaced = _config.value.publicSecretReplaced &&
                newConfig.networkSecret.trim() == _config.value.networkSecret,
        )
        if (!cleaned.isConfigured || cleaned.usesPublicSecret || !persist(cleaned)) return false
        _config.value = cleaned

        if (startIfEnabled) {
            prefs.edit().putBoolean(KEY_ENABLED, true).apply()
            restartProcess()
        } else if (enabled && process != null) {
            restartProcess()
        }
        return true
    }

    @Synchronized
    fun resetConfig() {
        wanted = false
        prefs.edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_NETWORK_NAME)
            .remove(KEY_PEERS)
            .remove(KEY_IPV4)
            .remove(KEY_NETWORK_SECRET_SEALED)
            .remove(KEY_PUBLIC_SECRET_REPLACED)
            .apply()
        _config.value = EasyTierConfig()
        stop()
    }

    @Synchronized
    private fun restartProcess() {
        val old = process
        process = null
        if (old != null) terminateProcess(old)
        nextStartAt = 0L
        start(currentLocalServer)
    }

    @Synchronized
    fun start(localServer: String = "127.0.0.1:47820") {
        currentLocalServer = localServer
        if (!available) {
            _state.value = EasyTierState(EasyTierState.Status.UNAVAILABLE)
            return
        }
        if (!enabled || process?.isAlive == true) return
        // The Keystore can fail for a moment, for example right after boot.
        if (_config.value.secretUnreadable) _config.value = readConfig()
        val cfg = _config.value
        if (cfg.secretUnreadable) {
            wanted = true // Lets maintainConnection read it again.
            nextStartAt = SystemClock.elapsedRealtime() + RESTART_DELAY_MS
            _state.value = EasyTierState(
                EasyTierState.Status.ERROR, networkName = cfg.networkName, message = EasyTierState.SECRET_UNREADABLE,
            )
            return
        }
        if (!cfg.isConfigured) {
            _state.value = EasyTierState(EasyTierState.Status.OFF)
            return
        }

        wanted = true
        nextStartAt = SystemClock.elapsedRealtime() + RESTART_DELAY_MS
        _state.value = EasyTierState(EasyTierState.Status.STARTING, networkName = cfg.networkName)

        val child = try {
            ProcessBuilder(
                helper.absolutePath,
                "--mode", "host",
                "--hostname", deviceName(),
                "--forward", localServer,
                "--port", "47820",
            ).redirectError(File("/dev/null")).start()
        } catch (error: Exception) {
            Log.w(TAG, "could not start EasyTier helper", error)
            _state.value = EasyTierState(EasyTierState.Status.ERROR, networkName = cfg.networkName, message = error.javaClass.simpleName)
            return
        }
        process = child
        helperStartedAt = SystemClock.elapsedRealtime()
        rebindPending = false

        val initPayload = JSONObject()
            .put("cmd", "init")
            .put("secret", bridgeSecret.hex())
            .put("networkName", cfg.networkName)
            .put("networkSecret", cfg.networkSecret)
            .put("peers", JSONArray(cfg.peers))
            .put("ipv4", cfg.ipv4)
            .toString()
        tellHelper(initPayload)
        watchNetwork()

        thread(name = "easytier-reader", isDaemon = true) {
            try {
                child.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(this) {
                        if (process !== child) return@forEachLine
                        _state.value = _state.value.after(line, cfg.networkName)
                    }
                }
            } catch (error: Exception) {
                if (process === child) Log.w(TAG, "could not read from EasyTier helper", error)
            }
            synchronized(this) {
                if (process !== child) return@thread
                child.destroy()
                process = null
                nextStartAt = SystemClock.elapsedRealtime() + RESTART_DELAY_MS
                _state.value = if (wanted && enabled) {
                    EasyTierState(EasyTierState.Status.ERROR, networkName = cfg.networkName, message = "stopped")
                } else {
                    EasyTierState(EasyTierState.Status.OFF, networkName = cfg.networkName)
                }
            }
            if (wanted && enabled) {
                Thread.sleep(RESTART_DELAY_MS)
                maintainConnection(currentLocalServer)
            }
        }
    }

    @Synchronized
    internal fun maintainConnection(localServer: String = "127.0.0.1:47820") {
        val cfg = _config.value
        if (wanted && enabled && (cfg.isConfigured || cfg.secretUnreadable) && process?.isAlive != true &&
            SystemClock.elapsedRealtime() >= nextStartAt
        ) {
            start(localServer)
        }
    }

    @Synchronized
    fun stop() {
        wanted = false
        unwatchNetwork()
        val child = process ?: run {
            _state.value = EasyTierState(
                status = if (available) EasyTierState.Status.OFF else EasyTierState.Status.UNAVAILABLE,
                networkName = _config.value.networkName,
            )
            return
        }
        process = null
        terminateProcess(child)
        _state.value = EasyTierState(EasyTierState.Status.OFF, networkName = _config.value.networkName)
    }

    @Synchronized
    fun networkMayHaveChanged(forceRebind: Boolean = false) {
        if (forceRebind) rebindPending = true
        if (process?.isAlive != true) {
            if (rebindPending) maintainConnection(currentLocalServer)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val hasRoute = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.activeNetwork?.let { cm.getLinkProperties(it)?.interfaceName }?.isNotBlank() == true
        }.getOrDefault(false)
        if (rebindPending && wanted && enabled && hasRoute && !networkBlocked &&
            now - helperStartedAt >= REBIND_COOLDOWN_MS &&
            now - lastForceRebindAt >= REBIND_COOLDOWN_MS
        ) {
            // After Doze, background network blocking, or a lost-and-recovered link, UDP/TCP sockets
            // can remain half-open even when the IP stays the same; restart cleanly once the link is ready.
            rebindPending = false
            lastForceRebindAt = now
            restartProcess()
            return
        }
        tellHelper(JSONObject().put("cmd", "refresh").toString())
    }

    private fun terminateProcess(child: Process) {
        runCatching {
            child.outputStream.write("{\"cmd\":\"stop\"}\n".toByteArray())
            child.outputStream.flush()
        }
        runCatching { child.outputStream.close() }
        runCatching { child.destroy() }
        thread(name = "easytier-reap", isDaemon = true) {
            if (runCatching { !child.waitFor(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                runCatching { child.destroyForcibly() }
            }
        }
    }

    private fun tellHelper(line: String) {
        val child = process ?: return
        synchronized(child) {
            runCatching {
                child.outputStream.write((line + "\n").toByteArray())
                child.outputStream.flush()
            }
        }
    }

    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun watchNetwork() {
        if (networkCallback != null) return
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var lastNetwork: Network? = null

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (networkCallback !== this) return
                val switched = lastNetwork != network
                if (switched) networkBlocked = false
                lastNetwork = network
                if (switched || rebindPending) networkMayHaveChanged(forceRebind = rebindPending)
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (networkCallback !== this || lastNetwork != network) return
                val wasBlocked = networkBlocked
                networkBlocked = blocked
                if (wasBlocked && !blocked) {
                    networkMayHaveChanged(forceRebind = true)
                }
            }

            override fun onLost(network: Network) {
                if (networkCallback !== this || lastNetwork != network) return
                lastNetwork = null
                networkBlocked = false
                // Even returning to the same interface and IP after standby can leave stale sockets.
                networkMayHaveChanged(forceRebind = true)
            }
        }
        networkCallback = callback
        if (runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isFailure) {
            networkCallback = null
        }
    }

    private fun unwatchNetwork() {
        val callback = networkCallback ?: return
        networkCallback = null
        networkBlocked = false
        rebindPending = false
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun deviceName(): String {
        val model = Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(30)
        return if (model.isEmpty()) "dd-remote-phone" else "dd-remote-$model"
    }

    private companion object {
        const val TAG = "RemoteEasyTier"
        const val SECRET_VAULT_NAME = "easytier-secret"
        const val KEY_ENABLED = "easytier_enabled"
        const val KEY_NETWORK_NAME = "easytier_network_name"
        const val KEY_NETWORK_SECRET_SEALED = "easytier_network_secret_sealed"
        const val KEY_PEERS = "easytier_peers"
        const val KEY_IPV4 = "easytier_ipv4"
        const val KEY_PUBLIC_SECRET_REPLACED = "easytier_public_secret_replaced"
        const val RESTART_DELAY_MS = 5_000L
        const val REBIND_COOLDOWN_MS = 5_000L
    }
}
