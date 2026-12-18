package com.kenshi.multimanager.ui

import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.AppCompatCheckBox
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.root.SystemTelemetry
import com.kenshi.multimanager.root.VirtualUserManager
import com.kenshi.multimanager.service.SessionHost
import com.kenshi.multimanager.session.AutoExecuteManager
import com.kenshi.multimanager.session.InstanceScreenController
import com.kenshi.multimanager.util.InstalledCloneApp
import com.kenshi.multimanager.util.PackageScanner

class LibraryTab(
    private val host: MainActivity,
    private val core: KenshiCore,
    private val kit: UiKit
) {

    private lateinit var listBox: LinearLayout
    private lateinit var gamesCard: LinearLayout

    fun build(): View {
        val col = kit.vbox()
        col.setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(16))
        col.addView(kit.title("Library"))
        col.addView(kit.muted("Each instance is a separate copy of an app, with its own login and data.", 12f).apply {
            setPadding(0, kit.dp(4), 0, kit.dp(12))
        })

        val actions = kit.hbox()
        actions.addView(kit.button("Add\u2026", 0) { showAddInstances() }, kit.lp(0, kit.wrap(), 1f))
        actions.addView(kit.button("Clone app\u2026", 1) { showCloneApp() }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        actions.addView(kit.button("Remove\u2026", 2) { showRemove() }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        col.addView(actions)

        col.addView(kit.sectionLabel("Games"))
        gamesCard = kit.hbox().apply {
            background = kit.rounded(kit.p.surface, 14, kit.p.border)
            setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12))
        }
        col.addView(gamesCard)

        col.addView(kit.sectionLabel("Instances"))
        listBox = kit.vbox()
        col.addView(listBox)
        refresh()
        return kit.vscroll(col)
    }

    fun refresh() {
        if (!::listBox.isInitialized) return
        val items = core.repo.loadInstances()

        gamesCard.removeAllViews()
        val games = items.map { it.gameName.ifBlank { "Roblox Home" } }.distinct()
        val label = when {
            items.isEmpty() -> "No instances"
            games.size == 1 -> games[0]
            else -> "${games.size} games"
        }
        val sub = if (items.isEmpty()) "Add an instance first" else "${items.size} instance(s)"
        val tcol = kit.vbox()
        tcol.addView(kit.text(label, 14f, kit.p.text, true))
        tcol.addView(kit.muted(sub, 11.5f).apply { setPadding(0, kit.dp(2), 0, 0) })
        gamesCard.addView(tcol, kit.lp(0, kit.wrap(), 1f))
        gamesCard.addView(kit.button("Set game", 0) { showSetGameForAll() })

        listBox.removeAllViews()
        if (items.isEmpty()) {
            listBox.addView(kit.muted("Nothing here yet. Press Add\u2026 to make your first instance.", 12.5f).apply {
                setPadding(kit.dp(4), kit.dp(8), 0, 0)
            })
            return
        }
        for (inst in items) {
            listBox.addView(instanceCard(inst), kit.lp(kit.match(), kit.wrap()).apply { bottomMargin = kit.dp(10) })
        }
    }

    private fun appVersion(pkg: String): String = runCatching {
        host.packageManager.getPackageInfo(pkg, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun instanceCard(inst: InstanceConfig): View {
        val card = kit.card(12)
        val top = kit.hbox()
        val tcol = kit.vbox()
        tcol.addView(kit.text(inst.accountLabel, 14f, kit.p.text, true))
        val who = if (inst.robloxUsername.isNotBlank()) "@${inst.robloxUsername}" else "No account"
        tcol.addView(kit.muted("$who \u00B7 ${inst.gameName.ifBlank { "Roblox Home" }}", 11.5f).apply {
            setPadding(0, kit.dp(2), 0, 0)
        })
        top.addView(tcol, kit.lp(0, kit.wrap(), 1f))
        top.addView(kit.button("\u22EF", 3) { showInstanceMenu(inst) })
        card.addView(top)

        val row = kit.hbox().apply {
            background = kit.rounded(kit.p.bg, 10, kit.p.border)
            setPadding(kit.dp(10), kit.dp(10), kit.dp(10), kit.dp(10))
        }
        val appCol = kit.vbox()
        val shortName = if (inst.packageName.contains("roblox")) "Roblox" else inst.packageName.substringAfterLast('.')
        appCol.addView(kit.text(shortName, 13f, kit.p.text, true))
        val ver = inst.appVersionName.ifBlank { appVersion(inst.packageName) }
        appCol.addView(kit.muted(
            (if (ver.isNotBlank()) "Version $ver \u00B7 " else "") + inst.appSourceType + " \u00B7 slot ${inst.userId}",
            11f
        ).apply { setPadding(0, kit.dp(2), 0, 0) })
        row.addView(appCol, kit.lp(0, kit.wrap(), 1f))
        row.addView(kit.button(if (inst.isRunning) "Stop" else "Launch", if (inst.isRunning) 2 else 1) {
            SessionHost.dispatchAction(
                host,
                if (inst.isRunning) SessionHost.ACTION_STOP_ONE else SessionHost.ACTION_START_ONE,
                inst.id
            )
        })
        card.addView(row, kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(10) })
        return card
    }

    // ------------------------------------------------------------------ Menus

    fun showInstanceMenu(inst: InstanceConfig) {
        kit.menu(
            inst.accountLabel,
            listOf(
                "Clone from device" to { showChooseAppFor(listOf(inst)) },
                "Import file" to { importFileFor(listOf(inst)) },
                "Game\u2026" to { showGameDialog(inst) },
                "Account\u2026" to { showAccountChooser(inst) },
                "Settings\u2026" to { showInstanceSettings(inst) },
                "Auto-execute\u2026" to { showAutoExecute(inst) },
                "Remove instance" to { removeInstances(listOf(inst.id)) }
            )
        )
    }

    fun showGameDialog(inst: InstanceConfig) {
        val et = kit.input("Place ID, game link or private server link", inst.placeIdOrLink)
        val box = kit.vbox()
        box.addView(et)
        box.addView(kit.muted("Private server links work. Leave empty for Roblox Home.", 11f).apply {
            setPadding(0, kit.dp(8), 0, 0)
        })
        kit.sheet(
            "Game", inst.accountLabel, box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Save", 0) {
                    val link = et.text.toString().trim()
                    core.repo.updateInstance(inst.id) { it.copy(placeIdOrLink = link, gameName = "") }
                    core.resolveGameNameAsync(link) { name ->
                        core.repo.updateInstance(inst.id) { it.copy(gameName = name) }
                        host.refreshAll()
                    }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showSetGameForAll() {
        val items = core.repo.loadInstances()
        if (items.isEmpty()) {
            host.toast("Add an instance first")
            return
        }
        val et = kit.input("Place ID, game link or private server link", core.settings().defaultTargetLink)
        kit.sheet(
            "Set game", "Applies to all ${items.size} instances.", et,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Apply", 0) {
                    core.setGameForAll(et.text.toString())
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showAccountChooser(inst: InstanceConfig) {
        val accs = core.accounts.loadAccounts()
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries.add("No account" to {
            core.assignAccount(inst.id, null)
            host.refreshAll()
        })
        accs.forEach { acc ->
            entries.add("${acc.displayName.ifBlank { acc.username }}  (@${acc.username})" to {
                core.assignAccount(inst.id, acc)
                host.refreshAll()
            })
        }
        kit.menu("Account for ${inst.accountLabel}", entries)
    }

    fun showInstanceSettings(inst: InstanceConfig) {
        var profile = inst.performanceProfile
        var cpu = inst.cpuCapPercent
        var ram = inst.ramLimitMb

        val box = kit.vbox()
        val tvCpu = kit.text("", 12.5f, kit.p.blue, true)
        val tvRam = kit.text("", 12.5f, kit.p.amber, true)
        val sbCpu = SeekBar(host).apply { max = 90; progress = (cpu - 10).coerceIn(0, 90) }
        val sbRam = SeekBar(host).apply { max = 64; progress = (ram / 128).coerceIn(0, 64) }

        fun render() {
            tvCpu.text = "CPU limit: ${if (cpu >= 100) "Off" else "$cpu%"}"
            tvRam.text = "RAM limit: ${if (ram <= 0) "Off" else if (ram >= 1024) String.format("%.1f GB", ram / 1024f) else "$ram MB"}"
        }
        render()

        box.addView(kit.muted("Profile (sets the sliders below)", 11.5f).apply { setPadding(0, 0, 0, kit.dp(6)) })
        val profiles = PerformanceProfile.values().toList()
        var segSelecting = false
        box.addView(kit.segmented(profiles.map { it.label }, profiles.indexOf(profile).coerceAtLeast(0)) { i ->
            segSelecting = true
            profile = profiles[i]
            cpu = profile.defaultCpuCapPercent
            ram = profile.defaultRamLimitMb
            sbCpu.progress = (cpu - 10).coerceIn(0, 90)
            sbRam.progress = (ram / 128).coerceIn(0, 64)
            render()
            segSelecting = false
        })

        box.addView(tvCpu.apply { setPadding(0, kit.dp(16), 0, kit.dp(4)) })
        sbCpu.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                cpu = v + 10
                render()
            }
            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        box.addView(sbCpu)
        box.addView(tvRam.apply { setPadding(0, kit.dp(14), 0, kit.dp(4)) })
        sbRam.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                ram = if (v == 0) 0 else (v * 128).coerceAtLeast(512)
                render()
            }
            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        box.addView(sbRam)
        box.addView(kit.muted(
            "Slide CPU to 100% or RAM to 0 for no limit. Changing a slider overrides the profile.", 11f
        ).apply { setPadding(0, kit.dp(10), 0, 0) })

        kit.sheet(
            "CPU & RAM limit", inst.accountLabel, box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Apply", 0) {
                    core.repo.updateInstance(inst.id) {
                        it.copy(performanceProfile = profile, cpuCapPercent = cpu, ramLimitMb = ram)
                    }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showAutoExecute(inst: InstanceConfig) {
        val box = kit.vbox()
        val scripts = AutoExecuteManager.listScripts(inst.userId, inst.autoExecDir)
        box.addView(kit.muted("Folder: ${inst.autoExecDir}", 11f))
        if (scripts.isEmpty()) {
            box.addView(kit.muted("No scripts yet.", 12f).apply { setPadding(0, kit.dp(8), 0, kit.dp(8)) })
        }
        scripts.forEach { s ->
            val r = kit.hbox().apply { setPadding(0, kit.dp(6), 0, kit.dp(6)) }
            r.addView(kit.text("${s.name}  (${s.sizeBytes} B)", 12.5f), kit.lp(0, kit.wrap(), 1f))
            r.addView(kit.button("Remove", 2) {
                AutoExecuteManager.deleteScript(s)
                host.toast("Removed ${s.name}")
            })
            box.addView(r)
        }
        val name = kit.input("File name (e.g. farm.lua)")
        val code = kit.input("Paste script or loadstring", multiline = true)
        box.addView(name, kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(10) })
        box.addView(code, kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(8) })
        kit.sheet(
            "Auto-execute", inst.accountLabel, box,
            listOf(
                SheetAction("Close", 3) { true },
                SheetAction("Save script", 0) {
                    val (ok, msg) = AutoExecuteManager.saveScript(
                        inst.userId, inst.autoExecDir, name.text.toString(), code.text.toString()
                    )
                    host.toast(msg)
                    ok
                }
            )
        ).show()
    }

    // ------------------------------------------------------------------ Add / clone / remove

    private fun detectedApps(done: (List<InstalledCloneApp>) -> Unit) {
        core.io.execute {
            val apps = runCatching { PackageScanner.scanInstalledApps(host) }.getOrDefault(emptyList())
            core.runMain { done(apps) }
        }
    }

    private fun defaultPackage(apps: List<InstalledCloneApp>): String {
        val existing = core.repo.loadInstances().firstOrNull()?.packageName
        if (!existing.isNullOrBlank()) return existing
        return apps.firstOrNull { it.isLikelyRoblox }?.packageName ?: "com.roblox.client"
    }

    private fun showAddInstances() {
        detectedApps { apps ->
            var count = 1
            var pkg = defaultPackage(apps)
            val box = kit.vbox()
            val tvInfo = kit.text("", 11.5f, kit.p.amber)
            val etCount = kit.input("1", "1", numeric = true).apply {
                gravity = Gravity.CENTER
            }
            val tvApp = kit.muted("", 12f)

            fun estimate() {
                val snap = SystemTelemetry.readSystemSnapshot()
                val cores = Runtime.getRuntime().availableProcessors()
                val fits = VirtualUserManager.estimateRecommendedInstances(
                    snap.ramTotalGb.coerceAtLeast(2f), cores, core.settings().globalProfile
                )
                val existing = core.repo.loadInstances().size
                tvInfo.text = "That makes ${existing + count} instances. This device runs about $fits at once."
                tvApp.text = if (pkg.contains("roblox")) "Roblox ($pkg)" else pkg
            }
            estimate()

            val countRow = kit.hbox()
            countRow.addView(kit.button("\u2212", 1) {
                count = (etCount.text.toString().toIntOrNull() ?: count).minus(1).coerceIn(1, 50)
                etCount.setText(count.toString())
                estimate()
            })
            countRow.addView(etCount, kit.lp(kit.dp(90), kit.wrap()).apply { marginStart = kit.dp(8); marginEnd = kit.dp(8) })
            countRow.addView(kit.button("+", 1) {
                count = (etCount.text.toString().toIntOrNull() ?: count).plus(1).coerceIn(1, 50)
                etCount.setText(count.toString())
                estimate()
            })

            box.addView(kit.muted("How many", 11.5f).apply { setPadding(0, 0, 0, kit.dp(6)) })
            box.addView(countRow)
            box.addView(kit.muted("Put into them", 11.5f).apply { setPadding(0, kit.dp(14), 0, kit.dp(6)) })
            val appRow = kit.hbox().apply {
                background = kit.rounded(kit.p.bg, 10, kit.p.border)
                setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
            }
            appRow.addView(tvApp, kit.lp(0, kit.wrap(), 1f))
            appRow.addView(kit.button("Choose", 1) {
                val entries = apps.take(40).map { a ->
                    "${a.appLabel}  (${a.packageName})" to {
                        pkg = a.packageName
                        estimate()
                    }
                }
                kit.menu("Choose app", entries.ifEmpty { listOf("com.roblox.client" to { pkg = "com.roblox.client"; estimate() }) })
            })
            box.addView(appRow)
            box.addView(tvInfo.apply { setPadding(0, kit.dp(12), 0, 0) })

            kit.sheet(
                "Add instances", null, box,
                listOf(
                    SheetAction("Cancel", 3) { true },
                    SheetAction("Add", 0) {
                        val n = (etCount.text.toString().toIntOrNull() ?: count).coerceIn(1, 50)
                        val made = core.addInstances(n, pkg)
                        host.toast(if (made < n) "Added $made (slot limit reached)" else "Added $made")
                        host.refreshAll()
                        true
                    }
                )
            ).show()
        }
    }

    private fun showCloneApp() {
        val items = core.repo.loadInstances()
        if (items.isEmpty()) {
            host.toast("Add an instance first")
            return
        }
        showChooseAppFor(items)
    }

    private fun showChooseAppFor(targets: List<InstanceConfig>) {
        detectedApps { apps ->
            val entries = ArrayList<Pair<String, () -> Unit>>()
            entries.add("Import file (APK, XAPK, APKS, APKM)" to { importFileFor(targets) })
            apps.filter { it.isLikelyRoblox }.forEach { a ->
                entries.add("${a.appLabel}  \u00B7  ${a.packageName}" to { applyPackage(targets, a.packageName) })
            }
            apps.filter { !it.isLikelyRoblox }.take(25).forEach { a ->
                entries.add("${a.appLabel}  \u00B7  ${a.packageName}" to { applyPackage(targets, a.packageName) })
            }
            kit.menu("Clone which app?", entries)
        }
    }

    private fun applyPackage(targets: List<InstanceConfig>, pkg: String) {
        val ids = targets.map { it.id }.toSet()
        val updated = core.repo.loadInstances().map {
            if (it.id in ids) it.copy(packageName = pkg, appSourceType = "device copy", appVersionName = appVersion(pkg)) else it
        }
        core.repo.saveInstances(updated)
        host.toast("Using $pkg for ${targets.size} instance(s)")
        host.refreshAll()
    }

    private fun importFileFor(targets: List<InstanceConfig>) {
        host.pickArchive { uri -> runImport(targets, uri) }
    }

    private fun runImport(targets: List<InstanceConfig>, uri: Uri) {
        host.toast("Importing\u2026 this can take a minute")
        core.io.execute {
            var okCount = 0
            var lastMsg = ""
            var pkgFound = ""
            for (t in targets) {
                val (ok, pkg, msg) = InstanceScreenController.importArchiveAsUser(host, uri, t.userId)
                lastMsg = msg
                if (ok) {
                    okCount++
                    pkgFound = pkg
                }
            }
            core.runMain {
                if (okCount > 0 && pkgFound.isNotBlank()) {
                    val ids = targets.map { it.id }.toSet()
                    val updated = core.repo.loadInstances().map {
                        if (it.id in ids) it.copy(packageName = pkgFound, appSourceType = "imported") else it
                    }
                    core.repo.saveInstances(updated)
                }
                host.toast(if (okCount > 0) "Imported into $okCount instance(s)" else "Import failed: $lastMsg")
                host.refreshAll()
            }
        }
    }

    private fun showRemove() {
        val items = core.repo.loadInstances()
        if (items.isEmpty()) {
            host.toast("Nothing to remove")
            return
        }
        val picked = HashSet<String>()
        val box = kit.vbox()
        items.forEach { inst ->
            val row = kit.hbox().apply { setPadding(0, kit.dp(7), 0, kit.dp(7)) }
            row.addView(kit.text("${inst.accountLabel}  \u00B7  ${inst.robloxUsername.ifBlank { "no account" }}", 13f), kit.lp(0, kit.wrap(), 1f))
            val cb = AppCompatCheckBox(host).apply {
                setOnCheckedChangeListener { _, v -> if (v) picked.add(inst.id) else picked.remove(inst.id) }
            }
            row.addView(cb)
            row.setOnClickListener { cb.isChecked = !cb.isChecked }
            box.addView(row)
        }
        kit.sheet(
            "Remove instances", "Their copies and data are deleted.", box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Remove", 2) {
                    if (picked.isNotEmpty()) removeInstances(picked.toList())
                    true
                }
            )
        ).show()
    }

    private fun removeInstances(ids: List<String>) {
        val all = core.repo.loadInstances()
        val doomed = all.filter { it.id in ids }
        core.io.execute {
            for (inst in doomed) {
                InstanceScreenController.stopVirtualizedPackage(inst.packageName, inst.userId)
                InstanceScreenController.releaseDisplay(inst.id, inst.userId)
                runCatching { top.niunaijun.blackbox.BlackBoxCore.get().uninstallPackageAsUser(inst.packageName, inst.userId) }
            }
            val remaining = all.filter { it.id !in ids }
            core.repo.saveInstancesSync(remaining)
            core.runMain {
                host.toast("Removed ${doomed.size} instance(s)")
                host.refreshAll()
            }
        }
    }
}
