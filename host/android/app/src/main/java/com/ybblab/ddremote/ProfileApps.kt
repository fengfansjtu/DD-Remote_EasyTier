// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

/**
 * Host-side model for active Android profiles and secondary-profile launcher entries reported by the engine,
 * plus localized profile naming and consistent corner-badge icon rendering.
 */
enum class ProfileKind(val wire: String) {
    MAIN("main"),
    CLONE("clone"),
    WORK("work"),
    PRIVATE("private"),
    OTHER("other");

    companion object {
        fun of(wire: String?): ProfileKind = entries.firstOrNull { it.wire == wire } ?: OTHER
    }
}

data class AppProfile(
    val id: Int,
    val name: String,
    val kind: ProfileKind,
    val running: Boolean,
)

data class ProfileApp(
    val component: String,
    val packageName: String,
    val userId: Int,
)

data class ProfileSnapshot(
    val engineUser: Int,
    val profiles: List<AppProfile>,
    val apps: List<ProfileApp>,
) {
    fun profileOf(userId: Int): AppProfile? = profiles.firstOrNull { it.id == userId }
}

/** Queries active profiles and their secondary launcher entries from the shell engine. */
internal fun EngineBridge.profileSnapshot(): ProfileSnapshot {
    val fallbackUser = hostUserId()
    val fallback = ProfileSnapshot(
        engineUser = fallbackUser,
        profiles = listOf(AppProfile(fallbackUser, "", ProfileKind.MAIN, true)),
        apps = emptyList(),
    )
    if (!ready()) return fallback
    return runCatching {
        val json = call("launcher_apps").json
        if (!json.optBoolean("ok")) return fallback
        val engineUser = json.optInt("engineUser", fallbackUser)
        val profileArray = json.optJSONArray("profiles")
        val profiles = if (profileArray == null) emptyList() else (0 until profileArray.length()).mapNotNull { i ->
            val p = profileArray.optJSONObject(i) ?: return@mapNotNull null
            val id = p.optInt("id", -1)
            if (id < 0) null
            else AppProfile(
                id = id,
                name = p.optString("name"),
                kind = ProfileKind.of(p.optString("kind")),
                running = p.optBoolean("running", id == engineUser),
            )
        }
        val appArray = json.optJSONArray("apps")
        val apps = if (appArray == null) emptyList() else (0 until appArray.length()).mapNotNull { i ->
            val a = appArray.optJSONObject(i) ?: return@mapNotNull null
            val component = a.optString("component")
            val pkg = a.optString("pkg")
            val user = a.optInt("user", -1)
            if (component.isEmpty() || pkg.isEmpty() || user < 0) null
            else ProfileApp(component = component, packageName = pkg, userId = user)
        }
        val normalizedProfiles = profiles.ifEmpty {
            listOf(AppProfile(engineUser, "", ProfileKind.MAIN, true))
        }
        ProfileSnapshot(engineUser = engineUser, profiles = normalizedProfiles, apps = apps)
    }.getOrDefault(fallback)
}

/**
 * Localized display name for a profile tab or label. Standard profile kinds map to localized names
 * ("应用分身" / "Clone", "工作资料" / "Work", "隐私空间" / "Private"); if multiple secondary profiles
 * share the same kind or the kind is OTHER, the system name disambiguates them.
 */
internal fun Context.profileDisplayName(profile: AppProfile, allProfiles: List<AppProfile>): String {
    if (profile.kind == ProfileKind.MAIN) return getString(R.string.ui_profile_main)
    val base = profileKindLabel(profile.kind)
    val duplicates = allProfiles.count { it.kind == profile.kind } > 1
    val rawName = profile.name.trim()
    return when {
        profile.kind == ProfileKind.OTHER -> rawName.ifEmpty { base }
        duplicates && rawName.isNotEmpty() && !rawName.equals(base, ignoreCase = true) -> "$base · $rawName"
        duplicates -> "$base ${profile.id}"
        else -> base
    }
}

internal fun Context.profileKindLabel(kind: ProfileKind): String = when (kind) {
    ProfileKind.MAIN -> getString(R.string.ui_profile_main)
    ProfileKind.CLONE -> getString(R.string.ui_profile_clone)
    ProfileKind.WORK -> getString(R.string.ui_profile_work)
    ProfileKind.PRIVATE -> getString(R.string.ui_profile_private)
    ProfileKind.OTHER -> getString(R.string.ui_profile_other)
}

internal fun Context.profileBadgeLabel(profile: AppProfile?, allProfiles: List<AppProfile> = emptyList()): String {
    if (profile == null || profile.kind == ProfileKind.MAIN) return ""
    return profileDisplayName(profile, allProfiles)
}

/** Renders [icon] into a square ARGB_8888 bitmap, adding a crisp corner badge for secondary profiles. */
internal fun renderProfileIconBitmap(icon: Drawable?, kind: ProfileKind, sizePx: Int = 96): Bitmap? {
    if (icon == null || sizePx <= 0) return null
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    icon.setBounds(0, 0, sizePx, sizePx)
    icon.draw(canvas)
    if (kind != ProfileKind.MAIN) {
        drawProfileCornerBadge(canvas, kind, sizePx)
    }
    return bitmap
}

internal fun Context.badgedProfileDrawable(icon: Drawable?, kind: ProfileKind, sizePx: Int = 96): Drawable? {
    if (icon == null || kind == ProfileKind.MAIN) return icon
    val bitmap = renderProfileIconBitmap(icon, kind, sizePx) ?: return icon
    return BitmapDrawable(resources, bitmap)
}

private fun drawProfileCornerBadge(canvas: Canvas, kind: ProfileKind, sizePx: Int) {
    val s = sizePx.toFloat()
    val radius = s * 0.20f
    val ring = s * 0.032f
    val cx = s - radius - ring * 0.6f
    val cy = s - radius - ring * 0.6f

    val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    canvas.drawCircle(cx, cy, radius + ring, ringPaint)

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = when (kind) {
            ProfileKind.CLONE -> Color.rgb(0xEA, 0x58, 0x0C)
            ProfileKind.WORK -> Color.rgb(0x25, 0x63, 0xEB)
            ProfileKind.PRIVATE -> Color.rgb(0x7C, 0x3A, 0xED)
            else -> Color.rgb(0x47, 0x55, 0x69)
        }
        style = Paint.Style.FILL
    }
    canvas.drawCircle(cx, cy, radius, fillPaint)

    val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = (s * 0.032f).coerceAtLeast(1.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val g = radius * 0.56f
    when (kind) {
        ProfileKind.CLONE -> {
            // Two overlapping rounded squares representing an app clone.
            val back = RectF(cx - g * 0.95f, cy - g * 0.95f, cx + g * 0.22f, cy + g * 0.22f)
            canvas.drawRoundRect(back, g * 0.28f, g * 0.28f, glyphPaint)
            val front = RectF(cx - g * 0.12f, cy - g * 0.12f, cx + g * 0.95f, cy + g * 0.95f)
            val fillBg = Paint(fillPaint)
            canvas.drawRoundRect(front, g * 0.28f, g * 0.28f, fillBg)
            canvas.drawRoundRect(front, g * 0.28f, g * 0.28f, glyphPaint)
        }
        ProfileKind.WORK -> {
            // Briefcase body + handle.
            val body = RectF(cx - g * 0.92f, cy - g * 0.35f, cx + g * 0.92f, cy + g * 0.85f)
            canvas.drawRoundRect(body, g * 0.26f, g * 0.26f, glyphPaint)
            val handle = RectF(cx - g * 0.40f, cy - g * 0.82f, cx + g * 0.40f, cy - g * 0.35f)
            canvas.drawRoundRect(handle, g * 0.2f, g * 0.2f, glyphPaint)
        }
        ProfileKind.PRIVATE -> {
            // Padlock body + shackle.
            val body = RectF(cx - g * 0.72f, cy - g * 0.12f, cx + g * 0.72f, cy + g * 0.85f)
            canvas.drawRoundRect(body, g * 0.24f, g * 0.24f, glyphPaint)
            val shackle = RectF(cx - g * 0.44f, cy - g * 0.85f, cx + g * 0.44f, cy + g * 0.18f)
            canvas.drawArc(shackle, 180f, 180f, false, glyphPaint)
        }
        else -> {
            // Simple profile silhouette dot + shoulders.
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
            canvas.drawCircle(cx, cy - g * 0.38f, g * 0.32f, dotPaint)
            val arc = RectF(cx - g * 0.78f, cy + g * 0.08f, cx + g * 0.78f, cy + g * 1.1f)
            canvas.drawArc(arc, 200f, 140f, false, glyphPaint)
        }
    }
}
