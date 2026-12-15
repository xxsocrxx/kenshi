package com.kenshi.multimanager.root

import android.content.Context

data class VirtualUserSlot(
    val userId: Int,
    val label: String
)

/**
 * Multi-user Android virtual container manager for Kenshi Virtual Edition.
 * Lets 1 installed Roblox APK run multiple isolated accounts concurrently across Android users.
 */
object VirtualUserManager {

    fun listVirtualUsers(): List<VirtualUserSlot> {
        val res = RootShell.exec("pm list users 2>/dev/null || true", timeoutMs = 4000L)
        if (res.output.isBlank()) return listOf(VirtualUserSlot(0, "Main User (0)"))
        val regex = Regex("""UserInfo\{(\d+):([^:}]+):""")
        val out = mutableListOf<VirtualUserSlot>()
        for (line in res.output.lineSequence()) {
            val m = regex.find(line) ?: continue
            val uid = m.groupValues[1].toIntOrNull() ?: continue
            val name = m.groupValues[2].trim().ifBlank { "User $uid" }
            out.add(VirtualUserSlot(uid, name))
        }
        return if (out.isEmpty()) listOf(VirtualUserSlot(0, "Main User (0)")) else out
    }

    fun isPackageInstalledForUser(packageName: String, userId: Int): Boolean {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank()) return false
        val res = RootShell.exec("pm path --user $userId $safePkg 2>/dev/null || true", timeoutMs = 3000L)
        return res.output.contains("package:")
    }

    fun ensureUserStarted(userId: Int): Boolean {
        if (userId <= 0) return true
        val res = RootShell.exec("am start-user -w $userId >/dev/null 2>&1 || am start-user $userId >/dev/null 2>&1", timeoutMs = 6000L)
        return res.exitCode == 0
    }

    fun createVirtualSlot(
        context: Context,
        basePackageName: String,
        slotNumber: Int
    ): Pair<Int, String> {
        val safePkg = basePackageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank()) return -1 to "Invalid base Roblox package"
        if (!RootShell.isRootAvailable()) return -1 to "Root access required"

        RootShell.exec("setprop fw.max_users 32 2>/dev/null || true", timeoutMs = 2500L)
        val slotName = "Kenshi_Slot_$slotNumber"

        var createOut = RootShell.exec(
            "pm create-user --profileOf 0 --managed $slotName 2>&1 || pm create-user $slotName 2>&1",
            timeoutMs = 10000L
        )
        var newUid = Regex("""created user id (\d+)""", RegexOption.IGNORE_CASE)
            .find(createOut.output)?.groupValues?.getOrNull(1)?.toIntOrNull()

        if (newUid == null) {
            createOut = RootShell.exec("pm create-user $slotName 2>&1", timeoutMs = 10000L)
            newUid = Regex("""created user id (\d+)""", RegexOption.IGNORE_CASE)
                .find(createOut.output)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }

        if (newUid == null || newUid <= 0) {
            return -1 to "Failed creating virtual user: ${createOut.output.take(120)}"
        }

        ensureUserStarted(newUid)
        Thread.sleep(600L)

        var installed = RootShell.exec("pm install-existing --user $newUid $safePkg 2>&1", timeoutMs = 12000L)
        if (!isPackageInstalledForUser(safePkg, newUid)) {
            val apkPath = runCatching {
                context.packageManager.getApplicationInfo(safePkg, 0).sourceDir
            }.getOrNull()
            if (!apkPath.isNullOrBlank()) {
                installed = RootShell.exec("pm install -r --user $newUid '$apkPath' 2>&1", timeoutMs = 25000L)
            }
        }

        return if (isPackageInstalledForUser(safePkg, newUid)) {
            newUid to "Virtual Slot #$newUid ready ($safePkg)"
        } else {
            removeVirtualSlot(newUid)
            -1 to "Failed cloning package to user #$newUid: ${installed.output.take(120)}"
        }
    }

    fun removeVirtualSlot(userId: Int): Boolean {
        if (userId < 10) return false
        RootShell.exec("am stop-user -f $userId >/dev/null 2>&1 || true", timeoutMs = 4000L)
        val res = RootShell.exec("pm remove-user $userId >/dev/null 2>&1", timeoutMs = 6000L)
        return res.exitCode == 0
    }
}
