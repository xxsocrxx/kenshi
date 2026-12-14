package com.kenshi.multimanager.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.kenshi.multimanager.root.RootShell

data class InstalledCloneApp(
    val packageName: String,
    val appLabel: String,
    val isLikelyRoblox: Boolean
)

object PackageScanner {

    fun scanInstalledApps(context: Context, onlyThirdParty: Boolean = true): List<InstalledCloneApp> {
        val pm = context.packageManager
        val found = linkedMapOf<String, InstalledCloneApp>()

        val apps = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }
            .getOrDefault(emptyList())

        for (info in apps) {
            if (info.packageName == context.packageName) continue
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (onlyThirdParty && isSystem) continue
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault(info.packageName)
            val likely = isRobloxCandidate(info.packageName, label)
            found[info.packageName] = InstalledCloneApp(
                packageName = info.packageName,
                appLabel = label,
                isLikelyRoblox = likely
            )
        }

        // Root fallback in case PackageManager filtering hid any cloned package
        if (RootShell.isRootAvailable()) {
            val res = RootShell.exec("pm list packages -3")
            if (res.exitCode == 0) {
                for (line in res.output.lineSequence()) {
                    val pkg = line.trim().removePrefix("package:").trim()
                    if (pkg.isBlank() || pkg == context.packageName || found.containsKey(pkg)) continue
                    val label = runCatching {
                        val ai = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(ai).toString()
                    }.getOrDefault(pkg)
                    found[pkg] = InstalledCloneApp(
                        packageName = pkg,
                        appLabel = label,
                        isLikelyRoblox = isRobloxCandidate(pkg, label)
                    )
                }
            }
        }

        return found.values.sortedWith(
            compareByDescending<InstalledCloneApp> { it.isLikelyRoblox }
                .thenBy { it.appLabel.lowercase() }
                .thenBy { it.packageName.lowercase() }
        )
    }

    private fun isRobloxCandidate(packageName: String, label: String): Boolean {
        val p = packageName.lowercase()
        val l = label.lowercase()
        return p.contains("roblox") ||
            l.contains("roblox") ||
            p.startsWith("com.roblox")
    }
}
