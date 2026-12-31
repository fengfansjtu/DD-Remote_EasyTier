// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.ybblab.ddremote.access.AccessMethod
import com.ybblab.ddremote.engine.IRemoteEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The always-on, visible session with lockscreen virtual-display recovery and live viewer status. */
class RemoteService : Service() {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverLock = Any()
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private var standbyWakeLock: PowerManager.WakeLock? = null
    private var standbyWifiLock: WifiManager.WifiLock? = null
    @Volatile private var server: RemoteHttpServer? = null
    @Volatile private var intentionalStop = false
    @Volatile private var destroyed = false
    @Volatile private var activeControllers: List<String> = emptyList()
    @Volatile private var keepReady = false
    private var screenReceiverRegistered = false
    private var recovery: ScheduledFuture<*>? = null
    private var sessionEngine: IRemoteEngine? = null
    private var engineLaunch: Job? = null
    private var nextEngineLaunchAt = 0L
    private var assistStateJob: Job? = null
    private var assistSurfaceOverlay: AssistSurfaceOverlay? = null
    @Volatile private var lastNotificationKey: String = ""
    @Volatile private var launchedConsentFallbackId: String = ""
    private val app get() = application as RemoteApp

    private val assistListener = object : AssistCoordinator.Listener {
        override fun onConsentRequired(request: AssistCoordinator.PendingRequest) {
            SecurityAlerts.assistRequest(this@RemoteService, request.requestId, request.controllerName, request.fromHostOffer)
            executor.execute {
                val shownBySurface = assistSurfaceOverlay?.showConsent(request) == true
                if (!shownBySurface) {
                    launchConsentActivityFallback(request.requestId)
                }
            }
        }

        override fun onConsentCleared(requestId: String) {
            if (launchedConsentFallbackId == requestId) launchedConsentFallbackId = ""
            assistSurfaceOverlay?.dismissConsent()
            SecurityAlerts.cancelAssistRequest(this@RemoteService)
        }

        override fun onSessionChanged(active: AssistCoordinator.ActiveSession?) {
            mainHandler.post { updateNotification() }
        }

        override fun onSessionEnded(
            session: AssistCoordinator.ActiveSession,
            reason: AssistCoordinator.EndReason,
            durationMs: Long,
        ) {
            mainHandler.post { updateNotification() }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (destroyed || intentionalStop) return
            val op = when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    logStandbyRestrictions()
                    app.assist.onScreenLocked()
                    if (app.accountless.invitations.view.value.assist) {
                        app.accountless.cancelPairingInvitation()
                    }
                    "screen_locked"
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> "screen_unlocked"
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    // Leaving Deep Doze: refresh tunnels whose sockets may have stalled while idle.
                    if (!getSystemService(PowerManager::class.java).isDeviceIdleMode) nudgeTunnels()
                    return
                }
                PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED -> {
                    // Leaving Light Doze: Android 13+ already blocks background traffic during light idle.
                    if (!getSystemService(PowerManager::class.java).isDeviceLightIdleMode) nudgeTunnels()
                    return
                }
                else -> return
            }
            executor.execute {
                if (!destroyed && !intentionalStop && app.bridge.ready()) {
                    runCatching { app.bridge.call(op) }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        NotificationGate.ensureChannels(this)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this, screenReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        screenReceiverRegistered = true
        assistSurfaceOverlay = AssistSurfaceOverlay(applicationContext, app.bridge, app.assist)
        app.assist.addListener(assistListener)
        assistStateJob = app.scope.launch {
            app.assist.state.collect { uiState ->
                assistSurfaceOverlay?.updateUiState(uiState)
                if (!destroyed && !intentionalStop && (state == State.RUNNING || state == State.STARTING)) {
                    updateNotification()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
            if (sessionId.isNotEmpty()) {
                SecurityAlerts.cancelConnected(this, sessionId)
                executor.execute { disconnect(sessionId) }
            }
            return if (state == State.RUNNING || state == State.STARTING) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == ACTION_CLOSE_APP) {
            val packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
            val userId = intent.getIntExtra(EXTRA_USER_ID, hostUserId())
            if (packageName.isNotEmpty()) executor.execute { closeVirtualApp(packageName, userId) }
            return if (state == State.RUNNING || state == State.STARTING) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == ACTION_ASSIST_PAUSE) {
            app.assist.togglePause()
            updateNotification()
            return if (state == State.RUNNING || state == State.STARTING) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == ACTION_ASSIST_END) {
            app.assist.endSession(AssistCoordinator.EndReason.OWNER)
            updateNotification()
            return if (state == State.RUNNING || state == State.STARTING) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == ACTION_ASSIST_DECLINE) {
            val reqId = intent.getStringExtra(EXTRA_ASSIST_REQUEST_ID).orEmpty()
            if (reqId.isNotEmpty()) app.assist.declineRequest(reqId)
            SecurityAlerts.cancelAssistRequest(this)
            return if (state == State.RUNNING || state == State.STARTING) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == ACTION_RENOTIFY) {
            // The owner swiped the session notification away (Android 14 allows it): it comes straight back.
            if (state == State.RUNNING || state == State.STARTING) {
                updateNotification(force = true)
                return START_STICKY
            }
            if (server == null) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP || intent?.action == ACTION_USER_STOP) {
            stopSession(reason = null, fromNotification = intent.action == ACTION_USER_STOP)
            return START_NOT_STICKY
        }
        if (!app.lock.isSet.value || (intent == null && (!prefs.getBoolean("active", false) || !app.sessions.enabled.value))) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Recover cleanly if the owner toggled Remote OFF and quickly back ON before Android destroyed this instance.
        if (intentionalStop) {
            intentionalStop = false
            val stopped = synchronized(serverLock) {
                val prev = server
                server = null
                current = null
                prev
            }
            stopped?.let {
                app.lan.detach(it)
                runCatching { it.close() }
            }
            recovery?.cancel(false)
            recovery = null
            engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        prefs.edit().putBoolean("active", true).apply()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
        armStandby()
        state = State.STARTING
        if (recovery == null || recovery?.isCancelled == true || recovery?.isDone == true) {
            recovery = executor.scheduleWithFixedDelay({ keepSessionRunning() }, 0, 2, TimeUnit.SECONDS)
        } else if (server != null && app.bridge.ready()) state = State.RUNNING
        return START_STICKY
    }

    private fun keepSessionRunning() {
        if (destroyed || intentionalStop) return
        if (!NotificationGate.ready(this)) {
            mainHandler.post { if (!destroyed && !intentionalStop) stopSession(reason = STOP_REASON_NOTIFICATIONS) }
            return
        }
        app.tailnet.maintainConnection()
        app.accountless.maintainConnection()
        app.easytier.maintainConnection()
        val engine = app.bridge.connectedEngine()
        val currentServer = server
        if (engine == null) {
            state = State.STARTING
            sessionEngine = null
            // Without the engine there is no picture, but the server and the tunnels still come up, so a paired
            // controller finds this phone and says why there is no picture instead of showing it offline.
            val now = SystemClock.elapsedRealtime()
            if (engineMissingSince == 0L) engineMissingSince = now
            if (now - engineMissingSince > ENGINE_LAUNCH_RETRY_MS && engineRecoveryFailure == null) {
                engineRecoveryFailure = "engine_timeout"
            }
            (currentServer ?: openServer())?.reportEngineRecovery()
            // A short restart of the engine is not worth a notice; missing access or a long wait is.
            showWaitingForEngine(!app.accessController.state.value.ready || now - engineMissingSince > ENGINE_NOTICE_MS)
            retryMissingEngine()
            return
        }
        engineMissingSince = 0L
        app.sessions.takeEngineRetry()
        showWaitingForEngine(false)
        nextEngineLaunchAt = 0L
        try {
            if (currentServer?.displayStartFailure()?.permanent == true) {
                // Only the server's engine-scoped record may report a permanent denial.
                engineRecoveryFailure = null
                sessionEngine = null
                currentServer.reportEngineRecovery()
                return
            }
            if (currentServer != null && sessionEngine === engine) {
                // While Remote Assist is active, physical screen mirroring owns the display instead of VirtualDisplay.
                if (currentServer.isAssistDisplayActive() || app.assist.currentActive() != null) {
                    val assistHealth = runCatching { app.bridge.call("assist_status").json }.getOrNull()
                    if (assistHealth?.optBoolean("ok") == true && (assistHealth.optBoolean("active") || !currentServer.isAssistDisplayActive())) {
                        return
                    }
                }
                val active = currentServer.hasActiveVirtualControllers()
                if (!active && !currentServer.isDisplayActive()) return
                val health = app.bridge.call("display_health").json
                // The display may be alive even though launching the desktop failed.
                if (health.optBoolean("ok") && currentServer.isDisplayActive()) return
                if (!active) {
                    currentServer.releaseDisplayIfIdle(force = true)
                    return
                }
            }
            sessionEngine = null
            currentServer?.reportEngineRecovery()
            if (app.bridge.connectedEngine() !== engine) return
            synchronized(serverLock) {
                if (destroyed || intentionalStop) return
                if (currentServer == null) {
                    checkNotNull(openServer()) { "Remote server unavailable" }
                } else {
                    if (app.assist.currentActive() != null) {
                        currentServer.ensureAssistDisplayReady(allowDuringRecovery = true)
                    } else if (currentServer.hasActiveVirtualControllers()) {
                        check(currentServer.ensureDisplayReady(allowDuringRecovery = true)) { "Virtual screen unavailable" }
                    }
                    currentServer.resumeAfterEngineRecovery()
                }
                sessionEngine = engine
                engineRecoveryFailure = null
                state = State.RUNNING
                assistSurfaceOverlay?.updateUiState(app.assist.state.value)
                updateNotification()
            }
        } catch (error: Exception) {
            if (destroyed || intentionalStop) return
            android.util.Log.w("DDRemote", "Remote session engine recovery failed", error)
            if (currentServer != null) {
                // A single failed health call can leave the same engine alive. Its next
                // successful check must resume the sessions before taking the healthy fast path.
                sessionEngine = null
                engineRecoveryFailure = if (currentServer.displayStartFailure()?.permanent == true) null
                    else DisplayStartFailure.UNAVAILABLE.reason
                currentServer.reportEngineRecovery()
            }
            if (currentServer == null && app.bridge.connectedEngine() === engine) {
                state = State.FAILED
                prefs.edit().putBoolean("active", false).apply()
                stopSelf()
            }
        }
    }

    @Volatile private var waitingForEngine = false
    private var engineMissingSince = 0L
    @Volatile private var engineRecoveryFailure: String? = null

    /** The notification says when the session runs without its engine, so the owner knows to open the app. */
    private fun showWaitingForEngine(waiting: Boolean) {
        if (waitingForEngine == waiting) return
        waitingForEngine = waiting
        mainHandler.post { updateNotification() }
    }

    /** Starts the phone's server, its Wi-Fi discovery and the accountless tunnel. Null when it could not start. */
    private fun openServer(): RemoteHttpServer? = synchronized(serverLock) {
        if (destroyed || intentionalStop) return null
        server?.let { return it }
        val replacement = RemoteHttpServer(
            context = applicationContext,
            bridge = app.bridge,
            trust = app.trust,
            lock = app.lock,
            log = app.connectionLog,
            appPolicy = app.appPolicy,
            rtcTransport = app.rtc,
            bridgeSecret = app.bridgeSecret,
            easyTierSecret = app.easyTierSecret,
            onEasyTierController = app.easytier::controllerJoined,
            accountless = app.accountless,
            assist = app.assist,
            engineFailure = {
                val access = app.accessController.state.value
                when {
                    app.bridge.ready() -> engineRecoveryFailure
                    access.method == AccessMethod.WIRELESS && !access.ready ->
                        wirelessRecoveryReason(access.wirelessProblem(app.sessions.problem.value))
                    !access.ready -> "access"
                    else -> engineRecoveryFailure
                }
            },
            onActiveControllersChanged = { names -> mainHandler.post { controllersChanged(names) } },
            onInputDenied = { operation, interactive -> app.inputDiagnostics.recordDenial(operation, interactive) },
            onInputAccepted = { app.inputDiagnostics.clear() },
        )
        try {
            replacement.start()
        } catch (error: Exception) {
            replacement.close()
            android.util.Log.w("DDRemote", "Could not start the remote server", error)
            return null
        }
        server = replacement
        mainHandler.post {
            if (!destroyed && !intentionalStop) {
                app.lan.attach(replacement)
                app.accountless.start()
            }
        }
        current = replacement
        startedAtMs = System.currentTimeMillis()
        app.connectionLog.append(ConnectionLog.Type.SERVICE_START)
        replacement
    }

    private fun retryMissingEngine() {
        val now = SystemClock.elapsedRealtime()
        if (engineLaunch?.isActive == true) return
        val requested = app.sessions.takeEngineRetry()
        if (!requested && nextEngineLaunchAt == 0L) {
            // Give the shell supervisor the first attempt before asking the configured shell to start it.
            nextEngineLaunchAt = now + SUPERVISOR_GRACE_MS
            return
        }
        if (!requested && now < nextEngineLaunchAt) return
        nextEngineLaunchAt = now + ENGINE_LAUNCH_RETRY_MS
        // Try even while access looks unavailable: the session now runs without its engine, and nothing else
        // rechecks access in the background, so this is how the picture comes back once the owner restores it.
        engineLaunch = engineScope.launch {
            try {
                val failure = app.sessions.launchEngine(waitForBinder = true) ?: return@launch
                if (destroyed || intentionalStop || app.bridge.ready()) return@launch
                engineRecoveryFailure = if (failure == Sessions.StartProblem.ENGINE_TIMEOUT) "engine_timeout" else "startup_failed"
                app.sessions.reportEngineFailure(failure)
                android.util.Log.w("DDRemote", "Engine restart failed: $failure")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                engineRecoveryFailure = "startup_failed"
                app.sessions.reportEngineFailure(Sessions.StartProblem.ENGINE)
                android.util.Log.w("DDRemote", "Could not relaunch the remote engine", error)
            }
        }
    }

    /**
     * Ends the session. [reason] is null when the owner stopped it, or why remote stopped by itself; the log keeps
     * it, so the owner can tell later.
     */
    private fun stopSession(reason: String?, fromNotification: Boolean = false) {
        if (intentionalStop) return
        val recordStop = state == State.RUNNING || startedAtMs > 0L || reason != null
        val ranMs = if (startedAtMs > 0L) (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L) else 0L
        intentionalStop = true
        server?.stopAccepting()
        try {
            if (fromNotification) app.sessions.markDisabledFromNotification()
            app.accountless.stop()
            if (fromNotification || reason == STOP_REASON_NOTIFICATIONS) {
                app.tailnet.stop()
                app.easytier.stop()
            }
            recovery?.cancel(false)
            engineScope.cancel()
            releaseStandby()
            prefs.edit().putBoolean("active", false).apply()
        } finally {
            stopSelf()
        }
        if (reason == STOP_REASON_NOTIFICATIONS) SecurityAlerts.stoppedForNotifications(this)
        if (recordStop) {
            app.scope.launch(Dispatchers.IO) {
                val fields = org.json.JSONObject().put("durationMs", ranMs)
                if (reason != null) fields.put("reason", reason)
                runCatching { app.connectionLog.append(ConnectionLog.Type.SERVICE_STOP, fields) }
                    .onFailure { android.util.Log.w("DDRemote", "Could not record that remote control stopped", it) }
            }
        }
    }

    /** Closes [packageName]'s windows in [userId] on the virtual screen, from the camera/microphone/location notification. */
    private fun closeVirtualApp(packageName: String, userId: Int) {
        if (!app.bridge.ready()) return
        runCatching {
            val tasks = app.bridge.call("tasks").json.optJSONArray("tasks") ?: return
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                val component = task.optString("component")
                val taskUser = task.optInt("user", hostUserId())
                if (taskUser != userId) continue
                if (ComponentName.unflattenFromString(component)?.packageName != packageName) continue
                app.bridge.call(
                    org.json.JSONObject()
                        .put("op", "close_task")
                        .put("id", task.optInt("id"))
                        .put("component", component)
                        .put("user", taskUser),
                )
            }
        }.onFailure { android.util.Log.w("DDRemote", "Could not close the app on the virtual screen", it) }
    }

    private fun updateNotification(force: Boolean = false) {
        if (destroyed || intentionalStop) return
        val assistActive = app.assist.currentActive()
        val key = "${assistActive?.controllerId}|${assistActive?.paused}|${assistActive?.permission}|$waitingForEngine|${activeControllers.joinToString(",")}"
        if (!force && key == lastNotificationKey) return
        lastNotificationKey = key
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    private fun launchConsentActivityFallback(requestId: String) {
        if (destroyed || intentionalStop || requestId.isEmpty()) return
        if (launchedConsentFallbackId == requestId) return
        launchedConsentFallbackId = requestId
        mainHandler.post {
            if (destroyed || intentionalStop) return@post
            if (app.assist.state.value.pendingRequest?.requestId != requestId) return@post
            runCatching {
                startActivity(
                    Intent(this@RemoteService, AssistConsentActivity::class.java)
                        .putExtra(AssistConsentActivity.EXTRA_REQUEST_ID, requestId)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                )
            }
        }
    }

    private fun controllersChanged(names: List<String>) {
        if (destroyed || intentionalStop) return
        activeControllers = names
        updateNotification()
    }

    private fun nudgeTunnels() {
        executor.execute {
            if (destroyed || intentionalStop) return@execute
            app.tailnet.networkMayHaveChanged(forceRebind = true)
            app.accountless.networkMayHaveChanged(forceRebind = true)
            app.easytier.networkMayHaveChanged(forceRebind = true)
        }
    }

    private fun logStandbyRestrictions() {
        runCatching {
            val power = getSystemService(PowerManager::class.java) ?: return
            val batteryOptimized = !power.isIgnoringBatteryOptimizations(packageName)
            val standbyRestricted = power.isLowPowerStandbyEnabled &&
                (Build.VERSION.SDK_INT < 34 || !power.isExemptFromLowPowerStandby)
            if (batteryOptimized || standbyRestricted) {
                android.util.Log.w("DDRemote", "Screen-off network may be restricted " +
                    "(batteryOptimized=$batteryOptimized, lowPowerStandby=$standbyRestricted)")
            }
        }.onFailure { android.util.Log.w("DDRemote", "Could not check standby restrictions", it) }
    }

    // Keep the CPU available during the entire user-started session, including before the first connection.
    @Suppress("DEPRECATION") // Android 13 supports a screen-off Wi-Fi lock.
    @SuppressLint("WakelockTimeout")
    private fun armStandby() {
        if (keepReady) return
        standbyWakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, STANDBY_WAKE_LOCK)
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
        standbyWifiLock = runCatching {
            // From API 34 HIGH_PERF maps to LOW_LATENCY, effective only in the foreground
            // with the screen on. Keep that optimization, but rely on network recovery after idle.
            val mode = if (Build.VERSION.SDK_INT < 34) WifiManager.WIFI_MODE_FULL_HIGH_PERF
                else WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(mode, STANDBY_WIFI_LOCK)
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.onFailure { android.util.Log.w("DDRemote", "Could not acquire session Wi-Fi lock", it) }.getOrNull()
        keepReady = true
        logStandbyRestrictions()
    }

    private fun releaseStandby() {
        runCatching { standbyWakeLock?.takeIf { it.isHeld }?.release() }
        standbyWakeLock = null
        runCatching { standbyWifiLock?.takeIf { it.isHeld }?.release() }
        standbyWifiLock = null
        keepReady = false
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val assistActive = app.assist.currentActive()
        val controllers = activeControllers
        val title = if (assistActive != null) {
            getString(if (assistActive.paused) R.string.assist_notif_title_paused else R.string.assist_notif_title_active)
        } else {
            getString(R.string.notification_title)
        }
        val body = when {
            assistActive != null -> getString(
                if (assistActive.paused) R.string.assist_notif_body_paused else R.string.assist_notif_body_active,
                assistActive.controllerName,
            )
            waitingForEngine -> getString(R.string.notification_needs_engine)
            controllers.isNotEmpty() -> getString(R.string.notification_connected, controllers.joinToString(", "))
            else -> getString(R.string.notification_waiting)
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, RemoteService::class.java).setAction(ACTION_USER_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val renotify = PendingIntent.getService(
            this,
            2,
            Intent(this, RemoteService::class.java).setAction(ACTION_RENOTIFY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // What the lock screen shows when the owner hides notification content there: that remote is on, never who.
        val publicVersion = NotificationCompat.Builder(this, NotificationGate.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_mark)
            .setContentTitle(title)
            .setContentText(getString(if (controllers.isNotEmpty() || assistActive != null) R.string.notification_public_connected else R.string.notification_waiting))
            .build()
        val builder = NotificationCompat.Builder(this, NotificationGate.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_mark)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setDeleteIntent(renotify)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPublicVersion(publicVersion)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (assistActive != null) {
            val pausePending = PendingIntent.getService(
                this,
                3,
                Intent(this, RemoteService::class.java).setAction(ACTION_ASSIST_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val endPending = PendingIntent.getService(
                this,
                4,
                Intent(this, RemoteService::class.java).setAction(ACTION_ASSIST_END),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                0,
                getString(if (assistActive.paused) R.string.assist_resume_control else R.string.assist_pause_control),
                pausePending,
            )
            builder.addAction(0, getString(R.string.assist_end), endPending)
        } else {
            builder.addAction(0, getString(R.string.ui_stop_remote), stopPending)
        }
        return builder.build()
    }

    override fun onDestroy() {
        app.assist.removeListener(assistListener)
        app.assist.endSession(AssistCoordinator.EndReason.SERVICE_STOPPED)
        assistStateJob?.cancel()
        assistStateJob = null
        assistSurfaceOverlay?.release()
        assistSurfaceOverlay = null
        SecurityAlerts.cancelAssistRequest(this)
        app.accountless.stop()
        releaseStandby()
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        val previous = synchronized(serverLock) {
            destroyed = true
            val previous = server
            previous?.stopAccepting()
            server = null
            current = null
            previous
        }
        previous?.let {
            app.lan.detach(it)
            it.close()
        }
        if (intentionalStop) {
            sendBroadcast(Intent(VirtualHomeActivity.ACTION_CLOSE).setPackage(packageName))
            Thread({
                // Do not kill a newly started session's engine if the owner already turned Remote back ON.
                if (!app.sessions.enabled.value) runCatching { app.bridge.call("stop") }
            }, "remote-engine-stop").start()
            if (!app.sessions.enabled.value) {
                startedAtMs = 0L
                state = State.IDLE
            }
        }
        executor.shutdownNow()
        engineScope.cancel()
        app.scope.launch(Dispatchers.IO) {
            runCatching { app.sensitiveUse.endAll() }
                .onFailure { android.util.Log.w("DDRemote", "Could not finish the sensitive-use log", it) }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    enum class State { IDLE, STARTING, RUNNING, FAILED }

    companion object {
        const val ACTION_START = "com.ybblab.ddremote.START"
        const val ACTION_STOP = "com.ybblab.ddremote.STOP"
        const val ACTION_USER_STOP = "com.ybblab.ddremote.USER_STOP"
        const val ACTION_DISCONNECT = "com.ybblab.ddremote.DISCONNECT"
        const val ACTION_CLOSE_APP = "com.ybblab.ddremote.CLOSE_APP"
        const val ACTION_RENOTIFY = "com.ybblab.ddremote.RENOTIFY"
        const val ACTION_ASSIST_PAUSE = "com.ybblab.ddremote.ASSIST_PAUSE"
        const val ACTION_ASSIST_END = "com.ybblab.ddremote.ASSIST_END"
        const val ACTION_ASSIST_DECLINE = "com.ybblab.ddremote.ASSIST_DECLINE"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_USER_ID = "user_id"
        const val EXTRA_ASSIST_REQUEST_ID = "assist_request_id"
        /** Why remote stopped by itself, as written in the log's "reason" field. */
        const val STOP_REASON_NOTIFICATIONS = "notifications_off"
        const val PREFS = "remote_session"
        private const val STANDBY_WAKE_LOCK = "DDRemote:SessionStandby"
        private const val STANDBY_WIFI_LOCK = "DDRemote:WifiStandby"
        private const val NOTIFICATION_ID = 8420
        private const val SUPERVISOR_GRACE_MS = 8_000L
        private const val ENGINE_LAUNCH_RETRY_MS = 20_000L
        private const val ENGINE_NOTICE_MS = 30_000L
        @Volatile var state = State.IDLE
        /** When the running session started, for the elapsed time on the phone's screen. */
        @Volatile var startedAtMs = 0L
        @Volatile private var current: RemoteHttpServer? = null

        fun viewers(): List<RemoteHttpServer.Viewer> = current?.viewers().orEmpty()

        /** Ends one controller's connection; see [RemoteHttpServer.disconnect]. */
        fun disconnect(sessionId: String) { current?.disconnect(sessionId) }
    }
}
