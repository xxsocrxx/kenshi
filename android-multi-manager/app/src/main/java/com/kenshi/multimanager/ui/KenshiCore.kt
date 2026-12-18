package com.kenshi.multimanager.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import com.kenshi.multimanager.data.AccountRepository
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.GlobalSettings
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.SavedAccount
import com.kenshi.multimanager.service.SessionHost
import com.kenshi.multimanager.util.RobloxApiHelper
import com.kenshi.multimanager.util.RobloxLinkParser
import java.util.UUID
import java.util.concurrent.Executors

/** Shared actions used by all tabs. */
class KenshiCore(val ctx: Context) {

    val repo = InstanceRepository(ctx)
    val accounts = AccountRepository(ctx)
    val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    fun runMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    fun settings(): GlobalSettings = repo.loadGlobalSettings()

    fun saveSettings(transform: (GlobalSettings) -> GlobalSettings): GlobalSettings {
        val next = transform(repo.loadGlobalSettings())
        repo.saveGlobalSettings(next)
        return next
    }

    fun nextFreeUserId(existing: List<InstanceConfig>): Int {
        val used = existing.map { it.userId }.toSet()
        for (i in 0..49) if (i !in used) return i
        return -1
    }

    fun newInstance(index: Int, userId: Int, pkg: String): InstanceConfig {
        val g = settings()
        val p = g.globalProfile
        return InstanceConfig(
            id = "inst_" + UUID.randomUUID().toString().take(8),
            accountLabel = "Instance $index",
            packageName = pkg,
            userId = userId,
            placeIdOrLink = g.defaultTargetLink,
            gameName = g.defaultGameName,
            autoRejoin = g.globalAutoRejoin,
            scheduledRejoinMinutes = g.globalScheduledRejoinMin,
            stallWatchMinutes = g.globalStallWatchMin,
            rejoinLastPlace = g.globalRejoinLastPlace,
            autoTapEnabled = g.globalAutoTap,
            tapIntervalMs = g.globalTapIntervalMs,
            tapOnlyInGame = g.globalTapOnlyInGame,
            cpuCapPercent = g.globalCpuCapPercent,
            ramLimitMb = g.globalRamLimitMb,
            performanceProfile = p
        )
    }

    /** Creates up to [count] instances. Returns how many were created. */
    fun addInstances(count: Int, pkg: String): Int {
        val list = repo.loadInstances()
        var created = 0
        repeat(count) {
            val uid = nextFreeUserId(list)
            if (uid < 0) return@repeat
            list.add(newInstance(list.size + 1, uid, pkg))
            created++
        }
        repo.saveInstances(list)
        return created
    }

    fun applyProfileToAll(profile: PerformanceProfile) {
        saveSettings {
            it.copy(
                globalProfile = profile,
                globalCpuCapPercent = profile.defaultCpuCapPercent,
                globalRamLimitMb = profile.defaultRamLimitMb
            )
        }
        val updated = repo.loadInstances().map {
            it.copy(
                performanceProfile = profile,
                cpuCapPercent = profile.defaultCpuCapPercent,
                ramLimitMb = profile.defaultRamLimitMb
            )
        }
        repo.saveInstances(updated)
    }

    fun setGameForAll(link: String) {
        val clean = link.trim()
        val updated = repo.loadInstances().map { it.copy(placeIdOrLink = clean) }
        repo.saveInstances(updated)
        saveSettings { it.copy(defaultTargetLink = clean) }
        resolveGameNameAsync(clean) { name ->
            val l2 = repo.loadInstances().map { it.copy(gameName = name) }
            repo.saveInstances(l2)
            saveSettings { it.copy(defaultGameName = name) }
        }
    }

    fun resolveGameNameAsync(link: String, done: (String) -> Unit) {
        if (link.isBlank()) {
            done("Roblox Home")
            return
        }
        io.execute {
            val name = runCatching { RobloxApiHelper.resolveGameTitle(link) }
                .getOrDefault(RobloxLinkParser.parse(link).displaySummary)
            runMain { done(name) }
        }
    }

    fun assignAccount(instanceId: String, account: SavedAccount?) {
        repo.updateInstance(instanceId) {
            it.copy(
                assignedAccountId = account?.id.orEmpty(),
                robloxUsername = account?.username.orEmpty(),
                lastInjectedCookieHash = "",
                placeIdOrLink = if (account != null && account.customGameLink.isNotBlank()) account.customGameLink else it.placeIdOrLink,
                gameName = if (account != null && account.customGameName.isNotBlank()) account.customGameName else it.gameName
            )
        }
    }

    /**
     * Start accounts: reuse the instance an account is assigned to, else a free instance, else create one.
     * Returns the instance ids to start.
     */
    fun prepareInstancesForAccounts(accountIds: List<String>, pkg: String): List<String> {
        val allAccounts = accounts.loadAccounts()
        val list = repo.loadInstances()
        val ids = ArrayList<String>()
        for (accId in accountIds) {
            val acc = allAccounts.find { it.id == accId } ?: continue
            var inst = list.find { it.assignedAccountId == acc.id }
            if (inst == null) {
                inst = list.find { it.assignedAccountId.isBlank() && it.id !in ids }
            }
            if (inst == null) {
                val uid = nextFreeUserId(list)
                if (uid < 0) continue
                val fresh = newInstance(list.size + 1, uid, pkg)
                list.add(fresh)
                inst = fresh
            }
            val idx = list.indexOfFirst { it.id == inst.id }
            list[idx] = inst.copy(
                assignedAccountId = acc.id,
                robloxUsername = acc.username,
                lastInjectedCookieHash = "",
                placeIdOrLink = if (acc.customGameLink.isNotBlank()) acc.customGameLink else inst.placeIdOrLink,
                gameName = if (acc.customGameName.isNotBlank()) acc.customGameName else inst.gameName
            )
            ids.add(inst.id)
        }
        repo.saveInstancesSync(list)
        return ids
    }

    fun startInstances(ids: List<String>) {
        if (ids.isEmpty()) return
        SessionHost.dispatchAction(ctx, SessionHost.ACTION_START_SELECTED, null, ArrayList(ids))
    }

    fun copySensitive(label: String, text: String, clearAfterMs: Long = 60_000L) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        main.postDelayed({
            runCatching {
                val cur = cm.primaryClip?.getItemAt(0)?.text?.toString()
                if (cur == text) {
                    if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip()
                    else cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }, clearAfterMs)
    }
}
