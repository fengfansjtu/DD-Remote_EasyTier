// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.tailnet

/** Serialized with interface publication. A new helper already has fresh sockets. */
internal class RebindRequest {
    private var nextAttemptAt = 0L
    var pending = false
        private set

    fun started(now: Long) {
        pending = false
        nextAttemptAt = now + COOLDOWN_MS
    }

    fun request() {
        pending = true
    }

    fun ready(now: Long, route: String, blocked: Boolean): Boolean =
        pending && route.isNotBlank() && !blocked && now >= nextAttemptAt

    fun sent(now: Long) {
        pending = false
        nextAttemptAt = now + COOLDOWN_MS
    }

    private companion object {
        const val COOLDOWN_MS = 3_000L
    }
}
