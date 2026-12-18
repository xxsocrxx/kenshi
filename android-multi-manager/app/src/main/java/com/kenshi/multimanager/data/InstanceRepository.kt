package com.kenshi.multimanager.data

import android.content.Context
import com.kenshi.multimanager.model.GlobalSettings
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.ScreenConnectionMode
import com.kenshi.multimanager.model.TapPoint
import com.kenshi.multimanager.model.UiLookTheme
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Lock-free cached atomic JSON repository (no SharedPreferences QueuedWork contention).
 * Also mirrors tap points into `filesDir/autoclick/<id>.conf`.
 */
class InstanceRepository(context: Context) {

    private val appCtx = context.applicationContext
    private val cfgDir = File(appCtx.filesDir, "config").apply { mkdirs() }
    private val autoClickDir = File(appCtx.filesDir, "autoclick").apply { mkdirs() }
    private val instancesFile = File(cfgDir, "instances.json")
    private val settingsFile = File(cfgDir, "settings.json")
    private val gatewayFile = File(cfgDir, "gateway.flag")

    private val v2Prefs = appCtx.getSharedPreferences("kenshi_instances_prefs_v2", Context.MODE_PRIVATE)
    private val legacyPrefs = appCtx.getSharedPreferences("kenshi_instances_prefs", Context.MODE_PRIVATE)

    companion object {
        private val ioLock = Any()
        private val diskExecutor = Executors.newSingleThreadExecutor()

        @Volatile
        private var cachedInstances: MutableList<InstanceConfig>? = null

        @Volatile
        private var cachedSettings: GlobalSettings? = null
    }

    fun hasSavedInstances(): Boolean = instancesFile.exists() || v2Prefs.contains("instances_json")

    fun isGatewayCompleted(): Boolean = gatewayFile.exists() || v2Prefs.getBoolean("gateway_completed", false)

    fun setGatewayCompleted(done: Boolean) {
        if (done) {
            runCatching { gatewayFile.writeText("ok") }
        } else {
            runCatching { gatewayFile.delete() }
        }
    }

    fun loadInstances(): MutableList<InstanceConfig> {
        cachedInstances?.let { return it.toMutableList() }
        synchronized(ioLock) {
            cachedInstances?.let { return it.toMutableList() }
            val raw = when {
                instancesFile.exists() -> runCatching { instancesFile.readText(Charsets.UTF_8) }.getOrNull()
                v2Prefs.contains("instances_json") -> v2Prefs.getString("instances_json", null)
                legacyPrefs.contains("instances_json") -> null
                else -> null
            }
            val parsed = if (raw != null) {
                parseInstancesJson(raw)
            } else if (legacyPrefs.contains("instances_json")) {
                migrateFromLegacy()
            } else {
                mutableListOf()
            }
            cachedInstances = parsed.toMutableList()
            if (raw != null && !instancesFile.exists()) {
                writeTextAtomic(instancesFile, serializeInstances(parsed))
            }
            return parsed.toMutableList()
        }
    }

    fun saveInstances(instances: List<InstanceConfig>) {
        val snapshot = instances.toMutableList()
        synchronized(ioLock) {
            cachedInstances = snapshot
        }
        val payload = serializeInstances(snapshot)
        diskExecutor.execute {
            writeTextAtomic(instancesFile, payload)
            for (item in snapshot) {
                writeAutoClickConf(item)
            }
        }
    }

    fun saveInstancesSync(instances: List<InstanceConfig>) {
        val snapshot = instances.toMutableList()
        synchronized(ioLock) {
            cachedInstances = snapshot
            writeTextAtomic(instancesFile, serializeInstances(snapshot))
            for (item in snapshot) {
                writeAutoClickConf(item)
            }
        }
    }

    fun updateInstance(id: String, transform: (InstanceConfig) -> InstanceConfig): InstanceConfig? {
        synchronized(ioLock) {
            val current = loadInstances()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val updated = transform(current[idx])
            current[idx] = updated
            cachedInstances = current.toMutableList()
            val payload = serializeInstances(current)
            diskExecutor.execute {
                writeTextAtomic(instancesFile, payload)
                writeAutoClickConf(updated)
            }
            return updated
        }
    }

    fun markAllStoppedSync() {
        synchronized(ioLock) {
            val current = loadInstances().map {
                it.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
            }
            saveInstancesSync(current)
        }
    }

    fun loadGlobalSettings(): GlobalSettings {
        cachedSettings?.let { return it }
        synchronized(ioLock) {
            cachedSettings?.let { return it }
            val raw = when {
                settingsFile.exists() -> runCatching { settingsFile.readText(Charsets.UTF_8) }.getOrNull()
                v2Prefs.contains("global_settings_json") -> v2Prefs.getString("global_settings_json", null)
                else -> null
            }
            val parsed = parseGlobalSettings(raw)
            cachedSettings = parsed
            return parsed
        }
    }

    fun saveGlobalSettings(settings: GlobalSettings) {
        synchronized(ioLock) {
            cachedSettings = settings
        }
        val payload = serializeGlobalSettings(settings)
        diskExecutor.execute {
            writeTextAtomic(settingsFile, payload)
        }
    }

    private fun writeAutoClickConf(item: InstanceConfig) {
        val f = File(autoClickDir, "${item.id}.conf")
        val content = buildString {
            append("enabled=").append(item.autoTapEnabled).append('\n')
            append("interval_ms=").append(item.tapIntervalMs).append('\n')
            append("in_game_only=").append(item.tapOnlyInGame).append('\n')
            append("place_id=").append(item.tapRecordedPlaceId).append('\n')
            for (tp in item.tapPoints) {
                append("pt=").append(tp.xRatio).append(',').append(tp.yRatio).append('\n')
            }
        }
        runCatching { writeTextAtomic(f, content) }
    }

    private fun writeTextAtomic(target: File, content: String) {
        runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun parseInstancesJson(raw: String): MutableList<InstanceConfig> {
        if (raw.isBlank()) return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<InstanceConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val taps = mutableListOf<TapPoint>()
                val tapArr = obj.optJSONArray("tapPoints") ?: JSONArray()
                for (t in 0 until tapArr.length()) {
                    val tObj = tapArr.getJSONObject(t)
                    taps.add(
                        TapPoint(
                            xRatio = tObj.optDouble("xRatio", 0.50).toFloat().coerceIn(0.02f, 0.98f),
                            yRatio = tObj.optDouble("yRatio", 0.50).toFloat().coerceIn(0.02f, 0.98f)
                        )
                    )
                }
                if (taps.isEmpty()) taps.add(TapPoint(0.50f, 0.50f))
                val profileName = obj.optString("performanceProfile", PerformanceProfile.ULTRA_SAVER.name)
                val profile = PerformanceProfile.fromSavedName(profileName)
                val tapMs = if (obj.has("tapIntervalMs")) {
                    obj.optLong("tapIntervalMs", 180_000L).coerceIn(100L, 900_000L)
                } else {
                    (obj.optInt("tapIntervalSec", 180).coerceIn(1, 900) * 1000L)
                }

                result.add(
                    InstanceConfig(
                        id = obj.optString("id", "inst_${i + 1}"),
                        accountLabel = obj.optString("accountLabel", "Instance ${i + 1}"),
                        packageName = obj.optString("packageName", "com.roblox.client").ifBlank { "com.roblox.client" },
                        userId = obj.optInt("userId", i).coerceIn(0, 49),
                        appSourceType = obj.optString("appSourceType", "device copy"),
                        appVersionName = obj.optString("appVersionName", ""),
                        robloxUsername = obj.optString("robloxUsername", ""),
                        assignedAccountId = obj.optString("assignedAccountId", ""),
                        lastInjectedCookieHash = obj.optString("lastInjectedCookieHash", ""),
                        placeIdOrLink = obj.optString("placeIdOrLink", ""),
                        gameName = obj.optString("gameName", ""),
                        lastKnownPlaceId = obj.optString("lastKnownPlaceId", ""),
                        autoExecDir = obj.optString("autoExecDir", "Delta/Autoexecute"),
                        autoRejoin = obj.optBoolean("autoRejoin", true),
                        scheduledRejoinMinutes = obj.optInt("scheduledRejoinMinutes", 0).coerceAtLeast(0),
                        stallWatchMinutes = obj.optInt("stallWatchMinutes", 0).coerceAtLeast(0),
                        rejoinLastPlace = obj.optBoolean("rejoinLastPlace", true),
                        autoTapEnabled = obj.optBoolean("autoTapEnabled", false),
                        tapIntervalMs = tapMs,
                        tapOnlyInGame = obj.optBoolean("tapOnlyInGame", true),
                        tapRecordedPlaceId = obj.optString("tapRecordedPlaceId", ""),
                        antiAfkJumpSwipe = obj.optBoolean("antiAfkJumpSwipe", false),
                        tapPoints = taps,
                        cpuCapPercent = obj.optInt("cpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                        ramLimitMb = obj.optInt("ramLimitMb", profile.defaultRamLimitMb).coerceIn(0, 8192),
                        performanceProfile = profile,
                        orientationMode = obj.optInt("orientationMode", 0).coerceIn(0, 1),
                        isRunning = obj.optBoolean("isRunning", false),
                        virtualDisplayId = obj.optInt("virtualDisplayId", -1),
                        rejoinCount = obj.optInt("rejoinCount", 0).coerceAtLeast(0),
                        startedAtEpochMs = obj.optLong("startedAtEpochMs", 0L).coerceAtLeast(0L),
                        statusText = obj.optString("statusText", "Stopped")
                    )
                )
            }
            result
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun serializeInstances(instances: List<InstanceConfig>): String {
        val arr = JSONArray()
        for (item in instances) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("accountLabel", item.accountLabel)
            obj.put("packageName", item.packageName)
            obj.put("userId", item.userId.coerceIn(0, 49))
            obj.put("appSourceType", item.appSourceType)
            obj.put("appVersionName", item.appVersionName)
            obj.put("robloxUsername", item.robloxUsername)
            obj.put("assignedAccountId", item.assignedAccountId)
            obj.put("lastInjectedCookieHash", item.lastInjectedCookieHash)
            obj.put("placeIdOrLink", item.placeIdOrLink)
            obj.put("gameName", item.gameName)
            obj.put("lastKnownPlaceId", item.lastKnownPlaceId)
            obj.put("autoExecDir", item.autoExecDir)
            obj.put("autoRejoin", item.autoRejoin)
            obj.put("scheduledRejoinMinutes", item.scheduledRejoinMinutes.coerceAtLeast(0))
            obj.put("stallWatchMinutes", item.stallWatchMinutes.coerceAtLeast(0))
            obj.put("rejoinLastPlace", item.rejoinLastPlace)
            obj.put("autoTapEnabled", item.autoTapEnabled)
            obj.put("tapIntervalMs", item.tapIntervalMs.coerceIn(100L, 900_000L))
            obj.put("tapIntervalSec", item.tapIntervalSec)
            obj.put("tapOnlyInGame", item.tapOnlyInGame)
            obj.put("tapRecordedPlaceId", item.tapRecordedPlaceId)
            obj.put("antiAfkJumpSwipe", item.antiAfkJumpSwipe)
            obj.put("cpuCapPercent", item.cpuCapPercent.coerceIn(10, 100))
            obj.put("ramLimitMb", item.ramLimitMb.coerceIn(0, 8192))
            obj.put("performanceProfile", item.performanceProfile.name)
            obj.put("orientationMode", item.orientationMode.coerceIn(0, 1))
            obj.put("isRunning", item.isRunning)
            obj.put("virtualDisplayId", item.virtualDisplayId)
            obj.put("rejoinCount", item.rejoinCount.coerceAtLeast(0))
            obj.put("startedAtEpochMs", item.startedAtEpochMs.coerceAtLeast(0L))
            obj.put("statusText", item.statusText)

            val tapArr = JSONArray()
            for (tp in item.tapPoints) {
                tapArr.put(
                    JSONObject()
                        .put("xRatio", tp.xRatio.toDouble())
                        .put("yRatio", tp.yRatio.toDouble())
                )
            }
            obj.put("tapPoints", tapArr)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun parseGlobalSettings(raw: String?): GlobalSettings {
        if (raw.isNullOrBlank()) return GlobalSettings()
        return try {
            val obj = JSONObject(raw)
            val profile = PerformanceProfile.fromSavedName(obj.optString("globalProfile", PerformanceProfile.ULTRA_SAVER.name))
            val look = runCatching {
                UiLookTheme.valueOf(obj.optString("uiLookTheme", UiLookTheme.NIGHT.name))
            }.getOrDefault(UiLookTheme.NIGHT)
            val connMode = runCatching {
                ScreenConnectionMode.valueOf(obj.optString("screenConnectionMode", ScreenConnectionMode.AUTO.name))
            }.getOrDefault(ScreenConnectionMode.AUTO)
            val tapMs = if (obj.has("globalTapIntervalMs")) {
                obj.optLong("globalTapIntervalMs", 180_000L).coerceIn(100L, 900_000L)
            } else {
                (obj.optInt("globalTapIntervalSec", 180).coerceIn(1, 900) * 1000L)
            }
            GlobalSettings(
                uiLookTheme = look,
                gridColumns = obj.optInt("gridColumns", 3).coerceIn(2, 4),
                showCardTelemetry = obj.optBoolean("showCardTelemetry", true),
                showCardUsername = obj.optBoolean("showCardUsername", true),
                staggerDelaySec = obj.optInt("staggerDelaySec", 20).coerceIn(3, 60),
                keepScreenAwake = obj.optBoolean("keepScreenAwake", true),
                defaultTargetLink = obj.optString("defaultTargetLink", ""),
                defaultGameName = obj.optString("defaultGameName", ""),
                showFloatingBubble = obj.optBoolean("showFloatingBubble", true),
                globalProfile = profile,
                globalCpuCapPercent = obj.optInt("globalCpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                globalRamLimitMb = obj.optInt("globalRamLimitMb", profile.defaultRamLimitMb).coerceIn(0, 8192),
                globalAutoRejoin = obj.optBoolean("globalAutoRejoin", true),
                globalScheduledRejoinMin = obj.optInt("globalScheduledRejoinMin", 0).coerceAtLeast(0),
                globalStallWatchMin = obj.optInt("globalStallWatchMin", 0).coerceAtLeast(0),
                globalRejoinLastPlace = obj.optBoolean("globalRejoinLastPlace", true),
                globalAutoTap = obj.optBoolean("globalAutoTap", false),
                globalTapIntervalMs = tapMs,
                globalTapOnlyInGame = obj.optBoolean("globalTapOnlyInGame", true),
                globalTapPlaceLock = obj.optBoolean("globalTapPlaceLock", true),
                globalAntiAfkSwipe = obj.optBoolean("globalAntiAfkSwipe", false),
                screenOrientationMode = obj.optInt("screenOrientationMode", 0).coerceIn(0, 2),
                targetSmallestWidthDp = obj.optInt("targetSmallestWidthDp", 700).coerceIn(320, 960),
                autoApplyDisplayTweaks = obj.optBoolean("autoApplyDisplayTweaks", false),
                screenConnectionMode = connMode,
                adbPort = obj.optInt("adbPort", 5555).coerceIn(1024, 65535),
                lowerHiddenCpu = obj.optBoolean("lowerHiddenCpu", true),
                idleDrawStop3Min = obj.optBoolean("idleDrawStop3Min", false),
                focusBoostEnabled = obj.optBoolean("focusBoostEnabled", true),
                frameLimiterBg = obj.optBoolean("frameLimiterBg", true),
                swapOutUnwatched = obj.optBoolean("swapOutUnwatched", false),
                periodicRamTrim5Min = obj.optBoolean("periodicRamTrim5Min", true),
                muteBackgroundAudio = obj.optBoolean("muteBackgroundAudio", true),
                forceLowGraphicsXml = obj.optBoolean("forceLowGraphicsXml", true),
                discordWebhookUrl = obj.optString("discordWebhookUrl", ""),
                benchmarkGips = obj.optInt("benchmarkGips", 0).coerceAtLeast(0)
            )
        } catch (_: Exception) {
            GlobalSettings()
        }
    }

    private fun serializeGlobalSettings(s: GlobalSettings): String {
        val obj = JSONObject()
        obj.put("uiLookTheme", s.uiLookTheme.name)
        obj.put("gridColumns", s.gridColumns.coerceIn(2, 4))
        obj.put("showCardTelemetry", s.showCardTelemetry)
        obj.put("showCardUsername", s.showCardUsername)
        obj.put("staggerDelaySec", s.staggerDelaySec.coerceIn(3, 60))
        obj.put("keepScreenAwake", s.keepScreenAwake)
        obj.put("defaultTargetLink", s.defaultTargetLink)
        obj.put("defaultGameName", s.defaultGameName)
        obj.put("showFloatingBubble", s.showFloatingBubble)
        obj.put("globalProfile", s.globalProfile.name)
        obj.put("globalCpuCapPercent", s.globalCpuCapPercent.coerceIn(10, 100))
        obj.put("globalRamLimitMb", s.globalRamLimitMb.coerceIn(0, 8192))
        obj.put("globalAutoRejoin", s.globalAutoRejoin)
        obj.put("globalScheduledRejoinMin", s.globalScheduledRejoinMin.coerceAtLeast(0))
        obj.put("globalStallWatchMin", s.globalStallWatchMin.coerceAtLeast(0))
        obj.put("globalRejoinLastPlace", s.globalRejoinLastPlace)
        obj.put("globalAutoTap", s.globalAutoTap)
        obj.put("globalTapIntervalMs", s.globalTapIntervalMs.coerceIn(100L, 900_000L))
        obj.put("globalTapIntervalSec", s.globalTapIntervalSec)
        obj.put("globalTapOnlyInGame", s.globalTapOnlyInGame)
        obj.put("globalTapPlaceLock", s.globalTapPlaceLock)
        obj.put("globalAntiAfkSwipe", s.globalAntiAfkSwipe)
        obj.put("screenOrientationMode", s.screenOrientationMode.coerceIn(0, 2))
        obj.put("targetSmallestWidthDp", s.targetSmallestWidthDp.coerceIn(320, 960))
        obj.put("autoApplyDisplayTweaks", s.autoApplyDisplayTweaks)
        obj.put("screenConnectionMode", s.screenConnectionMode.name)
        obj.put("adbPort", s.adbPort)
        obj.put("lowerHiddenCpu", s.lowerHiddenCpu)
        obj.put("idleDrawStop3Min", s.idleDrawStop3Min)
        obj.put("focusBoostEnabled", s.focusBoostEnabled)
        obj.put("frameLimiterBg", s.frameLimiterBg)
        obj.put("swapOutUnwatched", s.swapOutUnwatched)
        obj.put("periodicRamTrim5Min", s.periodicRamTrim5Min)
        obj.put("muteBackgroundAudio", s.muteBackgroundAudio)
        obj.put("forceLowGraphicsXml", s.forceLowGraphicsXml)
        obj.put("discordWebhookUrl", s.discordWebhookUrl)
        obj.put("benchmarkGips", s.benchmarkGips)
        return obj.toString()
    }

    private fun migrateFromLegacy(): MutableList<InstanceConfig> {
        val raw = legacyPrefs.getString("instances_json", null) ?: return mutableListOf()
        return parseInstancesJson(raw).mapIndexed { idx, inst ->
            inst.copy(userId = idx, isRunning = false, statusText = "Stopped")
        }.toMutableList()
    }
}
