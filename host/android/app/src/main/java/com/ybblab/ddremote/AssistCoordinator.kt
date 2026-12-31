// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Owns the independent security lifecycle for Remote Assist sessions.
 *
 * All grants, offers, requests, and temporary guest tokens live strictly in memory and are
 * destroyed immediately when a session ends, is declined, times out, or when the screen locks.
 * Historical device pairing never substitutes for per-session owner consent.
 */
class AssistCoordinator(
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Permission(val wire: String) {
        CONTROL("control"),
        VIEW_ONLY("view_only");

        companion object {
            fun of(wire: String?): Permission = if (wire == "view_only") VIEW_ONLY else CONTROL
        }
    }

    enum class Phase {
        IDLE,
        WAITING_OFFER,
        PENDING_CONSENT,
        ACTIVE,
        PAUSED,
        RECONNECTING,
        ENDED,
    }

    enum class Initiator(val wire: String) {
        CONTROLLER("controller"),
        HOST("host"),
        INVITE("invite");
    }

    enum class EndReason(val wire: String) {
        OWNER("owner"),
        CONTROLLER("controller"),
        SCREEN_LOCKED("screen_locked"),
        DECLINED("declined"),
        EXPIRED("expired"),
        ENGINE_LOST("engine_lost"),
        SERVICE_STOPPED("service_stopped"),
    }

    data class PendingRequest(
        val requestId: String,
        val controllerId: String,
        val controllerName: String,
        val requestedPermission: Permission,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val fromHostOffer: Boolean = false,
    )

    data class HostOffer(
        val offerId: String,
        val targetDeviceId: String,
        val targetDeviceName: String,
        val permission: Permission,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val accepted: Boolean = false,
    )

    data class ActiveSession(
        val grant: String,
        val requestId: String,
        val controllerId: String,
        val controllerName: String,
        val permission: Permission,
        val paused: Boolean,
        val startedAtMs: Long,
        val temporaryGuest: Boolean,
        val accountlessPeerKey: String,
        val initiator: Initiator = Initiator.CONTROLLER,
    )

    data class UiState(
        val phase: Phase = Phase.IDLE,
        val pendingRequest: PendingRequest? = null,
        val hostOffer: HostOffer? = null,
        val active: ActiveSession? = null,
        val reconnecting: Boolean = false,
        val ownerTouching: Boolean = false,
        val lastEndReason: EndReason? = null,
        val endedAtMs: Long = 0L,
        val capsuleExcluded: Boolean = false,
        val exclusionMethod: String = "",
    )

    sealed class SubmitResult {
        data class Pending(val request: PendingRequest) : SubmitResult()
        data class Rejected(val reason: String) : SubmitResult()
    }

    sealed class PollStatus {
        data object Waiting : PollStatus()
        data class Approved(val grant: String, val permission: Permission) : PollStatus()
        data object Declined : PollStatus()
        data object Expired : PollStatus()
    }

    data class TemporaryGuest(
        val token: String,
        val device: PairingRegistry.TrustedDevice,
        val grant: String,
        val permission: Permission,
        val peerKey: String,
    )

    interface Listener {
        fun onConsentRequired(request: PendingRequest) {}
        fun onConsentCleared(requestId: String) {}
        fun onRequestDeclined(request: PendingRequest, reason: EndReason) {}
        fun onSessionChanged(active: ActiveSession?) {}
        fun onPermissionChanged(session: ActiveSession, permission: Permission) {}
        fun onPauseChanged(session: ActiveSession, paused: Boolean) {}
        fun onSessionEnded(session: ActiveSession, reason: EndReason, durationMs: Long) {}
        fun onTemporaryPeersChanged() {}
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var pendingRequest: PendingRequest? = null
    private var hostOffer: HostOffer? = null
    private var activeSession: ActiveSession? = null
    private var tempGuest: TemporaryGuest? = null
    // Remembers recently declined request IDs briefly so the waiting controller gets a clear answer.
    private val declinedRequests = LinkedHashMap<String, Long>()
    private var ownerTouchUntilMs = 0L
    private var reconnecting = false
    private var lastEndReason: EndReason? = null
    private var endedAtMs = 0L
    private var capsuleExcluded = false
    private var exclusionMethod = ""
    private var temporaryInvitePermission = Permission.CONTROL

    fun addListener(listener: Listener) { listeners.add(listener) }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    fun setTemporaryInvitePermission(permission: Permission) = synchronized(lock) {
        temporaryInvitePermission = permission
    }

    fun temporaryInvitePermission(): Permission = synchronized(lock) { temporaryInvitePermission }

    fun setExclusionStatus(excluded: Boolean, method: String) {
        synchronized(lock) {
            capsuleExcluded = excluded
            exclusionMethod = method
            publishLocked()
        }
    }

    /** Scenario A: A paired controller requests Remote Assist. Requires unlocked screen and live owner approval. */
    fun submitControllerRequest(
        controllerId: String,
        controllerName: String,
        requestedPermission: Permission,
        screenUnlocked: Boolean,
    ): SubmitResult {
        val request: PendingRequest
        synchronized(lock) {
            expireLocked()
            if (!screenUnlocked) return SubmitResult.Rejected("screen_locked")
            if (activeSession != null) return SubmitResult.Rejected("busy")
            val existing = pendingRequest
            if (existing != null) {
                if (existing.controllerId == controllerId && !existing.fromHostOffer) {
                    return SubmitResult.Pending(existing)
                }
                return SubmitResult.Rejected("busy")
            }
            val now = clockMs()
            request = PendingRequest(
                requestId = randomHex(16),
                controllerId = controllerId,
                controllerName = PairingRegistry.sanitizeField(controllerName).ifBlank { "Controller" },
                requestedPermission = requestedPermission,
                createdAtMs = now,
                expiresAtMs = now + REQUEST_LIFETIME_MS,
                fromHostOffer = false,
            )
            pendingRequest = request
            lastEndReason = null
            publishLocked()
        }
        listeners.forEach { runCatching { it.onConsentRequired(request) } }
        return SubmitResult.Pending(request)
    }

    /** Scenario B1: Phone owner initiates a Remote Assist offer to a chosen paired device. */
    fun createHostOffer(targetDeviceId: String, targetDeviceName: String, permission: Permission): HostOffer {
        val offer: HostOffer
        synchronized(lock) {
            expireLocked()
            val now = clockMs()
            offer = HostOffer(
                offerId = randomHex(16),
                targetDeviceId = targetDeviceId,
                targetDeviceName = PairingRegistry.sanitizeField(targetDeviceName).ifBlank { "Controller" },
                permission = permission,
                createdAtMs = now,
                expiresAtMs = now + OFFER_LIFETIME_MS,
                accepted = false,
            )
            hostOffer = offer
            lastEndReason = null
            publishLocked()
        }
        return offer
    }

    fun cancelHostOffer() {
        val clearedId: String?
        synchronized(lock) {
            hostOffer = null
            clearedId = pendingRequest?.takeIf { it.fromHostOffer }?.also {
                declinedRequests[it.requestId] = clockMs() + DECLINED_RETENTION_MS
                pendingRequest = null
            }?.requestId
            publishLocked()
        }
        if (clearedId != null) {
            listeners.forEach { runCatching { it.onConsentCleared(clearedId) } }
        }
    }

    /** Polled by paired controllers on GET /api/presence. Returns the pending offer targeted at [deviceId], if any. */
    fun pendingOfferFor(deviceId: String): HostOffer? = synchronized(lock) {
        expireLocked()
        hostOffer?.takeIf { !it.accepted && it.targetDeviceId == deviceId }
    }

    /**
     * Scenario B1 step 2: The target paired controller clicks "Accept assist".
     * Transitions the phone to PENDING_CONSENT so the owner still confirms "Start sharing" before any frame leaves.
     */
    fun controllerAcceptOffer(
        offerId: String,
        controllerId: String,
        controllerName: String,
        screenUnlocked: Boolean,
    ): SubmitResult {
        val request: PendingRequest
        synchronized(lock) {
            expireLocked()
            if (!screenUnlocked) return SubmitResult.Rejected("screen_locked")
            if (activeSession != null) return SubmitResult.Rejected("busy")
            val offer = hostOffer?.takeIf { it.offerId == offerId && it.targetDeviceId == controllerId }
                ?: return SubmitResult.Rejected("offer_unavailable")
            if (offer.accepted) {
                val existing = pendingRequest?.takeIf { it.controllerId == controllerId && it.fromHostOffer }
                return if (existing != null) SubmitResult.Pending(existing) else SubmitResult.Rejected("offer_unavailable")
            }
            val now = clockMs()
            hostOffer = offer.copy(accepted = true)
            request = PendingRequest(
                requestId = randomHex(16),
                controllerId = controllerId,
                controllerName = PairingRegistry.sanitizeField(controllerName).ifBlank { offer.targetDeviceName },
                requestedPermission = offer.permission,
                createdAtMs = now,
                expiresAtMs = now + REQUEST_LIFETIME_MS,
                fromHostOffer = true,
            )
            pendingRequest = request
            publishLocked()
        }
        listeners.forEach { runCatching { it.onConsentRequired(request) } }
        return SubmitResult.Pending(request)
    }

    /** Owner explicitly approves the pending assist request on this phone. */
    fun approveRequest(requestId: String, chosenPermission: Permission): ActiveSession? {
        val session: ActiveSession
        synchronized(lock) {
            expireLocked()
            val req = pendingRequest?.takeIf { it.requestId == requestId } ?: return null
            pendingRequest = null
            hostOffer = null
            reconnecting = false
            ownerTouchUntilMs = 0L
            lastEndReason = null
            session = ActiveSession(
                grant = randomHex(32),
                requestId = req.requestId,
                controllerId = req.controllerId,
                controllerName = req.controllerName,
                permission = chosenPermission,
                paused = false,
                startedAtMs = wallClockMs(),
                temporaryGuest = false,
                accountlessPeerKey = "",
                initiator = if (req.fromHostOffer) Initiator.HOST else Initiator.CONTROLLER,
            )
            activeSession = session
            publishLocked()
        }
        listeners.forEach {
            runCatching { it.onConsentCleared(requestId) }
            runCatching { it.onSessionChanged(session) }
        }
        return session
    }

    /** Owner declines the pending request, or controller cancels it. */
    fun declineRequest(requestId: String): Boolean {
        val removed: PendingRequest
        synchronized(lock) {
            expireLocked()
            val req = pendingRequest?.takeIf { it.requestId == requestId } ?: return false
            removed = req
            pendingRequest = null
            if (req.fromHostOffer) hostOffer = null
            declinedRequests[req.requestId] = clockMs() + DECLINED_RETENTION_MS
            publishLocked()
        }
        listeners.forEach {
            runCatching { it.onConsentCleared(removed.requestId) }
            runCatching { it.onRequestDeclined(removed, EndReason.DECLINED) }
        }
        return true
    }

    fun cancelControllerRequest(requestId: String, controllerId: String): Boolean {
        val removed: PendingRequest
        synchronized(lock) {
            expireLocked()
            val req = pendingRequest?.takeIf { it.requestId == requestId && it.controllerId == controllerId } ?: return false
            removed = req
            pendingRequest = null
            if (req.fromHostOffer) hostOffer = null
            publishLocked()
        }
        listeners.forEach {
            runCatching { it.onConsentCleared(removed.requestId) }
            runCatching { it.onRequestDeclined(removed, EndReason.DECLINED) }
        }
        return true
    }

    /** Polled by the waiting controller to learn whether the owner approved, declined, or timed out. */
    fun pollRequestStatus(requestId: String, controllerId: String): PollStatus {
        var expiredConsent: PendingRequest? = null
        val result: PollStatus = synchronized(lock) {
            val prevReq = pendingRequest
            expireLocked()
            if (prevReq != null && pendingRequest == null) {
                expiredConsent = prevReq
                publishLocked()
            }
            activeSession?.takeIf { it.requestId == requestId && it.controllerId == controllerId }?.let {
                return@synchronized PollStatus.Approved(it.grant, it.permission)
            }
            pendingRequest?.takeIf { it.requestId == requestId && it.controllerId == controllerId }?.let {
                return@synchronized PollStatus.Waiting
            }
            if (declinedRequests.containsKey(requestId)) PollStatus.Declined else PollStatus.Expired
        }
        expiredConsent?.let { req ->
            listeners.forEach {
                runCatching { it.onConsentCleared(req.requestId) }
                runCatching { it.onRequestDeclined(req, EndReason.EXPIRED) }
            }
        }
        return result
    }

    /**
     * Scenario B2: Owner confirmed a one-time Tailcat Remote Assist invitation.
     * Creates a memory-only guest credential (never saved to TrustStore) bound strictly to this assist session.
     */
    fun approveTemporaryGuest(
        info: PairingRegistry.DeviceInfo,
        peerKey: String,
        permission: Permission = temporaryInvitePermission(),
        screenUnlocked: Boolean = true,
    ): TemporaryGuest? {
        val guest: TemporaryGuest
        val session: ActiveSession
        synchronized(lock) {
            expireLocked()
            if (!screenUnlocked || activeSession != null) return null
            pendingRequest = null
            hostOffer = null
            reconnecting = false
            ownerTouchUntilMs = 0L
            lastEndReason = null
            val deviceId = "assist-guest-${UUID.randomUUID()}"
            val cleanName = PairingRegistry.sanitizeField(info.name).ifBlank { "Guest controller" }
            val token = randomHex(32)
            val grant = randomHex(32)
            val nowWall = wallClockMs()
            val device = PairingRegistry.TrustedDevice(
                id = deviceId,
                name = cleanName,
                tokenHash = "",
                pairedAtMs = nowWall,
                lastSeenAtMs = nowWall,
                platform = PairingRegistry.sanitizeField(info.platform),
                model = PairingRegistry.sanitizeField(info.model),
                os = PairingRegistry.sanitizeField(info.os),
                client = PairingRegistry.sanitizeField(info.client),
                via = PairingRegistry.Via.CODE,
                accountlessKey = peerKey,
            )
            guest = TemporaryGuest(token = token, device = device, grant = grant, permission = permission, peerKey = peerKey)
            session = ActiveSession(
                grant = grant,
                requestId = randomHex(16),
                controllerId = deviceId,
                controllerName = cleanName,
                permission = permission,
                paused = false,
                startedAtMs = nowWall,
                temporaryGuest = true,
                accountlessPeerKey = peerKey,
                initiator = Initiator.INVITE,
            )
            tempGuest = guest
            activeSession = session
            publishLocked()
        }
        listeners.forEach {
            runCatching { it.onTemporaryPeersChanged() }
            runCatching { it.onSessionChanged(session) }
        }
        return guest
    }

    /** Authenticates a temporary guest token; ONLY valid for Remote Assist while the guest session is live. */
    fun authenticateTemporaryGuest(token: String?): PairingRegistry.TrustedDevice? = synchronized(lock) {
        if (token.isNullOrEmpty()) return null
        val guest = tempGuest ?: return null
        if (activeSession?.temporaryGuest != true) return null
        if (constantTimeEquals(guest.token, token)) guest.device else null
    }

    fun isTemporaryGuest(deviceId: String): Boolean = synchronized(lock) {
        tempGuest?.device?.id == deviceId
    }

    fun temporaryAccountlessKeys(): List<String> = synchronized(lock) {
        val key = tempGuest?.peerKey?.takeIf { it.isNotEmpty() && activeSession?.temporaryGuest == true }
        if (key != null) listOf(key) else emptyList()
    }

    /** Constant-time verification of the single-use assist grant for a specific controller identity. */
    fun verifyGrant(controllerId: String, grant: String?): ActiveSession? = synchronized(lock) {
        if (grant.isNullOrEmpty()) return null
        val current = activeSession ?: return null
        if (current.controllerId != controllerId) return null
        if (constantTimeEquals(current.grant, grant)) current else null
    }

    fun isActiveGrant(grant: String?): Boolean = synchronized(lock) {
        val current = activeSession ?: return false
        !grant.isNullOrEmpty() && constantTimeEquals(current.grant, grant)
    }

    fun currentActive(): ActiveSession? = synchronized(lock) { activeSession }

    fun togglePause(): ActiveSession? {
        val updated: ActiveSession
        synchronized(lock) {
            val current = activeSession ?: return null
            updated = current.copy(paused = !current.paused)
            activeSession = updated
            publishLocked()
        }
        listeners.forEach {
            runCatching { it.onSessionChanged(updated) }
            runCatching { it.onPauseChanged(updated, updated.paused) }
        }
        return updated
    }

    fun setPermission(permission: Permission): ActiveSession? {
        val updated: ActiveSession
        synchronized(lock) {
            val current = activeSession ?: return null
            if (current.permission == permission) return current
            updated = current.copy(permission = permission)
            activeSession = updated
            publishLocked()
        }
        listeners.forEach {
            runCatching { it.onSessionChanged(updated) }
            runCatching { it.onPermissionChanged(updated, updated.permission) }
        }
        return updated
    }

    fun setReconnecting(isReconnecting: Boolean) {
        synchronized(lock) {
            if (activeSession == null) {
                reconnecting = false
            } else {
                reconnecting = isReconnecting
            }
            publishLocked()
        }
    }

    fun noteOwnerTouch() {
        synchronized(lock) {
            if (activeSession == null) return
            ownerTouchUntilMs = clockMs() + OWNER_TOUCH_BANNER_MS
            publishLocked()
        }
    }

    /** Ends the active assist session (and/or pending consent) immediately and destroys all temporary credentials. */
    fun endSession(reason: EndReason) {
        var ended: ActiveSession? = null
        var hadGuest = false
        var clearedConsent: PendingRequest? = null
        synchronized(lock) {
            pendingRequest?.let {
                clearedConsent = it
                declinedRequests[it.requestId] = clockMs() + DECLINED_RETENTION_MS
                pendingRequest = null
            }
            if (reason == EndReason.SCREEN_LOCKED || reason == EndReason.SERVICE_STOPPED) {
                hostOffer = null
            }
            ended = activeSession
            activeSession = null
            reconnecting = false
            ownerTouchUntilMs = 0L
            hadGuest = tempGuest != null
            tempGuest = null
            if (ended != null) {
                lastEndReason = reason
                endedAtMs = clockMs()
            }
            publishLocked()
        }
        clearedConsent?.let { req ->
            listeners.forEach {
                runCatching { it.onConsentCleared(req.requestId) }
                if (reason == EndReason.SCREEN_LOCKED || reason == EndReason.DECLINED || reason == EndReason.EXPIRED) {
                    runCatching { it.onRequestDeclined(req, reason) }
                }
            }
        }
        if (hadGuest) {
            listeners.forEach { runCatching { it.onTemporaryPeersChanged() } }
        }
        ended?.let { session ->
            val durationMs = (wallClockMs() - session.startedAtMs).coerceAtLeast(0L)
            listeners.forEach {
                runCatching { it.onSessionChanged(null) }
                runCatching { it.onSessionEnded(session, reason, durationMs) }
            }
        }
    }

    /** Called immediately on ACTION_SCREEN_OFF or Keyguard lock. */
    fun onScreenLocked() {
        val hasWork = synchronized(lock) { activeSession != null || pendingRequest != null || hostOffer != null }
        if (hasWork) endSession(EndReason.SCREEN_LOCKED)
    }

    /** Called when one trusted controller (or all trusted controllers when deviceId is null) is revoked. */
    fun onDeviceRevoked(deviceId: String?) {
        var endActive = false
        var clearedConsent: PendingRequest? = null
        synchronized(lock) {
            val active = activeSession
            if (active != null && !active.temporaryGuest && (deviceId == null || active.controllerId == deviceId)) {
                endActive = true
            }
            val offer = hostOffer
            if (offer != null && (deviceId == null || offer.targetDeviceId == deviceId)) {
                hostOffer = null
            }
            if (!endActive) {
                val pending = pendingRequest
                if (pending != null && (deviceId == null || pending.controllerId == deviceId)) {
                    clearedConsent = pending
                    declinedRequests[pending.requestId] = clockMs() + DECLINED_RETENTION_MS
                    pendingRequest = null
                }
                publishLocked()
            }
        }
        if (endActive) {
            endSession(EndReason.OWNER)
        } else {
            clearedConsent?.let { req ->
                listeners.forEach {
                    runCatching { it.onConsentCleared(req.requestId) }
                    runCatching { it.onRequestDeclined(req, EndReason.OWNER) }
                }
            }
        }
    }

    /** Periodic maintenance: expires timed-out requests/offers and clears the brief "Ended" banner state. */
    fun tick() {
        var expiredConsent: PendingRequest? = null
        synchronized(lock) {
            val prevReq = pendingRequest
            expireLocked()
            if (prevReq != null && pendingRequest == null) expiredConsent = prevReq
            publishLocked()
        }
        expiredConsent?.let { req ->
            listeners.forEach {
                runCatching { it.onConsentCleared(req.requestId) }
                runCatching { it.onRequestDeclined(req, EndReason.EXPIRED) }
            }
        }
    }

    private fun expireLocked() {
        val now = clockMs()
        pendingRequest?.let { req ->
            if (now >= req.expiresAtMs) {
                pendingRequest = null
                if (req.fromHostOffer) hostOffer = null
            }
        }
        hostOffer?.let { offer ->
            if (now >= offer.expiresAtMs && pendingRequest == null) {
                hostOffer = null
            }
        }
        val it = declinedRequests.entries.iterator()
        while (it.hasNext()) {
            if (now >= it.next().value) it.remove()
        }
        if (activeSession == null && lastEndReason != null && now - endedAtMs >= ENDED_BANNER_MS) {
            lastEndReason = null
            endedAtMs = 0L
        }
    }

    private fun publishLocked() {
        val now = clockMs()
        val active = activeSession
        val phase = when {
            active != null && reconnecting -> Phase.RECONNECTING
            active != null && active.paused -> Phase.PAUSED
            active != null -> Phase.ACTIVE
            pendingRequest != null -> Phase.PENDING_CONSENT
            hostOffer != null -> Phase.WAITING_OFFER
            lastEndReason != null && now - endedAtMs < ENDED_BANNER_MS -> Phase.ENDED
            else -> Phase.IDLE
        }
        _state.value = UiState(
            phase = phase,
            pendingRequest = pendingRequest,
            hostOffer = hostOffer,
            active = active,
            reconnecting = reconnecting && active != null,
            ownerTouching = active != null && now < ownerTouchUntilMs,
            lastEndReason = lastEndReason,
            endedAtMs = endedAtMs,
            capsuleExcluded = capsuleExcluded,
            exclusionMethod = exclusionMethod,
        )
    }

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    companion object {
        const val REQUEST_LIFETIME_MS = 60_000L
        const val OFFER_LIFETIME_MS = 180_000L
        const val ENDED_BANNER_MS = 2_400L
        const val OWNER_TOUCH_BANNER_MS = 1_500L
        private const val DECLINED_RETENTION_MS = 30_000L

        fun isScreenUnlocked(context: Context): Boolean = runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            val km = context.getSystemService(KeyguardManager::class.java)
            (pm == null || pm.isInteractive) && (km == null || !km.isKeyguardLocked)
        }.getOrDefault(false)

        private fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        fun formatTimer(ms: Long): String {
            val totalSec = (ms / 1_000L).coerceAtLeast(0L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        }
    }
}
