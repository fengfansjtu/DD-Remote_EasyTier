// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Process
import android.os.UserHandle
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Explicit allowlist of apps controllers can see and open across the host profile and active secondary
 * profiles (app clones, work profiles, private spaces).
 *
 * Host-profile entries are stored as `"pkg"`; secondary-profile entries as `"pkg@u<userId>"`.
 * Newly installed apps and new clones are never auto-allowed.
 */
class AppPolicyStore(context: Context, preferencesName: String = "remote_app_policy") {
    fun interface PolicyListener {
        fun onPolicyChanged()
    }

    private val appContext = context.applicationContext
    private val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    @Volatile private var allowed: Set<String>
    private val listeners = CopyOnWriteArraySet<PolicyListener>()

    init {
        val stored = preferences.getStringSet(KEY_PACKAGES, emptySet()).orEmpty().toSet()
        // One-time migration from legacy allow_all toggle: snapshot current host launcher apps into
        // an explicit allowlist and remove the legacy flag so future installs stay closed by default.
        if (preferences.getBoolean(LEGACY_KEY_ALL, false)) {
            val migrated = stored + queryHostLauncherPackages()
            allowed = migrated
            preferences.edit()
                .putStringSet(KEY_PACKAGES, migrated)
                .remove(LEGACY_KEY_ALL)
                .apply()
        } else {
            allowed = stored
        }
    }

    fun addListener(listener: PolicyListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: PolicyListener) {
        listeners.remove(listener)
    }

    /** The explicit app keys controllers can open (`"pkg"` for host user, `"pkg@u<id>"` for secondary profiles). */
    fun allowedAppKeys(): Set<String> = allowed

    fun setAllowedAppKeys(keys: Set<String>) {
        synchronized(this) {
            if (allowed == keys) return
            allowed = keys.toSet()
            preferences.edit().putStringSet(KEY_PACKAGES, allowed).apply()
        }
        listeners.forEach { it.onPolicyChanged() }
    }

    fun isAppAllowed(packageName: String, userId: Int = hostUserId()): Boolean =
        allowed.contains(appPolicyKey(packageName, userId))

    private fun queryHostLauncherPackages(): Set<String> = runCatching {
        appContext.packageManager.hostLauncherActivities()
            .map { it.activityInfo.packageName }
            .filter { it != appContext.packageName }
            .toSet()
    }.getOrDefault(emptySet())

    companion object {
        private const val KEY_PACKAGES = "allowed_packages"
        private const val LEGACY_KEY_ALL = "allow_all"
    }
}

internal const val ANDROID_PER_USER_RANGE = 100_000

internal fun userIdOfUid(uid: Int): Int = if (uid < 0) 0 else uid / ANDROID_PER_USER_RANGE

internal fun hostUserId(): Int = userIdOfUid(Process.myUid())

internal fun appPolicyKey(packageName: String, userId: Int, hostUser: Int = hostUserId()): String =
    if (userId == hostUser) packageName else "$packageName@u$userId"

internal fun appPolicyPackage(key: String): String =
    key.substringBefore("@u")

internal fun appPolicyUser(key: String, hostUser: Int = hostUserId()): Int {
    val idx = key.lastIndexOf("@u")
    if (idx <= 0 || idx + 2 >= key.length) return hostUser
    return key.substring(idx + 2).toIntOrNull()?.takeIf { it >= 0 } ?: hostUser
}

// Filter before deduplication: two profiles can expose identical flattened component names.
internal fun PackageManager.hostLauncherActivities(): List<ResolveInfo> {
    val user = Process.myUserHandle()
    return queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .filter { entry ->
            val uid = entry.activityInfo?.applicationInfo?.uid ?: return@filter false
            uid >= 0 && UserHandle.getUserHandleForUid(uid) == user
        }
}

internal fun Context.selfTestComponent(): ComponentName? {
    if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null
    val component = ComponentName(packageName, "$packageName.TestActivity")
    return try {
        packageManager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
        component
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
