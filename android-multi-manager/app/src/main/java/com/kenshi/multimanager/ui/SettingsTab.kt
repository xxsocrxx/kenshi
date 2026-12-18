package com.kenshi.multimanager.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.adb.AdbRootBridge
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.ScreenConnectionMode
import com.kenshi.multimanager.model.UiLookTheme
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.SystemTelemetry
import com.kenshi.multimanager.root.VirtualUserManager
import com.kenshi.multimanager.service.SessionHost
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.session.AutoExecuteManager
import com.kenshi.multimanager.util.DiscordWebhookSender
import com.kenshi.multimanager.util.SessionLogger
import java.util.Locale

class SettingsTab(
    private val host: MainActivity,
    private val core: KenshiCore,
    private val kit: UiKit
) {

    private lateinit var contentBox: LinearLayout

    fun build(): View {
        val col = kit.vbox()
        col.setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(20))
        col.addView(kit.title("Settings"))
        contentBox = kit.vbox()
        col.addView(contentBox)
        refresh()
        return kit.vscroll(col)
    }

    fun refresh() {
        if (!::contentBox.isInitialized) return
        val g = core.settings()
        contentBox.removeAllViews()

        contentBox.addView(kit.sectionLabel("General"))
        val gen = kit.card(0)
        val lookLabel = "${g.uiLookTheme.label} \u00B7 " + when (g.screenOrientationMode) {
            1 -> "Portrait"
            2 -> "Landscape"
            else -> "Auto"
        }
        gen.addView(kit.settingRow("Appearance", "Look, screen orientation & Redfinger DPI", lookLabel) { showAppearance() })
        gen.addView(kit.divider())
        gen.addView(kit.settingRow("Performance", "Hardware scan, profile limits & RAM trim", g.globalProfile.label) { showPerformance() })
        gen.addView(kit.divider())
        val onCount = listOf(
            g.lowerHiddenCpu, g.idleDrawStop3Min, g.focusBoostEnabled,
            g.frameLimiterBg, g.swapOutUnwatched, g.showFloatingBubble
        ).count { it }
        gen.addView(kit.settingRow("Behaviour", "Background throttling, frame limiter & floating button", "$onCount of 6 on") { showBehaviour() })
        contentBox.addView(gen)

        contentBox.addView(kit.sectionLabel("Instances"))
        val instCard = kit.card(0)
        instCard.addView(kit.settingRow("Instance screens", "Root / ADB / Embedded display bridge", SessionRuntimeState.screenBridgeStatus) { showInstanceScreens() })
        instCard.addView(kit.divider())
        val rejoinDesc = if (g.globalAutoRejoin) "On" + if (g.globalRejoinLastPlace) " \u00B7 to place" else " \u00B7 to start" else "Off"
        instCard.addView(kit.settingRow("Auto-rejoin", "Drop recovery, timed restart & stall watch", rejoinDesc) { showAutoRejoin(null) })
        instCard.addView(kit.divider())
        val clickDesc = if (g.globalAutoTap) "Every ${g.globalTapIntervalSec}s" else "Off"
        instCard.addView(kit.settingRow("Auto-clicker", "Anti-AFK timer & tap points", clickDesc) { showAutoClicker(null) })
        instCard.addView(kit.divider())
        instCard.addView(kit.settingRow("Auto-execute", "Manage Delta/Autoexecute scripts across instances", "Open") { showGlobalAutoExec() })
        instCard.addView(kit.divider())
        instCard.addView(kit.settingRow("Webhook", "Discord alerts for disconnects & status", if (g.discordWebhookUrl.isBlank()) "Off" else "Configured") { showWebhook() })
        contentBox.addView(instCard)

        contentBox.addView(kit.sectionLabel("Access"))
        val accCard = kit.card(0)
        accCard.addView(kit.settingRow("Permissions", "Root, overlay, battery optimization & storage", if (SessionRuntimeState.rootAvailable) "Root OK" else "Check") { showPermissions() })
        accCard.addView(kit.divider())
        accCard.addView(kit.settingRow("Open-source licences", "NewBlackbox, HiddenApiBypass, xDL, MIT & Apache-2.0", "View") { showLicenses() })
        accCard.addView(kit.divider())
        accCard.addView(kit.settingRow("Exit Kenshi completely", "Stops all instances, background service & daemon", "Stop all") {
            SessionHost.shutdownCompletely(host)
        })
        contentBox.addView(accCard)
    }

    private fun showAppearance() {
        val g = core.settings()
        var look = g.uiLookTheme
        var ori = g.screenOrientationMode
        var swDp = g.targetSmallestWidthDp
        val box = kit.vbox()

        box.addView(kit.muted("Look", 11.5f).apply { setPadding(0, 0, 0, kit.dp(6)) })
        box.addView(kit.segmented(listOf("Night", "Classic"), look.ordinal) {
            look = UiLookTheme.values()[it]
        })

        box.addView(kit.muted("Screen orientation", 11.5f).apply { setPadding(0, kit.dp(14), 0, kit.dp(6)) })
        box.addView(kit.segmented(listOf("Auto", "Portrait", "Landscape"), ori) {
            ori = it
        })

        box.addView(kit.muted("Redfinger Smallest Width (dp)", 11.5f).apply { setPadding(0, kit.dp(14), 0, kit.dp(6)) })
        val etDp = kit.input("700", swDp.toString(), numeric = true)
        val dpRow = kit.hbox()
        dpRow.addView(etDp, kit.lp(0, kit.wrap(), 1f))
        dpRow.addView(kit.button("Apply DPI", 1) {
            val target = etDp.text.toString().toIntOrNull()?.coerceIn(320, 960) ?: 700
            core.io.execute {
                val (ok, msg) = RootShell.applySmallestWidthDp(target)
                core.runMain { host.toast(if (ok) msg else "Root needed for wm density") }
            }
        }, kit.lp(kit.wrap(), kit.wrap()).apply { marginStart = kit.dp(8) })
        dpRow.addView(kit.button("Reset", 3) {
            core.io.execute {
                val (_, msg) = RootShell.applySmallestWidthDp(0)
                core.runMain { host.toast(msg) }
            }
        })
        box.addView(dpRow)

        kit.sheet(
            "Appearance", "Changes look & screen layout immediately.", box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Apply", 0) {
                    val target = etDp.text.toString().toIntOrNull()?.coerceIn(320, 960) ?: 700
                    core.saveSettings { it.copy(uiLookTheme = look, screenOrientationMode = ori, targetSmallestWidthDp = target) }
                    host.applyOrientationAndTheme()
                    true
                }
            )
        ).show()
    }

    private fun showPerformance() {
        val g = core.settings()
        val snap = SystemTelemetry.readSystemSnapshot()
        val cores = Runtime.getRuntime().availableProcessors()
        val stat = StatFs(Environment.getDataDirectory().path)
        val freeStorageGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)

        var selected = g.globalProfile
        val box = kit.vbox()

        val specCard = kit.card(12)
        specCard.addView(kit.text(
            String.format(Locale.US, "Memory: %.1f GB total \u00B7 %.1f GB free", snap.ramTotalGb, (snap.ramTotalGb - snap.ramUsedGb).coerceAtLeast(0f)),
            12.5f, kit.p.text, true
        ))
        specCard.addView(kit.muted("Processor: $cores cores \u00B7 Android ${Build.VERSION.RELEASE}", 11.5f).apply { setPadding(0, kit.dp(3), 0, 0) })
        specCard.addView(kit.muted(String.format(Locale.US, "Storage free: %.1f GB", freeStorageGb), 11.5f).apply { setPadding(0, kit.dp(2), 0, 0) })
        box.addView(specCard)

        box.addView(kit.muted("Choose a profile", 11.5f).apply { setPadding(0, kit.dp(14), 0, kit.dp(6)) })
        val cards = ArrayList<LinearLayout>()
        val profiles = PerformanceProfile.values().toList()
        fun repaintCards() {
            cards.forEachIndexed { idx, c ->
                val active = profiles[idx] == selected
                c.background = kit.rounded(if (active) kit.p.surface2 else kit.p.bg, 12, if (active) kit.p.accent else kit.p.border)
            }
        }
        profiles.forEach { prof ->
            val fits = VirtualUserManager.estimateRecommendedInstances(snap.ramTotalGb.coerceAtLeast(2f), cores, prof)
            val c = kit.vbox().apply {
                setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
                setOnClickListener {
                    selected = prof
                    repaintCards()
                }
            }
            c.addView(kit.text(prof.label, 14f, kit.p.text, true))
            c.addView(kit.muted("${prof.subtitle}  \u00B7  Fits ~$fits instances", 11.5f).apply { setPadding(0, kit.dp(2), 0, 0) })
            c.addView(kit.muted(
                "${prof.virtualWidth}x${prof.virtualHeight} \u00B7 CPU ${prof.defaultCpuCapPercent}% \u00B7 BgFPS ${if (prof.bgFpsLimit == 0) "Max" else prof.bgFpsLimit}",
                10.5f
            ).apply { setPadding(0, kit.dp(4), 0, 0) })
            cards.add(c)
            box.addView(c, kit.lp(kit.match(), kit.wrap()).apply { bottomMargin = kit.dp(8) })
        }
        repaintCards()

        val tools = kit.hbox().apply { setPadding(0, kit.dp(6), 0, 0) }
        tools.addView(kit.button("Trim RAM now", 1) {
            SessionHost.dispatchAction(host, SessionHost.ACTION_TRIM_RAM_NOW)
            host.toast("Trimming & paging out background RAM")
        }, kit.lp(0, kit.wrap(), 1f))
        tools.addView(kit.button("Copy session log", 1) {
            val log = SessionLogger.readCurrentRun().ifBlank { "No log entries yet" }
            core.copySensitive("Kenshi Session Log", log, 120_000L)
            host.toast("Session log copied")
        }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        box.addView(tools)

        kit.sheet(
            "Performance", null, box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Use ${selected.label}", 0) {
                    core.applyProfileToAll(selected)
                    host.toast("Applied ${selected.label}")
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showBehaviour() {
        var g = core.settings()
        val box = kit.card(0)
        box.addView(kit.switchRow("Lower CPU of hidden instances", "Keeps the focused one smooth", g.lowerHiddenCpu) {
            g = core.saveSettings { cur -> cur.copy(lowerHiddenCpu = it) }
        })
        box.addView(kit.divider())
        box.addView(kit.switchRow("Draw only watched instances", "After 3 min idle, stop drawing & keep playing", g.idleDrawStop3Min) {
            g = core.saveSettings { cur -> cur.copy(idleDrawStop3Min = it) }
        })
        box.addView(kit.divider())
        box.addView(kit.switchRow("Boost the instance in Focus", "Full FPS and normal CPU priority while watching", g.focusBoostEnabled) {
            g = core.saveSettings { cur -> cur.copy(focusBoostEnabled = it) }
        })
        box.addView(kit.divider())
        box.addView(kit.switchRow("Frame limiter", "Native eglSwapBuffers pacer for background instances", g.frameLimiterBg) {
            g = core.saveSettings { cur -> cur.copy(frameLimiterBg = it) }
        })
        box.addView(kit.divider())
        box.addView(kit.switchRow("Swap out unwatched instances", "More free RAM via MADV_PAGEOUT", g.swapOutUnwatched) {
            g = core.saveSettings { cur -> cur.copy(swapOutUnwatched = it) }
        })
        box.addView(kit.divider())
        box.addView(kit.switchRow("Floating Kenshi button", "Small overlay to jump back quickly", g.showFloatingBubble) {
            g = core.saveSettings { cur -> cur.copy(showFloatingBubble = it) }
        })

        kit.sheet(
            "Behaviour", null, box,
            listOf(SheetAction("Done", 0) {
                host.refreshAll()
                true
            })
        ).show()
    }

    private fun showInstanceScreens() {
        val g = core.settings()
        var mode = g.screenConnectionMode
        val box = kit.vbox()
        val tvStatus = kit.text(SessionRuntimeState.screenBridgeStatus, 13.5f, kit.p.green, true)
        box.addView(tvStatus)
        box.addView(kit.muted("Connection", 11.5f).apply { setPadding(0, kit.dp(12), 0, kit.dp(6)) })
        val modes = ScreenConnectionMode.values().toList()
        box.addView(kit.segmented(modes.map { it.label }, modes.indexOf(mode).coerceAtLeast(0)) {
            mode = modes[it]
        })
        box.addView(kit.muted("Tries root, then adb on port 5555, then embedded VirtualDisplay.", 11f).apply {
            setPadding(0, kit.dp(10), 0, kit.dp(10))
        })
        val row = kit.hbox()
        row.addView(kit.button("Test all", 1) {
            core.io.execute {
                val res = AdbRootBridge.probeConnectionStatus(mode, g.adbPort)
                SessionRuntimeState.screenBridgeStatus = res
                core.runMain {
                    tvStatus.text = res
                    host.toast(res)
                }
            }
        }, kit.lp(0, kit.wrap(), 1f))
        row.addView(kit.button("Pair wireless ADB", 1) {
            AdbRootBridge.showWirelessPairingNotification(host)
            host.toast("Check notification shade to enter 6-digit pairing code")
        }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        box.addView(row)

        kit.sheet(
            "Instance screens", null, box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Save", 0) {
                    core.saveSettings { it.copy(screenConnectionMode = mode) }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    fun showAutoRejoin(instanceId: String?) {
        val inst = if (instanceId != null) core.repo.loadInstances().find { it.id == instanceId } else null
        val g = core.settings()
        var enabled = inst?.autoRejoin ?: g.globalAutoRejoin
        var restartMin = inst?.scheduledRejoinMinutes ?: g.globalScheduledRejoinMin
        var stallMin = inst?.stallWatchMinutes ?: g.globalStallWatchMin
        var toPlace = inst?.rejoinLastPlace ?: g.globalRejoinLastPlace

        val box = kit.vbox()
        box.addView(kit.switchRow("Rejoin when it drops out", null, enabled) { enabled = it })
        box.addView(kit.muted("Also restart every (minutes, 0 = Never)", 11.5f).apply { setPadding(0, kit.dp(10), 0, kit.dp(6)) })
        val etRestart = kit.input("0 (Never), 30, 60, 180...", restartMin.toString(), numeric = true)
        box.addView(etRestart)
        val presets = kit.hbox().apply { setPadding(0, kit.dp(6), 0, 0) }
        listOf("Never" to 0, "30m" to 30, "1h" to 60, "3h" to 180, "6h" to 360).forEach { (lbl, mins) ->
            presets.addView(kit.button(lbl, 1) {
                restartMin = mins
                etRestart.setText(mins.toString())
            }, kit.lp(0, kit.wrap(), 1f).apply { marginEnd = kit.dp(4) })
        }
        box.addView(presets)

        box.addView(kit.muted("Also restart if it stops moving (minutes, 0 = Off)", 11.5f).apply { setPadding(0, kit.dp(12), 0, kit.dp(6)) })
        val etStall = kit.input("0 (Off), 10, 20, 30, 60", stallMin.toString(), numeric = true)
        box.addView(etStall)
        box.addView(kit.switchRow("Back to the place it was in", "Rejoin match/world if allowed", toPlace) { toPlace = it })

        kit.sheet(
            "Auto-rejoin", inst?.accountLabel ?: "All instances", box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Done", 0) {
                    val rMin = etRestart.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: restartMin
                    val sMin = etStall.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: stallMin
                    if (inst != null) {
                        core.repo.updateInstance(inst.id) {
                            it.copy(autoRejoin = enabled, scheduledRejoinMinutes = rMin, stallWatchMinutes = sMin, rejoinLastPlace = toPlace)
                        }
                    } else {
                        core.saveSettings {
                            it.copy(globalAutoRejoin = enabled, globalScheduledRejoinMin = rMin, globalStallWatchMin = sMin, globalRejoinLastPlace = toPlace)
                        }
                        val all = core.repo.loadInstances().map {
                            it.copy(autoRejoin = enabled, scheduledRejoinMinutes = rMin, stallWatchMinutes = sMin, rejoinLastPlace = toPlace)
                        }
                        core.repo.saveInstances(all)
                    }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    fun showAutoClicker(instanceId: String?) {
        val inst = if (instanceId != null) core.repo.loadInstances().find { it.id == instanceId } else null
        val g = core.settings()
        var enabled = inst?.autoTapEnabled ?: g.globalAutoTap
        var onlyInGame = inst?.tapOnlyInGame ?: g.globalTapOnlyInGame
        var placeLock = g.globalTapPlaceLock
        val curMs = inst?.tapIntervalMs ?: g.globalTapIntervalMs

        val box = kit.vbox()
        box.addView(kit.switchRow("Tap on a timer", null, enabled) { enabled = it })
        box.addView(kit.muted("Every (seconds, min 0.1s)", 11.5f).apply { setPadding(0, kit.dp(10), 0, kit.dp(6)) })
        val etSec = kit.input("180", (curMs / 1000.0).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }, numeric = true)
        box.addView(etSec)
        box.addView(kit.switchRow("Only while in game", "Holds taps on home, loading, or disconnected", onlyInGame) { onlyInGame = it })
        box.addView(kit.switchRow("Only in the game it was recorded in", "Avoids tapping Leave/Shop in another game", placeLock) { placeLock = it })
        if (inst != null) {
            box.addView(kit.button("+ Record / Adjust tap point in Focus", 1) {
                host.sessionsTab.openFocus(inst.id)
            }, kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(10) })
        }

        kit.sheet(
            "Auto-clicker", inst?.accountLabel ?: "All instances", box,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Done", 0) {
                    val sec = etSec.text.toString().toDoubleOrNull()?.coerceIn(0.1, 900.0) ?: (curMs / 1000.0)
                    val ms = (sec * 1000.0).toLong().coerceIn(100L, 900_000L)
                    if (inst != null) {
                        core.repo.updateInstance(inst.id) {
                            it.copy(autoTapEnabled = enabled, tapIntervalMs = ms, tapOnlyInGame = onlyInGame)
                        }
                        core.saveSettings { it.copy(globalTapPlaceLock = placeLock) }
                    } else {
                        core.saveSettings {
                            it.copy(globalAutoTap = enabled, globalTapIntervalMs = ms, globalTapOnlyInGame = onlyInGame, globalTapPlaceLock = placeLock)
                        }
                        val all = core.repo.loadInstances().map {
                            it.copy(autoTapEnabled = enabled, tapIntervalMs = ms, tapOnlyInGame = onlyInGame)
                        }
                        core.repo.saveInstances(all)
                    }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showGlobalAutoExec() {
        val instances = core.repo.loadInstances()
        if (instances.isEmpty()) {
            host.toast("Add an instance first")
            return
        }
        val box = kit.vbox()
        val etName = kit.input("Script file name (e.g. farm.lua)", "farm.lua")
        val etCode = kit.input("Paste Lua script or loadstring", multiline = true)
        box.addView(etName)
        box.addView(etCode, kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(8) })
        kit.sheet(
            "Auto-execute (All instances)", "Writes to each instance's Delta/Autoexecute folder.", box,
            listOf(
                SheetAction("Clear all", 2) {
                    var n = 0
                    instances.forEach { n += AutoExecuteManager.clearAllForUser(it.userId, it.autoExecDir) }
                    host.toast("Deleted $n script file(s)")
                    true
                },
                SheetAction("Cancel", 3) { true },
                SheetAction("Save to all", 0) {
                    var okCount = 0
                    instances.forEach {
                        val (ok, _) = AutoExecuteManager.saveScript(it.userId, it.autoExecDir, etName.text.toString(), etCode.text.toString())
                        if (ok) okCount++
                    }
                    host.toast("Saved script to $okCount instance(s)")
                    okCount > 0
                }
            )
        ).show()
    }

    private fun showWebhook() {
        val g = core.settings()
        val et = kit.input("https://discord.com/api/webhooks/...", g.discordWebhookUrl)
        kit.sheet(
            "Webhook link", "Anyone with this link can post to your channel.", et,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Test", 1) {
                    val url = et.text.toString().trim()
                    core.io.execute {
                        val (_, msg) = DiscordWebhookSender.sendTestSync(url)
                        core.runMain { host.toast(msg) }
                    }
                    false
                },
                SheetAction("Save", 0) {
                    core.saveSettings { it.copy(discordWebhookUrl = et.text.toString().trim()) }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showPermissions() {
        val box = kit.card(0)
        val rootOk = RootShell.isRootAvailable()
        val overlayOk = Settings.canDrawOverlays(host)
        val pm = host.getSystemService(PowerManager::class.java)
        val batteryOk = pm?.isIgnoringBatteryOptimizations(host.packageName) == true
        val storageOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

        box.addView(kit.settingRow("Root (su)", "Trusted VirtualDisplay & fast touch injection", if (rootOk) "Granted" else "Not found") {
            core.io.execute {
                val r = RootShell.isRootAvailable(forceRefresh = true)
                SessionRuntimeState.rootAvailable = r
                core.runMain { host.toast(if (r) "Root OK" else "Root unavailable") }
            }
        })
        box.addView(kit.divider())
        box.addView(kit.settingRow("Display over other apps", "Floating Kenshi return button", if (overlayOk) "Allowed" else "Allow") {
            host.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${host.packageName}")))
        })
        box.addView(kit.divider())
        box.addView(kit.settingRow("Unrestricted battery", "Prevents Android killing AFK sessions", if (batteryOk) "Allowed" else "Allow") {
            runCatching {
                host.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${host.packageName}")))
            }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            box.addView(kit.divider())
            box.addView(kit.settingRow("All files access", "XAPK/APKS import & executor folders", if (storageOk) "Allowed" else "Allow") {
                runCatching {
                    host.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${host.packageName}")))
                }
            })
        }
        kit.sheet("Permissions", null, box, listOf(SheetAction("Done", 0) { true })).show()
    }

    private fun showLicenses() {
        val apache = runCatching { host.assets.open("legal/licenses/apache-2.0.txt").bufferedReader().use { it.readText() } }.getOrDefault("Apache License 2.0")
        val mit = runCatching { host.assets.open("legal/licenses/mit.txt").bufferedReader().use { it.readText() } }.getOrDefault("MIT License")
        val tv = kit.muted("NewBlackbox & HiddenApiBypass (Apache-2.0)\nxDL & toml4j (MIT)\n\n$mit\n\n---\n\n$apache", 11f)
        kit.sheet("Open-source licences", null, tv, listOf(SheetAction("Close", 0) { true })).show()
    }
}
