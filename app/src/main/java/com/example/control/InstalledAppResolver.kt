package com.example.control

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.model.InstalledAppInfo

/**
 * Dynamically discovers launchable installed applications via [PackageManager]
 * using the Play-policy-compliant `<queries>` launcher intent filter.
 * Zero hardcoded package names.
 */
class InstalledAppResolver(private val context: Context) {

    fun listLaunchableApps(): List<InstalledAppInfo> {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                mainIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        val selfPackage = context.packageName
        return resolveInfos
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
                InstalledAppInfo(label = label, packageName = pkg)
            }
            .distinctBy { it.packageName }
            .filterNot { it.packageName == selfPackage }
            .sortedBy { it.label.lowercase() }
    }

    fun isPackageInstalled(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        return runCatching {
            val pm = context.packageManager
            pm.getLaunchIntentForPackage(pkg) != null || pm.getPackageInfo(pkg, 0) != null
        }.getOrDefault(false)
    }

    fun resolvePackageDirect(packageName: String): InstalledAppInfo? {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return null
        val pm = context.packageManager
        val launchable = pm.getLaunchIntentForPackage(pkg) != null
        if (!launchable) return null
        val label = runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info)?.toString()?.trim().orEmpty()
        }.getOrDefault("").ifEmpty { pkg }
        return InstalledAppInfo(label = label, packageName = pkg)
    }

    fun findByPackageOrName(query: String, cachedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return null
        val apps = cachedApps.ifEmpty { listLaunchableApps() }

        return apps.firstOrNull { it.packageName.equals(normalized, ignoreCase = true) }
            ?: apps.firstOrNull { it.label.equals(normalized, ignoreCase = true) }
            ?: apps.firstOrNull { it.label.lowercase().contains(normalized) }
            ?: apps.firstOrNull { normalized.contains(it.label.lowercase()) && it.label.length >= 3 }
            ?: query.trim().takeIf { it.contains('.') }?.let { resolvePackageDirect(it) }
    }
}
