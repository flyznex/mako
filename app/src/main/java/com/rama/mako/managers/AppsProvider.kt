package com.rama.mako.managers

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.UserHandle
import android.os.UserManager
import androidx.annotation.ChecksSdkIntAtLeast
import java.io.File

class AppsProvider(private val context: Context) {

    sealed class AppEntry(
        val packageName: String,
        label: Lazy<String>,
        val userHandle: UserHandle,
        val profileInitial: String?
    ) {
        // Reading a name opens the resources of its app, which adds up for a whole list.
        val label: String by label
        val key: String by lazy { PrefsManager.FileKeys.appKey(this) }
        val isWorkProfile: Boolean = userHandle.hashCode() != 0
        val displayLabel: String get() = label
    }

    class ActivityEntry(
        packageName: String,
        label: Lazy<String>,
        userHandle: UserHandle,
        val activityInfo: LauncherActivityInfo,
        profileInitial: String?
    ) : AppEntry(packageName, label, userHandle, profileInitial) {
        // ApplicationInfo.minSdkVersion only exists starting API 24 (N).
        val minSdkVersion: Int
            get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                activityInfo.applicationInfo.minSdkVersion
            } else 0

        val targetSdkVersion: Int
            get() = activityInfo.applicationInfo.targetSdkVersion
    }

    class ShortcutEntry(
        packageName: String,
        label: Lazy<String>,
        userHandle: UserHandle,
        profileInitial: String?,
        val shortcutId: String,
        val shortcutInfo: ShortcutInfo,
        val isPinned: Boolean = false
    ) : AppEntry(packageName, label, userHandle, profileInitial)

    private val launcherApps =
        context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
    private val iconCache = mutableMapOf<String, Drawable>()
    private val appSizeCache = mutableMapOf<String, Long>()
    private val userManager = context.getSystemService(Context.USER_SERVICE) as UserManager

    fun getAll(includeDynamicShortcuts: Boolean = true): List<AppEntry> {
        return userManager.userProfiles.flatMap { userHandle ->
            val profileInitial = getProfileInitial(userHandle)

            val activities = try {
                launcherApps.getActivityList(null, userHandle)
            } catch (e: SecurityException) {
                emptyList()
            } catch (e: IllegalStateException) {
                emptyList()
            }

            val appEntries = activities.map { info ->
                ActivityEntry(
                    packageName = info.applicationInfo.packageName,
                    label = lazy { localizedActivityLabel(info) },
                    userHandle = userHandle,
                    activityInfo = info,
                    profileInitial = profileInitial
                )
            }

            val pinnedShortcutEntries = getPinnedShortcutEntries(userHandle, profileInitial)

            val dynamicShortcutEntries = if (includeDynamicShortcuts) {
                val appsByPackage = appEntries.groupBy { it.packageName }
                    .mapValues { (_, entries) -> entries.first() }
                val pinnedKeys = pinnedShortcutEntries.mapTo(HashSet()) { it.packageName to it.shortcutId }
                getDynamicShortcutEntries(userHandle, profileInitial, appsByPackage, pinnedKeys)
            } else {
                emptyList()
            }

            appEntries + pinnedShortcutEntries + dynamicShortcutEntries
        }
    }

    // Includes disabled apps: they are not listed, but keep their group and custom name.
    fun getInstalledPackages(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            @Suppress("DEPRECATION")
            context.packageManager
                .queryIntentActivities(intent, PackageManager.GET_DISABLED_COMPONENTS)
                .mapNotNullTo(HashSet()) { it.activityInfo?.packageName }
        }.getOrDefault(emptySet())
    }

    fun launch(app: AppEntry): Boolean {
        return try {
            when (app) {
                is ActivityEntry -> launcherApps.startMainActivity(
                    app.activityInfo.componentName,
                    app.userHandle,
                    null,
                    null
                )

                is ShortcutEntry -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
                    launcherApps.startShortcut(app.shortcutInfo, null, null)
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun openAppDetails(app: ActivityEntry): Boolean {
        return try {
            launcherApps.startAppDetailsActivity(
                app.activityInfo.componentName,
                app.userHandle,
                null,
                null
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    fun getIcon(app: AppEntry): Drawable {
        return iconCache.getOrPut(appCacheKey(app)) {
            when (app) {
                is ActivityEntry ->
                    app.activityInfo.getIcon(context.resources.displayMetrics.densityDpi)

                is ShortcutEntry -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                        context.packageManager.defaultActivityIcon
                    } else {
                        launcherApps.getShortcutIconDrawable(
                            app.shortcutInfo,
                            context.resources.displayMetrics.densityDpi
                        ) ?: context.packageManager.defaultActivityIcon
                    }
                }
            }
        }
    }

    fun unpinShortcut(shortcut: ShortcutEntry): Boolean {
        if (!hasShortcutHostPermission()) return false
        return try {
            val query = LauncherApps.ShortcutQuery().apply {
                setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
                setPackage(shortcut.packageName)
            }
            val remainingIds = launcherApps
                .getShortcuts(query, shortcut.userHandle)
                .orEmpty()
                .asSequence()
                .map { it.id }
                .filter { it != shortcut.shortcutId }
                .toList()

            launcherApps.pinShortcuts(
                shortcut.packageName,
                remainingIds,
                shortcut.userHandle
            )
            iconCache.remove(appCacheKey(shortcut))
            true
        } catch (e: Exception) {
            false
        }
    }

    // Size on disk of the installed APK(s) (base + splits). Cached since it
    // requires file stat calls and only changes when an app is updated.
    fun getAppSizeBytes(app: AppEntry): Long {
        val key = appCacheKey(app)
        return appSizeCache.getOrPut(key) {
            runCatching {
                val info = when (app) {
                    is ActivityEntry -> app.activityInfo.applicationInfo
                    is ShortcutEntry -> return@runCatching 0L
                }
                var total = File(info.sourceDir).length()
                info.splitSourceDirs?.forEach { split ->
                    total += File(split).length()
                }
                total
            }.getOrDefault(0L)
        }
    }

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.O)
    fun hasShortcutHostPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                launcherApps.hasShortcutHostPermission()

    private fun resolveShortcutLabel(shortcut: ShortcutInfo): String =
        shortcut.shortLabel?.toString()
            ?.ifBlank { null }
            ?: shortcut.longLabel?.toString()
                ?.ifBlank { null }
            ?: shortcut.id

    private fun getPinnedShortcutEntries(
        userHandle: UserHandle,
        profileInitial: String?
    ): List<ShortcutEntry> {
        if (!hasShortcutHostPermission()) return emptyList()

        val query = LauncherApps.ShortcutQuery().apply {
            setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
        }
        return runCatching {
            launcherApps.getShortcuts(query, userHandle).orEmpty().map { shortcut ->
                val shortcutId = shortcut.id
                val label = resolveShortcutLabel(shortcut)
                ShortcutEntry(
                    packageName = shortcut.`package`,
                    label = lazyOf(label),
                    userHandle = userHandle,
                    profileInitial = profileInitial,
                    shortcutId = shortcutId,
                    shortcutInfo = shortcut,
                    isPinned = true
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun getDynamicShortcutEntries(
        userHandle: UserHandle,
        profileInitial: String?,
        appsByPackage: Map<String, ActivityEntry>,
        pinnedShortcutKeys: Set<Pair<String, String>>
    ): List<ShortcutEntry> {
        if (!hasShortcutHostPermission()) return emptyList()

        val query = LauncherApps.ShortcutQuery().apply {
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC
            )
        }
        return runCatching {
            launcherApps.getShortcuts(query, userHandle).orEmpty()
                .filter { (it.`package` to it.id) !in pinnedShortcutKeys }
                .map { shortcut ->
                    val shortcutId = shortcut.id
                    val shortcutLabel = resolveShortcutLabel(shortcut)
                    val app = appsByPackage[shortcut.`package`]
                    val combinedLabel = lazy {
                        if (app != null) "${app.label}: $shortcutLabel" else shortcutLabel
                    }
                    ShortcutEntry(
                        packageName = shortcut.`package`,
                        label = combinedLabel,
                        userHandle = userHandle,
                        profileInitial = profileInitial,
                        shortcutId = shortcutId,
                        shortcutInfo = shortcut,
                        isPinned = false
                    )
                }
        }.getOrDefault(emptyList())
    }

    private fun localizedActivityLabel(info: LauncherActivityInfo): String {
        return try {
            val pm = context.packageManager
            val activityInfo = pm.getActivityInfo(info.componentName, 0)
            val appInfo = activityInfo.applicationInfo

            val res = pm.getResourcesForApplication(appInfo)

            val labelRes =
                if (activityInfo.labelRes != 0) activityInfo.labelRes else appInfo.labelRes
            if (labelRes != 0) res.getText(labelRes).toString() else info.label.toString()
        } catch (e: Throwable) {
            info.label.toString()
        }
    }

    private fun appCacheKey(app: AppEntry): String =
        when (app) {
            is ActivityEntry -> "${app.packageName}:${app.userHandle.hashCode()}"
            is ShortcutEntry ->
                "shortcut:${app.packageName}:${app.shortcutId}:${app.userHandle.hashCode()}"
        }

    fun profileStates(): List<Any> = userManager.userProfiles.map { handle ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) handle
        else Triple(
            handle,
            userManager.isQuietModeEnabled(handle),
            userManager.isUserUnlocked(handle)
        )
    }

    fun getPrivateProfileHandle(): UserHandle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null

        return userManager.userProfiles.firstOrNull { handle ->
            runCatching {
                launcherApps.getLauncherUserInfo(handle)?.userType ==
                        UserManager.USER_TYPE_PROFILE_PRIVATE
            }.getOrDefault(false)
        }
    }

    fun hasPrivateSpace(): Boolean = getPrivateProfileHandle() != null

    fun isPrivateSpaceLocked(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null

        val handle = getPrivateProfileHandle() ?: return null
        return userManager.isQuietModeEnabled(handle)
    }

    fun setPrivateSpaceLocked(locked: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false

        val handle = getPrivateProfileHandle() ?: return false

        return try {
            userManager.requestQuietModeEnabled(locked, handle)
        } catch (e: SecurityException) {
            false
        }
    }

    private fun getProfileInitial(userHandle: UserHandle): String? {
        if (userHandle.hashCode() == 0) return null
        return context.packageManager.getUserBadgedLabel("", userHandle).toString()
            .trim()
            .firstOrNull { it.isLetter() }
            ?.uppercase()
            ?: "E"
    }
}