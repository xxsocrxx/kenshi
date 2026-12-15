package com.kenshi.multimanager.root

import android.content.Context
import com.kenshi.multimanager.model.PerformanceProfile
import kotlin.math.max
import kotlin.math.min

data class VirtualUserSlot(
    val userId: Int,
    val label: String
)

/**
 * Multi-user Android virtual container manager.
 * Enables 1 installed Roblox APK to power multiple isolated account instances concurrently.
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

    fun provisionMultipleSlots(
        context: Context,
        basePackageName: String,
        count: Int,
        existingUsedUserIds: Set<Int>,
        onProgress: (done: Int, total: Int, statusMsg: String) -> Unit
    ): List<Int> {
        val safePkg = basePackageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank() || count <= 0 || !RootShell.isRootAvailable()) return emptyList()

        RootShell.exec(
            "setprop fw.max_users 32 2>/dev/null || true; setprop persist.sys.max_profiles 32 2>/dev/null || true; setprop fw.show_multiuserui 1 2>/dev/null || true",
            timeoutMs = 2500L
        )

        val provisioned = mutableListOf<Int>()
        val used = existingUsedUserIds.toMutableSet()

        if (0 !in used && provisioned.size < count) {
            used.add(0)
            provisioned.add(0)
            onProgress(provisioned.size, count, "Slot 1 ready (User 0)")
        }

        if (provisioned.size < count) {
            val reusable = listVirtualUsers().filter { it.userId >= 10 && it.userId !in used && it.label.startsWith("Kenshi", ignoreCase = true) }
            for (slot in reusable) {
                if (provisioned.size >= count) break
                ensureUserStarted(slot.userId)
                if (ensurePkgInstalledForUser(context, safePkg, slot.userId)) {
                    used.add(slot.userId)
                    provisioned.add(slot.userId)
                    onProgress(provisioned.size, count, "Reused Virtual #${slot.userId}")
                }
            }
        }

        while (provisioned.size < count) {
            val idx = provisioned.size + 1
            onProgress(provisioned.size, count, "Creating Virtual Slot $idx/$count...")
            val (newUid, msg) = createVirtualSlot(context, safePkg, used.size + 1)
            if (newUid > 0) {
                used.add(newUid)
                provisioned.add(newUid)
                onProgress(provisioned.size, count, "Created Virtual #$newUid ($idx/$count)")
            } else {
                onProgress(provisioned.size, count, msg)
                break
            }
        }
        return provisioned
    }

    private fun ensurePkgInstalledForUser(context: Context, safePkg: String, userId: Int): Boolean {
        if (isPackageInstalledForUser(safePkg, userId)) return true
        RootShell.exec("pm install-existing --user $userId $safePkg 2>&1", timeoutMs = 12000L)
        if (isPackageInstalledForUser(safePkg, userId)) return true
        val apkPath = runCatching {
            context.packageManager.getApplicationInfo(safePkg, 0).sourceDir
        }.getOrNull()
        if (!apkPath.isNullOrBlank()) {
            RootShell.exec("pm install -r --user $userId '$apkPath' 2>&1", timeoutMs = 25000L)
        }
        return isPackageInstalledForUser(safePkg, userId)
    }

    fun createVirtualSlot(
        context: Context,
        basePackageName: String,
        slotNumber: Int
    ): Pair<Int, String> {
        val safePkg = basePackageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank()) return -1 to "Invalid base Roblox package"
        if (!RootShell.isRootAvailable()) return -1 to "Root access required"

        RootShell.exec(
            "setprop fw.max_users 32 2>/dev/null || true; setprop persist.sys.max_profiles 32 2>/dev/null || true",
            timeoutMs = 2500L
        )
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
        Thread.sleep(500L)

        val okInstall = ensurePkgInstalledForUser(context, safePkg, newUid)
        return if (okInstall) {
            newUid to "Virtual Slot #$newUid ready ($safePkg)"
        } else {
            removeVirtualSlot(newUid)
            -1 to "Failed cloning package to user #$newUid"
        }
    }

    fun removeVirtualSlot(userId: Int): Boolean {
        if (userId < 10) return false
        RootShell.exec("am stop-user -f $userId >/dev/null 2>&1 || true", timeoutMs = 4000L)
        val res = RootShell.exec("pm remove-user $userId >/dev/null 2>&1", timeoutMs = 6000L)
        return res.exitCode == 0
    }

    fun estimateRecommendedInstances(totalRamGb: Float, cpuCores: Int, profile: PerformanceProfile): Int {
        val usableRam = (totalRamGb - 1.3f).coerceAtLeast(1.2f)
        val byRam = (usableRam / profile.estGbPerInstance).toInt().coerceAtLeast(1)
        val byCpu = max(2, cpuCores)
        return min(byRam, byCpu).coerceIn(1, 16)
    }
}
