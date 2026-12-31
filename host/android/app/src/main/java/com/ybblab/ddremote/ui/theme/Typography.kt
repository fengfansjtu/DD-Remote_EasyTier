// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.sp

/**
 * Unified Apple iOS HIG-inspired 4-tier type scale shared across every screen:
 * - displayLarge, 24sp SemiBold tnum: primary numeric readout / live timer;
 * - headlineLarge, 21sp SemiBold: page header title;
 * - titleLarge, 16sp SemiBold: card headline / modal title;
 * - bodyLarge / titleMedium / titleSmall, 15sp: unified list rows and primary copy (Medium for titles, Normal for prose);
 * - bodySmall / labelLarge, 13sp: unified subtitles, values, and inline actions;
 * - labelMedium / labelSmall, 12sp: quiet section headers, metadata labels, and timestamps.
 */
fun appTypography(): Typography {
    val medium = FontWeight(500)
    val semibold = FontWeight(600)
    val metric = TextStyle(fontWeight = semibold, fontSize = 24.sp, lineHeight = 29.sp, letterSpacing = (-0.45).sp,
        fontFeatureSettings = "tnum")
    val page = TextStyle(fontWeight = semibold, fontSize = 21.sp, lineHeight = 26.sp, letterSpacing = (-0.3).sp, lineBreak = LineBreak.Heading)
    val large = TextStyle(fontWeight = semibold, fontSize = 16.sp, lineHeight = 21.sp, letterSpacing = (-0.2).sp, lineBreak = LineBreak.Heading)
    val row = TextStyle(fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = (-0.1).sp)
    val rowTitle = row.copy(fontWeight = medium)
    val small = TextStyle(fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp,
        fontFeatureSettings = "tnum")
    val smallStrong = small.copy(fontWeight = medium)
    val caption = TextStyle(fontWeight = medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp, fontFeatureSettings = "tnum")
    return Typography(
        displayLarge = metric, displayMedium = metric, displaySmall = page,
        headlineLarge = page, headlineMedium = large, headlineSmall = large,
        titleLarge = large, titleMedium = rowTitle, titleSmall = rowTitle,
        bodyLarge = row, bodyMedium = row, bodySmall = small,
        labelLarge = smallStrong, labelMedium = caption, labelSmall = caption
    )
}

/**
 * Neutral text inks, soft tinted fills, and the live-status green shared across every screen.
 */
object Ink {
    val primary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface
    val secondary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurfaceVariant
    val tertiary: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    val fill: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.048f)
    /** The sunken track of a segmented control, slightly deeper than [fill] so its raised thumb stands out. */
    val track: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.065f)
    val cardBorder: Color @Composable @ReadOnlyComposable get() = LightCardBorder
    val live: Color @Composable @ReadOnlyComposable get() = StatusSuccess
    val liveSoft: Color @Composable @ReadOnlyComposable get() = live.copy(alpha = 0.11f)
}
