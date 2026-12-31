// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.InputTransferToken
import androidx.annotation.RequiresApi
import com.ybblab.ddremote.engine.IRemoteEngine
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hosts the interactive Remote Assist Dynamic Island and centered consent modal inside
 * app-owned {@link SurfaceControlViewHost} instances, reparented into shell-owned
 * SurfaceFlinger layers via {@link EngineBridge#setAssistSurface}, alongside the shell-drawn
 * rounded-corner screen edge glow. Requires zero {@code SYSTEM_ALERT_WINDOW} permission.
 */
class AssistSurfaceOverlay(
    private val context: Context,
    private val bridge: EngineBridge,
    private val assist: AssistCoordinator,
) {
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val thread = HandlerThread("ddremote-assist-surface", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val ownerTouchExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ddremote-assist-owner-touch").apply { isDaemon = true }
    }
    @Volatile private var lastOwnerTouchSentMs = 0L

    private val islandOwnerToken = Binder()
    private val consentOwnerToken = Binder()

    private var islandHost: SurfaceControlViewHost? = null
    private var islandView: IslandCanvasView? = null
    private var islandBounds: Rect? = null
    private var islandExpanded = false
    private var islandHasCustomPos = false
    private var islandCollapsedX = 0
    private var islandCollapsedY = 0
    private var lastIslandState: AssistCoordinator.UiState? = null
    private var lastIslandEngine: IRemoteEngine? = null

    private var consentHost: SurfaceControlViewHost? = null
    private var consentRequestId: String = ""

    private var edgeVisible = false
    private var edgeStyle = ""
    private var lastEdgeEngine: IRemoteEngine? = null
    @Volatile private var released = false

    private val touchSlop = runCatching { ViewConfiguration.get(context).scaledTouchSlop }.getOrDefault(24)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || released) return
            handler.post {
                val state = lastIslandState
                if (state != null) {
                    applyUiStateOnThread(state, forceSurfaceSync = true)
                }
            }
        }
    }

    init {
        displayManager?.registerDisplayListener(displayListener, handler)
    }

    fun updateUiState(state: AssistCoordinator.UiState) {
        if (released) return
        handler.post {
            if (!released) applyUiStateOnThread(state, forceSurfaceSync = false)
        }
    }

    /** Presents the centered owner consent dialog over any app. Returns false if caller should fall back. */
    fun showConsent(request: AssistCoordinator.PendingRequest): Boolean {
        if (released || !bridge.ready()) return false
        return runOnSurfaceSync {
            if (released || !bridge.ready()) return@runOnSurfaceSync false
            if (consentHost != null && consentRequestId == request.requestId) return@runOnSurfaceSync true
            dismissConsentOnThread()

            val display = defaultDisplay() ?: return@runOnSurfaceSync false
            val metrics = realMetrics(display)
            val sw = metrics.widthPixels.coerceAtLeast(1)
            val sh = metrics.heightPixels.coerceAtLeast(1)
            val density = metrics.density.coerceAtLeast(1f)

            val view = ConsentCanvasView(
                context = context,
                density = density,
                spec = ConsentSpec(
                    requestId = request.requestId,
                    title = context.getString(
                        if (request.fromHostOffer) R.string.assist_confirm_title else R.string.assist_request_title,
                    ),
                    controllerName = request.controllerName,
                    fixedSubtitle = request.fromHostOffer,
                    subtitleControl = context.getString(
                        if (request.fromHostOffer) R.string.assist_confirm_subtitle else R.string.assist_request_subtitle_control,
                    ),
                    subtitleView = context.getString(
                        if (request.fromHostOffer) R.string.assist_confirm_subtitle else R.string.assist_request_subtitle_view,
                    ),
                    controlLabel = context.getString(R.string.assist_perm_control),
                    viewOnlyLabel = context.getString(R.string.assist_perm_view_only),
                    declineLabel = context.getString(R.string.assist_decline),
                    allowLabel = context.getString(
                        if (request.fromHostOffer) R.string.assist_confirm_start else R.string.assist_allow,
                    ),
                    initialAllowControl = request.requestedPermission != AssistCoordinator.Permission.VIEW_ONLY,
                ),
                onDecision = { approved, allowControl ->
                    val reqId = request.requestId
                    dismissConsentOnThread()
                    if (approved) {
                        assist.approveRequest(
                            reqId,
                            if (allowControl) AssistCoordinator.Permission.CONTROL else AssistCoordinator.Permission.VIEW_ONLY,
                        )
                    } else {
                        assist.declineRequest(reqId)
                    }
                },
            )
            view.filterTouchesWhenObscured = true

            val root = HostRootContainer(context, secure = true, windowTitle = "DDRemote Assist Consent").apply {
                addView(view, FrameLayout.LayoutParams(sw, sh))
            }
            var host: SurfaceControlViewHost? = null
            try {
                host = createViewHost(display)
                host.setView(root, sw, sh)
                val pkg = host.surfacePackage ?: error("Consent SurfacePackage unavailable")
                val bounds = Rect(0, 0, sw, sh)
                val ok = try {
                    bridge.setAssistSurface(
                        SLOT_CONSENT,
                        Bundle().apply {
                            putBoolean("visible", true)
                            putBinder("owner", consentOwnerToken)
                            putParcelable("child", pkg)
                            putParcelable("bounds", bounds)
                        },
                    )
                } finally {
                    pkg.release()
                }
                if (!ok) {
                    host.release()
                    return@runOnSurfaceSync false
                }
                consentHost = host
                consentRequestId = request.requestId
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Shell consent surface unavailable, falling back", t)
                runCatching { host?.release() }
                dismissConsentOnThread()
                false
            }
        }
    }

    fun dismissConsent() {
        if (released) return
        handler.post { dismissConsentOnThread() }
    }

    fun release() {
        if (released) return
        released = true
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        runOnSurfaceSync {
            dismissConsentOnThread()
            dismissIslandOnThread()
            hideEdgeOnThread()
            true
        }
        thread.quitSafely()
        ownerTouchExecutor.shutdownNow()
    }

    private fun reportOwnerTouchToEngine(hardware: Boolean) {
        if (released || !bridge.ready()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastOwnerTouchSentMs < 150L) return
        lastOwnerTouchSentMs = now
        runCatching {
            ownerTouchExecutor.execute {
                if (!released && bridge.ready()) {
                    runCatching {
                        bridge.call(JSONObject().put("op", "assist_owner_touch").put("hardware", hardware))
                    }
                }
            }
        }
    }

    // ---- Surface thread implementation ----

    private fun applyUiStateOnThread(state: AssistCoordinator.UiState, forceSurfaceSync: Boolean) {
        val currentEngine = bridge.connectedEngine()
        if (currentEngine == null) {
            dismissIslandOnThread()
            hideEdgeOnThread()
            return
        }

        val showEdge = state.phase == AssistCoordinator.Phase.ACTIVE ||
            state.phase == AssistCoordinator.Phase.PAUSED ||
            state.phase == AssistCoordinator.Phase.RECONNECTING
        val nextEdgeStyle = when {
            state.phase == AssistCoordinator.Phase.PAUSED -> "paused"
            state.active?.permission == AssistCoordinator.Permission.VIEW_ONLY -> "view_only"
            else -> "control"
        }
        if (showEdge) {
            if (forceSurfaceSync || !edgeVisible || edgeStyle != nextEdgeStyle || lastEdgeEngine !== currentEngine) {
                showEdgeOnThread(nextEdgeStyle, currentEngine)
            }
        } else if (edgeVisible || forceSurfaceSync) {
            hideEdgeOnThread()
        }

        val showIsland = state.phase != AssistCoordinator.Phase.IDLE &&
            state.phase != AssistCoordinator.Phase.PENDING_CONSENT &&
            !(state.phase == AssistCoordinator.Phase.ENDED && state.lastEndReason == AssistCoordinator.EndReason.SCREEN_LOCKED)
        if (!showIsland) {
            lastIslandState = null
            dismissIslandOnThread()
            return
        }

        lastIslandState = state
        val spec = buildIslandSpec(state)
        if (state.phase == AssistCoordinator.Phase.ENDED && islandExpanded) {
            islandExpanded = false
        }

        val needReattach = forceSurfaceSync || islandHost == null || islandView == null || lastIslandEngine !== currentEngine
        if (needReattach) {
            recreateIslandOnThread(spec, currentEngine)
        } else {
            val view = islandView ?: return
            view.applySpec(spec, islandExpanded)
            relayoutIslandOnThread(reparent = true)
        }
    }

    private fun showEdgeOnThread(style: String, engine: IRemoteEngine) {
        val display = defaultDisplay() ?: return
        val density = realMetrics(display).density.coerceAtLeast(1f)
        val corners = resolveCornerRadii(context, density)
        val motion = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
        val ok = bridge.setAssistSurface(
            SLOT_EDGE,
            Bundle().apply {
                putBoolean("visible", true)
                putFloat("density", density)
                putFloatArray("corners", corners)
                putBoolean("motion", motion)
                putString("style", style)
            },
        )
        edgeVisible = ok
        edgeStyle = if (ok) style else ""
        lastEdgeEngine = if (ok) engine else null
    }

    private fun hideEdgeOnThread() {
        edgeVisible = false
        edgeStyle = ""
        lastEdgeEngine = null
        if (bridge.ready()) {
            bridge.setAssistSurface(SLOT_EDGE, Bundle().apply { putBoolean("visible", false) })
        }
    }

    private fun recreateIslandOnThread(spec: IslandSpec, engine: IRemoteEngine) {
        dismissIslandOnThread()
        val display = defaultDisplay() ?: return
        val metrics = realMetrics(display)
        val density = metrics.density.coerceAtLeast(1f)
        val view = IslandCanvasView(
            context = context,
            density = density,
            touchSlop = touchSlop,
            handler = handler,
            onOwnerTouch = {
                assist.noteOwnerTouch()
                reportOwnerTouchToEngine(hardware = true)
            },
            onOutsideTouch = { hardware ->
                reportOwnerTouchToEngine(hardware = hardware)
            },
            onToggleExpand = { expand ->
                islandExpanded = expand
                islandView?.setExpanded(expand)
                relayoutIslandOnThread(reparent = true)
            },
            onDragDelta = { rawStartX, rawStartY, dx, dy ->
                val cur = islandBounds ?: return@IslandCanvasView
                val m = realMetrics(display)
                val topSafe = resolveTopSafePx(display, m.density)
                val w = cur.width()
                val h = cur.height()
                val padX = dp(8f, m.density)
                val nx = (rawStartX + dx).coerceIn(padX, max(padX, m.widthPixels - w - padX))
                val ny = (rawStartY + dy).coerceIn(topSafe, max(topSafe, m.heightPixels - h - dp(24f, m.density)))
                islandCollapsedX = nx
                islandCollapsedY = ny
                islandHasCustomPos = true
                val next = Rect(nx, ny, nx + w, ny + h)
                islandBounds = next
                bridge.setAssistSurface(
                    SLOT_ISLAND,
                    Bundle().apply {
                        putBoolean("visible", true)
                        putBinder("owner", islandOwnerToken)
                        putParcelable("bounds", next)
                    },
                )
            },
            onAction = { action ->
                when (action) {
                    IslandAction.TOGGLE_PAUSE -> assist.togglePause()
                    IslandAction.TOGGLE_PERMISSION -> {
                        val cur = assist.currentActive()
                        if (cur != null) {
                            val next = if (cur.permission == AssistCoordinator.Permission.CONTROL) {
                                AssistCoordinator.Permission.VIEW_ONLY
                            } else {
                                AssistCoordinator.Permission.CONTROL
                            }
                            assist.setPermission(next)
                        }
                    }
                    IslandAction.END -> assist.endSession(AssistCoordinator.EndReason.OWNER)
                    IslandAction.CANCEL_OFFER -> assist.cancelHostOffer()
                }
            },
        )
        view.filterTouchesWhenObscured = true
        view.applySpec(spec, islandExpanded)
        val w = view.desiredWidth()
        val h = view.desiredHeight()
        val topSafe = resolveTopSafePx(display, density)
        if (!islandHasCustomPos) {
            islandCollapsedX = max(dp(8f, density), (metrics.widthPixels - w) / 2)
            islandCollapsedY = topSafe
        }
        val bounds = computeIslandBounds(metrics, topSafe, w, h)
        val root = HostRootContainer(context, secure = false, watchOutsideTouch = true, windowTitle = "DDRemote Assist Island").apply {
            addView(view, FrameLayout.LayoutParams(w, h))
        }
        var host: SurfaceControlViewHost? = null
        try {
            host = createViewHost(display)
            host.setView(root, w, h)
            val pkg = host.surfacePackage ?: error("Island SurfacePackage unavailable")
            val ok = try {
                bridge.setAssistSurface(
                    SLOT_ISLAND,
                    Bundle().apply {
                        putBoolean("visible", true)
                        putBinder("owner", islandOwnerToken)
                        putParcelable("child", pkg)
                        putParcelable("bounds", bounds)
                    },
                )
            } finally {
                pkg.release()
            }
            if (!ok) {
                host.release()
                return
            }
            islandHost = host
            islandView = view
            islandBounds = bounds
            lastIslandEngine = engine
            view.startTicker()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to present assist island surface", t)
            runCatching { host?.release() }
            dismissIslandOnThread()
        }
    }

    private fun relayoutIslandOnThread(reparent: Boolean) {
        val host = islandHost ?: return
        val view = islandView ?: return
        val display = defaultDisplay() ?: return
        val metrics = realMetrics(display)
        val topSafe = resolveTopSafePx(display, metrics.density)
        val w = view.desiredWidth()
        val h = view.desiredHeight()
        val next = computeIslandBounds(metrics, topSafe, w, h)
        val prev = islandBounds
        val sizeChanged = prev == null || prev.width() != w || prev.height() != h
        if (sizeChanged) {
            view.layoutParams = FrameLayout.LayoutParams(w, h)
            host.relayout(w, h)
        }
        islandBounds = next
        if (sizeChanged || reparent) {
            val pkg = host.surfacePackage ?: return
            try {
                bridge.setAssistSurface(
                    SLOT_ISLAND,
                    Bundle().apply {
                        putBoolean("visible", true)
                        putBinder("owner", islandOwnerToken)
                        putParcelable("child", pkg)
                        putParcelable("bounds", next)
                    },
                )
            } finally {
                pkg.release()
            }
        } else {
            bridge.setAssistSurface(
                SLOT_ISLAND,
                Bundle().apply {
                    putBoolean("visible", true)
                    putBinder("owner", islandOwnerToken)
                    putParcelable("bounds", next)
                },
            )
        }
        view.invalidate()
    }

    private fun computeIslandBounds(metrics: DisplayMetrics, topSafe: Int, w: Int, h: Int): Rect {
        val density = metrics.density.coerceAtLeast(1f)
        val x: Int
        val y: Int
        if (islandExpanded) {
            x = max(dp(12f, density), (metrics.widthPixels - w) / 2)
            y = islandCollapsedY.coerceIn(topSafe, max(topSafe, metrics.heightPixels - h - dp(24f, density)))
        } else {
            val padX = dp(8f, density)
            x = islandCollapsedX.coerceIn(padX, max(padX, metrics.widthPixels - w - padX))
            y = islandCollapsedY.coerceIn(topSafe, max(topSafe, metrics.heightPixels - h - dp(24f, density)))
            islandCollapsedX = x
            islandCollapsedY = y
        }
        return Rect(x, y, x + w, y + h)
    }

    private fun dismissIslandOnThread() {
        islandView?.stopTicker()
        islandView = null
        runCatching { islandHost?.release() }
        islandHost = null
        islandBounds = null
        lastIslandEngine = null
        if (bridge.ready()) {
            bridge.setAssistSurface(SLOT_ISLAND, Bundle().apply { putBoolean("visible", false) })
        }
    }

    private fun dismissConsentOnThread() {
        consentRequestId = ""
        runCatching { consentHost?.release() }
        consentHost = null
        if (bridge.ready()) {
            bridge.setAssistSurface(SLOT_CONSENT, Bundle().apply { putBoolean("visible", false) })
        }
    }

    @SuppressLint("NewApi")
    private fun createViewHost(display: Display): SurfaceControlViewHost {
        return if (Build.VERSION.SDK_INT >= 35) {
            SurfaceControlViewHost(context, display, createInputTransferToken())
        } else {
            @Suppress("DEPRECATION")
            SurfaceControlViewHost(context, display, Binder())
        }
    }

    @RequiresApi(35)
    private fun createInputTransferToken(): InputTransferToken {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeStrongBinder(Binder())
            parcel.setDataPosition(0)
            InputTransferToken.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun defaultDisplay(): Display? = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)

    @Suppress("DEPRECATION")
    private fun realMetrics(display: Display): DisplayMetrics = DisplayMetrics().also { display.getRealMetrics(it) }

    private fun resolveTopSafePx(display: Display, density: Float): Int {
        val cutoutTop = runCatching { display.cutout?.safeInsetTop ?: 0 }.getOrDefault(0)
        return max(cutoutTop, dp(34f, density)) + dp(8f, density)
    }

    private fun buildIslandSpec(state: AssistCoordinator.UiState): IslandSpec {
        val active = state.active
        val dotColor = when (state.phase) {
            AssistCoordinator.Phase.WAITING_OFFER -> 0xFFF59E0B.toInt()
            AssistCoordinator.Phase.ACTIVE -> 0xFFEF4444.toInt()
            AssistCoordinator.Phase.PAUSED -> 0xFFEAB308.toInt()
            AssistCoordinator.Phase.RECONNECTING -> 0xFFF97316.toInt()
            AssistCoordinator.Phase.ENDED -> 0xFF22A06B.toInt()
            else -> 0xFFF59E0B.toInt()
        }
        val collapsedTemplate = when (state.phase) {
            AssistCoordinator.Phase.WAITING_OFFER -> context.getString(R.string.assist_island_waiting)
            AssistCoordinator.Phase.ACTIVE -> context.getString(R.string.assist_island_active_short, "%s")
            AssistCoordinator.Phase.PAUSED -> context.getString(R.string.assist_island_paused_short)
            AssistCoordinator.Phase.RECONNECTING -> context.getString(R.string.assist_island_reconnecting)
            AssistCoordinator.Phase.ENDED -> context.getString(R.string.assist_island_ended)
            else -> ""
        }
        val titleTemplate = when (state.phase) {
            AssistCoordinator.Phase.WAITING_OFFER -> context.getString(R.string.assist_island_waiting)
            AssistCoordinator.Phase.PAUSED -> context.getString(R.string.assist_island_paused_title, "%s")
            AssistCoordinator.Phase.RECONNECTING -> context.getString(R.string.assist_island_reconnecting)
            else -> context.getString(R.string.assist_island_active_title, "%s")
        }
        val isViewOnly = active?.permission == AssistCoordinator.Permission.VIEW_ONLY
        return IslandSpec(
            phase = state.phase,
            dotColor = dotColor,
            pulsing = state.phase == AssistCoordinator.Phase.ACTIVE || state.phase == AssistCoordinator.Phase.RECONNECTING,
            active = active != null,
            startedAtMs = active?.startedAtMs ?: 0L,
            allowControl = !isViewOnly,
            canPause = active != null && !isViewOnly,
            collapsedTemplate = collapsedTemplate,
            titleTemplate = titleTemplate,
            controllerName = active?.controllerName ?: state.hostOffer?.targetDeviceName ?: context.getString(R.string.ui_unknown_device),
            permissionLabel = context.getString(if (isViewOnly) R.string.assist_perm_view_only else R.string.assist_perm_control),
            pauseLabel = context.getString(if (active?.paused == true) R.string.assist_resume_control else R.string.assist_pause_control),
            endLabel = context.getString(if (active != null) R.string.assist_end else R.string.cancel),
        )
    }

    private fun runOnSurfaceSync(block: () -> Boolean): Boolean {
        if (android.os.Looper.myLooper() == thread.looper) return block()
        val task = FutureTask(block)
        if (!handler.post(task)) return false
        return runCatching { task.get(2_500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    // ---- Host root container (sets non-focusable window flags without SYSTEM_ALERT_WINDOW) ----

    private class HostRootContainer(
        context: Context,
        private val secure: Boolean,
        private val watchOutsideTouch: Boolean = false,
        private val windowTitle: String,
    ) : FrameLayout(context) {
        override fun setLayoutParams(params: ViewGroup.LayoutParams?) {
            if (params is WindowManager.LayoutParams) {
                params.flags = params.flags or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    (if (watchOutsideTouch) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0) or
                    (if (secure) WindowManager.LayoutParams.FLAG_SECURE else 0)
                params.title = windowTitle
            }
            super.setLayoutParams(params)
        }
    }

    // ---- Dynamic Island Canvas View ----

    private enum class IslandAction { TOGGLE_PAUSE, TOGGLE_PERMISSION, END, CANCEL_OFFER }

    private data class IslandSpec(
        val phase: AssistCoordinator.Phase,
        val dotColor: Int,
        val pulsing: Boolean,
        val active: Boolean,
        val startedAtMs: Long,
        val allowControl: Boolean,
        val canPause: Boolean,
        val collapsedTemplate: String,
        val titleTemplate: String,
        val controllerName: String,
        val permissionLabel: String,
        val pauseLabel: String,
        val endLabel: String,
    )

    private inner class IslandCanvasView(
        context: Context,
        private val density: Float,
        private val touchSlop: Int,
        private val handler: Handler,
        private val onOwnerTouch: () -> Unit,
        private val onOutsideTouch: (hardware: Boolean) -> Unit,
        private val onToggleExpand: (Boolean) -> Unit,
        private val onDragDelta: (startX: Int, startY: Int, dx: Int, dy: Int) -> Unit,
        private val onAction: (IslandAction) -> Unit,
    ) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 0.75f * density)
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        private val cardRect = RectF()
        private val permRect = RectF()
        private val collapseRect = RectF()
        private val pauseRect = RectF()
        private val endRect = RectF()

        private var spec: IslandSpec? = null
        private var expanded = false
        private var pulseAlpha = 1f
        private var pulseDir = -0.07f
        private var dragStartRawX = 0f
        private var dragStartRawY = 0f
        private var winStartX = 0
        private var winStartY = 0
        private var dragging = false

        private val tickRunnable = object : Runnable {
            override fun run() {
                if (islandView !== this@IslandCanvasView) return
                val cur = spec
                if (cur?.pulsing == true) {
                    pulseAlpha += pulseDir
                    if (pulseAlpha <= 0.35f) {
                        pulseAlpha = 0.35f
                        pulseDir = 0.07f
                    } else if (pulseAlpha >= 1f) {
                        pulseAlpha = 1f
                        pulseDir = -0.07f
                    }
                } else {
                    pulseAlpha = 1f
                }
                invalidate()
                handler.postDelayed(this, 120L)
            }
        }

        fun applySpec(next: IslandSpec, isExpanded: Boolean) {
            spec = next
            expanded = isExpanded
            invalidate()
        }

        fun setExpanded(isExpanded: Boolean) {
            expanded = isExpanded
            invalidate()
        }

        fun startTicker() {
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, 120L)
        }

        fun stopTicker() {
            handler.removeCallbacks(tickRunnable)
        }

        fun desiredWidth(): Int {
            if (expanded) return dp(284f, density)
            textPaint.textSize = 12.2f * density
            val tw = textPaint.measureText(collapsedText())
            return max(dp(124f, density), min(dp(224f, density), (tw + dp(38f, density)).roundToInt()))
        }

        fun desiredHeight(): Int = if (expanded) dp(134f, density) else dp(32f, density)

        private fun elapsed(): String {
            val cur = spec ?: return ""
            if (!cur.active || cur.startedAtMs <= 0L) return ""
            return formatTimer((System.currentTimeMillis() - cur.startedAtMs).coerceAtLeast(0L))
        }

        private fun collapsedText(): String = spec?.collapsedTemplate.orEmpty().replace("%s", elapsed())
        private fun expandedTitle(): String = spec?.titleTemplate.orEmpty().replace("%s", elapsed())

        override fun onDraw(canvas: Canvas) {
            val cur = spec ?: return
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            val inset = max(1f, density)
            cardRect.set(inset, inset, w - inset, h - inset)

            dotPaint.color = cur.dotColor
            dotPaint.alpha = (255 * pulseAlpha).roundToInt()

            if (!expanded) {
                bgPaint.color = 0xEC16181D.toInt()
                borderPaint.color = 0x2EFFFFFF
                val r = h / 2f
                canvas.drawRoundRect(cardRect, r, r, bgPaint)
                canvas.drawRoundRect(cardRect, r, r, borderPaint)

                val dotR = 3.5f * density
                val dotCx = 14f * density + dotR
                val cy = h / 2f
                canvas.drawCircle(dotCx, cy, dotR, dotPaint)

                textPaint.textSize = 12.2f * density
                textPaint.textAlign = Paint.Align.LEFT
                val fm = textPaint.fontMetrics
                canvas.drawText(collapsedText(), dotCx + dotR + 7f * density, cy - (fm.ascent + fm.descent) / 2f, textPaint)
                return
            }

            bgPaint.color = 0xF516181D.toInt()
            borderPaint.color = 0x2EFFFFFF
            val cr = 20f * density
            canvas.drawRoundRect(cardRect, cr, cr, bgPaint)
            canvas.drawRoundRect(cardRect, cr, cr, borderPaint)

            val padX = 16f * density
            val row1Y = 26f * density
            val dotR = 4f * density
            canvas.drawCircle(padX + dotR, row1Y, dotR, dotPaint)

            collapseRect.set(w - 36f * density, 8f * density, w - 8f * density, 42f * density)
            subTextPaint.textSize = 14f * density
            subTextPaint.textAlign = Paint.Align.CENTER
            val cfm = subTextPaint.fontMetrics
            canvas.drawText("⌃", collapseRect.centerX(), row1Y - (cfm.ascent + cfm.descent) / 2f, subTextPaint)

            var titleMaxRight = collapseRect.left - 6f * density
            if (cur.active) {
                btnTextPaint.textSize = 11f * density
                val pw = max(56f * density, btnTextPaint.measureText(cur.permissionLabel) + 18f * density)
                permRect.set(collapseRect.left - pw - 4f * density, row1Y - 12f * density, collapseRect.left - 4f * density, row1Y + 12f * density)
                btnPaint.color = 0x1FFFFFFF
                canvas.drawRoundRect(permRect, 12f * density, 12f * density, btnPaint)
                btnTextPaint.color = 0xE8FFFFFF.toInt()
                val pfm = btnTextPaint.fontMetrics
                canvas.drawText(cur.permissionLabel, permRect.centerX(), permRect.centerY() - (pfm.ascent + pfm.descent) / 2f, btnTextPaint)
                titleMaxRight = permRect.left - 8f * density
            } else {
                permRect.setEmpty()
            }

            textPaint.textSize = 13.5f * density
            textPaint.textAlign = Paint.Align.LEFT
            val tfm = textPaint.fontMetrics
            val titleX = padX + dotR * 2 + 8f * density
            canvas.drawText(ellipsize(expandedTitle(), textPaint, max(40f * density, titleMaxRight - titleX)),
                titleX, row1Y - (tfm.ascent + tfm.descent) / 2f, textPaint)

            subTextPaint.textSize = 12.5f * density
            subTextPaint.textAlign = Paint.Align.LEFT
            val sfm = subTextPaint.fontMetrics
            canvas.drawText(ellipsize(cur.controllerName, subTextPaint, w - padX * 2),
                padX, 56f * density - (sfm.ascent + sfm.descent) / 2f, subTextPaint)

            val btnTop = h - 50f * density
            val btnBottom = h - 14f * density
            btnTextPaint.textSize = 12.5f * density
            val bfm = btnTextPaint.fontMetrics
            if (cur.canPause) {
                val gap = 8f * density
                val bw = (w - padX * 2 - gap) / 2f
                pauseRect.set(padX, btnTop, padX + bw, btnBottom)
                endRect.set(pauseRect.right + gap, btnTop, w - padX, btnBottom)

                btnPaint.color = 0x1FFFFFFF
                canvas.drawRoundRect(pauseRect, 10f * density, 10f * density, btnPaint)
                btnTextPaint.color = Color.WHITE
                canvas.drawText(cur.pauseLabel, pauseRect.centerX(), pauseRect.centerY() - (bfm.ascent + bfm.descent) / 2f, btnTextPaint)
            } else {
                pauseRect.setEmpty()
                endRect.set(padX, btnTop, w - padX, btnBottom)
            }
            btnPaint.color = 0x33E0484D
            canvas.drawRoundRect(endRect, 10f * density, 10f * density, btnPaint)
            btnTextPaint.color = 0xFFFF7A7E.toInt()
            canvas.drawText(cur.endLabel, endRect.centerX(), endRect.centerY() - (bfm.ascent + bfm.descent) / 2f, btnTextPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch(event.deviceId > 0)
                return false
            }
            if (event.deviceId > 0 && event.actionMasked == MotionEvent.ACTION_DOWN) {
                onOwnerTouch()
            }
            if (!expanded) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartRawX = event.rawX
                        dragStartRawY = event.rawY
                        winStartX = islandBounds?.left ?: islandCollapsedX
                        winStartY = islandBounds?.top ?: islandCollapsedY
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - dragStartRawX
                        val dy = event.rawY - dragStartRawY
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            onDragDelta(winStartX, winStartY, dx.roundToInt(), dy.roundToInt())
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragging && spec?.phase != AssistCoordinator.Phase.ENDED) {
                            onToggleExpand(true)
                        }
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        return true
                    }
                }
                return true
            }

            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val x = event.x
                val y = event.y
                when {
                    collapseRect.contains(x, y) -> onToggleExpand(false)
                    !permRect.isEmpty && permRect.contains(x, y) -> onAction(IslandAction.TOGGLE_PERMISSION)
                    !pauseRect.isEmpty && pauseRect.contains(x, y) -> onAction(IslandAction.TOGGLE_PAUSE)
                    endRect.contains(x, y) -> onAction(if (spec?.active == true) IslandAction.END else IslandAction.CANCEL_OFFER)
                }
            }
            return true
        }
    }

    // ---- Full-screen Scrimmed Consent Modal Canvas View ----

    private data class ConsentSpec(
        val requestId: String,
        val title: String,
        val controllerName: String,
        val fixedSubtitle: Boolean,
        val subtitleControl: String,
        val subtitleView: String,
        val controlLabel: String,
        val viewOnlyLabel: String,
        val declineLabel: String,
        val allowLabel: String,
        val initialAllowControl: Boolean,
    )

    private class ConsentCanvasView(
        context: Context,
        private val density: Float,
        private val spec: ConsentSpec,
        private val onDecision: (approved: Boolean, allowControl: Boolean) -> Unit,
    ) : View(context) {
        private val scrimPaint = Paint().apply { color = 0x76000000 }
        private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 0.75f * density)
            color = 0x1A101828
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

        private val cardRect = RectF()
        private val segTrackRect = RectF()
        private val segControlRect = RectF()
        private val segViewRect = RectF()
        private val declineRect = RectF()
        private val allowRect = RectF()

        private var allowControl = spec.initialAllowControl
        private var decided = false

        override fun onDraw(canvas: Canvas) {
            val sw = width
            val sh = height
            if (sw <= 0 || sh <= 0) return

            canvas.drawRect(0f, 0f, sw.toFloat(), sh.toFloat(), scrimPaint)

            val cw = min(332f * density, max(260f * density, sw - 40f * density))
            val ch = 286f * density
            val left = (sw - cw) / 2f
            val top = (sh - ch) / 2f
            cardRect.set(left, top, left + cw, top + ch)

            val cr = 24f * density
            canvas.drawRoundRect(cardRect, cr, cr, cardPaint)
            canvas.drawRoundRect(cardRect, cr, cr, borderPaint)

            val cx = cardRect.centerX()

            val badgeCy = top + 46f * density
            fillPaint.color = 0x182563EB
            canvas.drawCircle(cx, badgeCy, 21f * density, fillPaint)
            textPaint.color = 0xFF2563EB.toInt()
            textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textPaint.textSize = 17f * density
            drawCenteredText(canvas, "✓", cx, badgeCy, textPaint)

            textPaint.color = 0xFF16181D.toInt()
            textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textPaint.textSize = 18.5f * density
            drawCenteredText(canvas, ellipsize(spec.title, textPaint, cw - 44f * density), cx, top + 88f * density, textPaint)

            textPaint.color = 0xFF16181D.toInt()
            textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textPaint.textSize = 15f * density
            drawCenteredText(canvas, ellipsize(spec.controllerName, textPaint, cw - 44f * density), cx, top + 117f * density, textPaint)

            textPaint.color = 0xFF667085.toInt()
            textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textPaint.textSize = 13.5f * density
            val sub = if (spec.fixedSubtitle || allowControl) spec.subtitleControl else spec.subtitleView
            drawCenteredText(canvas, ellipsize(sub, textPaint, cw - 44f * density), cx, top + 141f * density, textPaint)

            val side = 22f * density
            segTrackRect.set(left + side, top + 164f * density, left + cw - side, top + 202f * density)
            fillPaint.color = 0xFFF2F4F7.toInt()
            canvas.drawRoundRect(segTrackRect, 12f * density, 12f * density, fillPaint)

            val inset = 3f * density
            val half = (segTrackRect.width() - inset * 2) / 2f
            segControlRect.set(segTrackRect.left + inset, segTrackRect.top + inset, segTrackRect.left + inset + half, segTrackRect.bottom - inset)
            segViewRect.set(segControlRect.right, segTrackRect.top + inset, segTrackRect.right - inset, segTrackRect.bottom - inset)

            fillPaint.color = Color.WHITE
            canvas.drawRoundRect(if (allowControl) segControlRect else segViewRect, 9f * density, 9f * density, fillPaint)

            textPaint.textSize = 13f * density
            textPaint.color = if (allowControl) 0xFF16181D.toInt() else 0xFF667085.toInt()
            textPaint.typeface = Typeface.create("sans-serif-medium", if (allowControl) Typeface.BOLD else Typeface.NORMAL)
            drawCenteredText(canvas, spec.controlLabel, segControlRect.centerX(), segControlRect.centerY(), textPaint)

            textPaint.color = if (!allowControl) 0xFF16181D.toInt() else 0xFF667085.toInt()
            textPaint.typeface = Typeface.create("sans-serif-medium", if (!allowControl) Typeface.BOLD else Typeface.NORMAL)
            drawCenteredText(canvas, spec.viewOnlyLabel, segViewRect.centerX(), segViewRect.centerY(), textPaint)

            val gap = 10f * density
            val btnW = (cw - side * 2 - gap) / 2f
            declineRect.set(left + side, top + 220f * density, left + side + btnW, top + 264f * density)
            allowRect.set(declineRect.right + gap, top + 220f * density, left + cw - side, top + 264f * density)

            fillPaint.color = 0xFFF2F4F7.toInt()
            canvas.drawRoundRect(declineRect, 12f * density, 12f * density, fillPaint)
            textPaint.color = 0xFF16181D.toInt()
            textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textPaint.textSize = 14f * density
            drawCenteredText(canvas, spec.declineLabel, declineRect.centerX(), declineRect.centerY(), textPaint)

            fillPaint.color = 0xFF16181D.toInt()
            canvas.drawRoundRect(allowRect, 12f * density, 12f * density, fillPaint)
            textPaint.color = Color.WHITE
            textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            drawCenteredText(canvas, spec.allowLabel, allowRect.centerX(), allowRect.centerY(), textPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (decided) return true
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val x = event.x
                val y = event.y
                when {
                    segControlRect.contains(x, y) -> {
                        allowControl = true
                        invalidate()
                    }
                    segViewRect.contains(x, y) -> {
                        allowControl = false
                        invalidate()
                    }
                    declineRect.contains(x, y) -> {
                        decided = true
                        onDecision(false, allowControl)
                    }
                    allowRect.contains(x, y) -> {
                        decided = true
                        onDecision(true, allowControl)
                    }
                }
            }
            return true
        }
    }

    companion object {
        private const val TAG = "DDRemoteAssistOverlay"
        private const val SLOT_ISLAND = "island"
        private const val SLOT_CONSENT = "consent"
        private const val SLOT_EDGE = "edge"

        private fun dp(v: Float, density: Float): Int = (v * density).roundToInt()

        private fun drawCenteredText(c: Canvas, text: String, cx: Float, cy: Float, p: Paint) {
            if (text.isEmpty()) return
            val fm = p.fontMetrics
            c.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, p)
        }

        private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
            if (text.isEmpty() || maxWidth <= 0f) return ""
            if (paint.measureText(text) <= maxWidth) return text
            val ellipsis = "…"
            val ew = paint.measureText(ellipsis)
            var end = text.length
            while (end > 1 && paint.measureText(text, 0, end) + ew > maxWidth) {
                end--
            }
            return text.substring(0, end) + ellipsis
        }

        private fun formatTimer(ms: Long): String {
            val totalSec = (ms / 1_000L).coerceAtLeast(0L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else String.format(Locale.US, "%02d:%02d", m, s)
        }

        /** Resolves physical screen rounded corner radii (8-element Path.addRoundRect array). */
        fun resolveCornerRadii(context: Context, density: Float): FloatArray {
            val insets: WindowInsets? = runCatching {
                val wm = context.getSystemService(WindowManager::class.java)
                wm?.currentWindowMetrics?.windowInsets ?: wm?.maximumWindowMetrics?.windowInsets
            }.getOrNull()
            if (insets != null) {
                val tl = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                val tr = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)
                val br = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)
                val bl = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)
                if (tl != null || tr != null || br != null || bl != null) {
                    val fTl = tl?.radius?.toFloat() ?: 0f
                    val fTr = tr?.radius?.toFloat() ?: 0f
                    val fBr = br?.radius?.toFloat() ?: 0f
                    val fBl = bl?.radius?.toFloat() ?: 0f
                    return floatArrayOf(fTl, fTl, fTr, fTr, fBr, fBr, fBl, fBl)
                }
            }
            val topDimen = systemDimenPx(context, "rounded_corner_radius_top")
            val bottomDimen = systemDimenPx(context, "rounded_corner_radius_bottom")
            val generalDimen = systemDimenPx(context, "rounded_corner_radius")
            val top = topDimen ?: generalDimen ?: 0f
            val bottom = bottomDimen ?: generalDimen ?: 0f
            if (top > 0f || bottom > 0f) {
                return floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
            }
            val fallback = 38f * density
            return floatArrayOf(fallback, fallback, fallback, fallback, fallback, fallback, fallback, fallback)
        }

        private fun systemDimenPx(context: Context, name: String): Float? {
            val id = context.resources.getIdentifier(name, "dimen", "android")
            if (id <= 0) return null
            return runCatching { context.resources.getDimensionPixelSize(id).toFloat() }.getOrNull()
        }
    }
}
