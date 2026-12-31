// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

/** Distinguishes permanent system permission denials from transient virtual-display startup failures. */
internal enum class DisplayStartFailure(val reason: String, val permanent: Boolean) {
    PERMISSION_DENIED("display_permission_denied", permanent = true),
    UNAVAILABLE("display_unavailable", permanent = false),
}

/** Published under the display lock. Auth replies can read it without taking that lock. */
internal class DisplayFailureRecord(private val engine: Any, private val failure: DisplayStartFailure) {
    fun forEngine(current: Any?): DisplayStartFailure? = failure.takeIf { current === engine }
}

internal object DisplayFailure {
    private val permissionMarkers = listOf(
        "ADD_TRUSTED_DISPLAY",
        "ADD_ALWAYS_UNLOCKED_DISPLAY",
        "CREATE_VIRTUAL_DISPLAY",
        "INTERNAL_SYSTEM_WINDOW",
        "CAPTURE_VIDEO_OUTPUT",
        "CAPTURE_SECURE_VIDEO_OUTPUT",
        "trusted display",
        "always unlocked",
        "display group",
    )

    fun classifyStartError(error: String?): DisplayStartFailure {
        val text = error?.trim().orEmpty()
        if (text.startsWith("SecurityException")) {
            if (permissionMarkers.any { text.contains(it, ignoreCase = true) }) {
                return DisplayStartFailure.PERMISSION_DENIED
            }
            if (text.contains("createVirtualDisplay", ignoreCase = true) &&
                text.contains("permission", ignoreCase = true)
            ) {
                return DisplayStartFailure.PERMISSION_DENIED
            }
        }
        return DisplayStartFailure.UNAVAILABLE
    }
}
