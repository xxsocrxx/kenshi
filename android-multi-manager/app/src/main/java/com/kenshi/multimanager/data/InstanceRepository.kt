package com.kenshi.multimanager.data

import android.content.Context
import com.kenshi.multimanager.model.GlobalSettings
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.TapPoint
import org.json.JSONArray
import org.json.JSONObject

class InstanceRepository(context: Context) {

    private val prefs = context.getSharedPreferences("kenshi_instances_prefs_v2", Context.MODE_PRIVATE)
    private val legacyPrefs = context.getSharedPreferences("kenshi_instances_prefs", Context.MODE_PRIVATE)

    fun hasSavedInstances(): Boolean = prefs.contains("instances_json")

    fun isGatewayCompleted(): Boolean = prefs.getBoolean("gateway_completed", false)

    fun setGatewayCompleted(done: Boolean) {
        prefs.edit().putBoolean("gateway_completed", done).commit()
    }

    @Synchronized
    fun loadInstances(): MutableList<InstanceConfig> {
        val raw = prefs.getString("instances_json", null)
        if (raw == null) {
            val migrated = migrateFromLegacy()
            if (migrated.isNotEmpty()) {
                saveInstances(migrated)
                return migrated
            }
            return mutableListOf()
        }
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
                if (taps.isEmpty()) {
                    taps.add(TapPoint(0.50f, 0.50f))
                }
                val profileName = obj.optString("performanceProfile", PerformanceProfile.ULTRA_SAVER.name)
                val profile = PerformanceProfile.fromSavedName(profileName)

                result.add(
                    InstanceConfig(
                        id = obj.optString("id", "inst_${i + 1}"),
                        accountLabel = obj.optString("accountLabel", "Instance ${i + 1}"),
                        packageName = obj.optString("packageName", "com.roblox.client")
                            .ifBlank { "com.roblox.client" },
                        userId = obj.optInt("userId", 0).coerceAtLeast(0),
                        robloxUsername = obj.optString("robloxUsername", ""),
                        assignedAccountId = obj.optString("assignedAccountId", ""),
                        lastInjectedCookieHash = obj.optString("lastInjectedCookieHash", ""),
                        placeIdOrLink = obj.optString("placeIdOrLink", ""),
                        gameName = obj.optString("gameName", ""),
                        lastKnownPlaceId = obj.optString("lastKnownPlaceId", ""),
                        autoRejoin = obj.optBoolean("autoRejoin", true),
                        scheduledRejoinMinutes = obj.optInt("scheduledRejoinMinutes", 0).coerceAtLeast(0),
                        stallWatchMinutes = obj.optInt("stallWatchMinutes", 0).coerceAtLeast(0),
                        rejoinLastPlace = obj.optBoolean("rejoinLastPlace", true),
                        autoTapEnabled = obj.optBoolean("autoTapEnabled", false),
                        tapIntervalSec = obj.optInt("tapIntervalSec", 180).coerceIn(1, 900),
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

    @Synchronized
    fun saveInstances(instances: List<InstanceConfig>) {
        saveInstancesInternal(instances, commitSync = false)
    }

    @Synchronized
    fun updateInstance(id: String, transform: (InstanceConfig) -> InstanceConfig): InstanceConfig? {
        val current = loadInstances()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = transform(current[idx])
        current[idx] = updated
        saveInstancesInternal(current, commitSync = false)
        return updated
    }

    @Synchronized
    fun markAllStoppedSync() {
        val current = loadInstances().map {
            it.copy(isRunning = false, virtualDisplayId = -1, statusText = "Stopped")
        }
        saveInstancesInternal(current, commitSync = true)
    }

    private fun saveInstancesInternal(instances: List<InstanceConfig>, commitSync: Boolean) {
        val arr = JSONArray()
        for (item in instances) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("accountLabel", item.accountLabel)
            obj.put("packageName", item.packageName)
            obj.put("userId", item.userId.coerceAtLeast(0))
            obj.put("robloxUsername", item.robloxUsername)
            obj.put("assignedAccountId", item.assignedAccountId)
            obj.put("lastInjectedCookieHash", item.lastInjectedCookieHash)
            obj.put("placeIdOrLink", item.placeIdOrLink)
            obj.put("gameName", item.gameName)
            obj.put("lastKnownPlaceId", item.lastKnownPlaceId)
            obj.put("autoRejoin", item.autoRejoin)
            obj.put("scheduledRejoinMinutes", item.scheduledRejoinMinutes.coerceAtLeast(0))
            obj.put("stallWatchMinutes", item.stallWatchMinutes.coerceAtLeast(0))
            obj.put("rejoinLastPlace", item.rejoinLastPlace)
            obj.put("autoTapEnabled", item.autoTapEnabled)
            obj.put("tapIntervalSec", item.tapIntervalSec.coerceIn(1, 900))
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
                val tObj = JSONObject()
                tObj.put("xRatio", tp.xRatio.toDouble())
                tObj.put("yRatio", tp.yRatio.toDouble())
                tapArr.put(tObj)
            }
            obj.put("tapPoints", tapArr)
            arr.put(obj)
        }
        val editor = prefs.edit().putString("instances_json", arr.toString())
        if (commitSync) editor.commit() else editor.apply()
    }

    @Synchronized
    fun loadGlobalSettings(): GlobalSettings {
        val raw = prefs.getString("global_settings_json", null) ?: return GlobalSettings()
        return try {
            val obj = JSONObject(raw)
            val profileName = obj.optString("globalProfile", PerformanceProfile.ULTRA_SAVER.name)
            val profile = PerformanceProfile.fromSavedName(profileName)
            GlobalSettings(
                staggerDelaySec = obj.optInt("staggerDelaySec", 20).coerceIn(3, 60),
                keepScreenAwake = obj.optBoolean("keepScreenAwake", true),
                defaultTargetLink = obj.optString("defaultTargetLink", ""),
                defaultGameName = obj.optString("defaultGameName", ""),
                showFloatingBubble = obj.optBoolean("showFloatingBubble", false),
                globalProfile = profile,
                globalCpuCapPercent = obj.optInt("globalCpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                globalRamLimitMb = obj.optInt("globalRamLimitMb", profile.defaultRamLimitMb).coerceIn(0, 8192),
                globalAutoRejoin = obj.optBoolean("globalAutoRejoin", true),
                globalScheduledRejoinMin = obj.optInt("globalScheduledRejoinMin", 0).coerceAtLeast(0),
                globalStallWatchMin = obj.optInt("globalStallWatchMin", 0).coerceAtLeast(0),
                globalRejoinLastPlace = obj.optBoolean("globalRejoinLastPlace", true),
                globalAutoTap = obj.optBoolean("globalAutoTap", false),
                globalTapIntervalSec = obj.optInt("globalTapIntervalSec", 180).coerceIn(1, 900),
                globalTapOnlyInGame = obj.optBoolean("globalTapOnlyInGame", true),
                globalTapPlaceLock = obj.optBoolean("globalTapPlaceLock", true),
                globalAntiAfkSwipe = obj.optBoolean("globalAntiAfkSwipe", false),
                screenOrientationMode = obj.optInt("screenOrientationMode", 0).coerceIn(0, 2),
                targetSmallestWidthDp = obj.optInt("targetSmallestWidthDp", 700).coerceIn(320, 960),
                autoApplyDisplayTweaks = obj.optBoolean("autoApplyDisplayTweaks", false),
                lowerHiddenCpu = obj.optBoolean("lowerHiddenCpu", true),
                idleDrawStop3Min = obj.optBoolean("idleDrawStop3Min", false),
                focusBoostEnabled = obj.optBoolean("focusBoostEnabled", true),
                frameLimiterBg = obj.optBoolean("frameLimiterBg", true),
                periodicRamTrim5Min = obj.optBoolean("periodicRamTrim5Min", true),
                muteBackgroundAudio = obj.optBoolean("muteBackgroundAudio", true),
                forceLowGraphicsXml = obj.optBoolean("forceLowGraphicsXml", true),
                discordWebhookUrl = obj.optString("discordWebhookUrl", "")
            )
        } catch (_: Exception) {
            GlobalSettings()
        }
    }

    @Synchronized
    fun saveGlobalSettings(settings: GlobalSettings) {
        val obj = JSONObject()
        obj.put("staggerDelaySec", settings.staggerDelaySec.coerceIn(3, 60))
        obj.put("keepScreenAwake", settings.keepScreenAwake)
        obj.put("defaultTargetLink", settings.defaultTargetLink)
        obj.put("defaultGameName", settings.defaultGameName)
        obj.put("showFloatingBubble", settings.showFloatingBubble)
        obj.put("globalProfile", settings.globalProfile.name)
        obj.put("globalCpuCapPercent", settings.globalCpuCapPercent.coerceIn(10, 100))
        obj.put("globalRamLimitMb", settings.globalRamLimitMb.coerceIn(0, 8192))
        obj.put("globalAutoRejoin", settings.globalAutoRejoin)
        obj.put("globalScheduledRejoinMin", settings.globalScheduledRejoinMin.coerceAtLeast(0))
        obj.put("globalStallWatchMin", settings.globalStallWatchMin.coerceAtLeast(0))
        obj.put("globalRejoinLastPlace", settings.globalRejoinLastPlace)
        obj.put("globalAutoTap", settings.globalAutoTap)
        obj.put("globalTapIntervalSec", settings.globalTapIntervalSec.coerceIn(1, 900))
        obj.put("globalTapOnlyInGame", settings.globalTapOnlyInGame)
        obj.put("globalTapPlaceLock", settings.globalTapPlaceLock)
        obj.put("globalAntiAfkSwipe", settings.globalAntiAfkSwipe)
        obj.put("screenOrientationMode", settings.screenOrientationMode.coerceIn(0, 2))
        obj.put("targetSmallestWidthDp", settings.targetSmallestWidthDp.coerceIn(320, 960))
        obj.put("autoApplyDisplayTweaks", settings.autoApplyDisplayTweaks)
        obj.put("lowerHiddenCpu", settings.lowerHiddenCpu)
        obj.put("idleDrawStop3Min", settings.idleDrawStop3Min)
        obj.put("focusBoostEnabled", settings.focusBoostEnabled)
        obj.put("frameLimiterBg", settings.frameLimiterBg)
        obj.put("periodicRamTrim5Min", settings.periodicRamTrim5Min)
        obj.put("muteBackgroundAudio", settings.muteBackgroundAudio)
        obj.put("forceLowGraphicsXml", settings.forceLowGraphicsXml)
        obj.put("discordWebhookUrl", settings.discordWebhookUrl)
        prefs.edit().putString("global_settings_json", obj.toString()).apply()
    }

    private fun migrateFromLegacy(): MutableList<InstanceConfig> {
        val raw = legacyPrefs.getString("instances_json", null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<InstanceConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val profileName = obj.optString("performanceProfile", PerformanceProfile.ULTRA_SAVER.name)
                val profile = PerformanceProfile.fromSavedName(profileName)
                val legacyMs = obj.optLong("tapIntervalMs", 180000L)
                val intervalSec = ((legacyMs / 1000L).toInt()).coerceIn(1, 900)
                result.add(
                    InstanceConfig(
                        id = obj.optString("id", "inst_${i + 1}"),
                        accountLabel = obj.optString("accountLabel", "Instance ${i + 1}"),
                        packageName = obj.optString("packageName", "com.roblox.client"),
                        placeIdOrLink = obj.optString("placeIdOrLink", ""),
                        autoRejoin = obj.optBoolean("autoRejoin", true),
                        autoTapEnabled = obj.optBoolean("autoTapEnabled", false),
                        tapIntervalSec = if (intervalSec <= 2) 180 else intervalSec,
                        cpuCapPercent = obj.optInt("cpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                        ramLimitMb = profile.defaultRamLimitMb,
                        performanceProfile = profile,
                        isRunning = false,
                        statusText = "Stopped"
                    )
                )
            }
            result
        } catch (_: Exception) {
            mutableListOf()
        }
    }
}
