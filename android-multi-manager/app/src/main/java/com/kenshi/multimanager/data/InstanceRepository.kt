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
                val profileName = obj.optString("performanceProfile", PerformanceProfile.BALANCED.name)
                val profile = runCatching { PerformanceProfile.valueOf(profileName) }
                    .getOrDefault(PerformanceProfile.BALANCED)

                result.add(
                    InstanceConfig(
                        id = obj.optString("id", "inst_${i + 1}"),
                        accountLabel = obj.optString("accountLabel", "Instance ${i + 1}"),
                        packageName = obj.optString("packageName", "com.roblox.client")
                            .ifBlank { "com.roblox.client" },
                        userId = obj.optInt("userId", 0).coerceAtLeast(0),
                        robloxUsername = obj.optString("robloxUsername", ""),
                        placeIdOrLink = obj.optString("placeIdOrLink", ""),
                        autoRejoin = obj.optBoolean("autoRejoin", true),
                        scheduledRejoinMinutes = obj.optInt("scheduledRejoinMinutes", 0).coerceAtLeast(0),
                        autoTapEnabled = obj.optBoolean("autoTapEnabled", false),
                        tapIntervalSec = obj.optInt("tapIntervalSec", 180).coerceIn(1, 900),
                        antiAfkJumpSwipe = obj.optBoolean("antiAfkJumpSwipe", false),
                        tapPoints = taps,
                        cpuCapPercent = obj.optInt("cpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                        ramLimitMb = obj.optInt("ramLimitMb", profile.defaultRamLimitMb).coerceIn(0, 8192),
                        performanceProfile = profile,
                        orientationMode = obj.optInt("orientationMode", 0).coerceIn(0, 2),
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
            obj.put("placeIdOrLink", item.placeIdOrLink)
            obj.put("autoRejoin", item.autoRejoin)
            obj.put("scheduledRejoinMinutes", item.scheduledRejoinMinutes.coerceAtLeast(0))
            obj.put("autoTapEnabled", item.autoTapEnabled)
            obj.put("tapIntervalSec", item.tapIntervalSec.coerceIn(1, 900))
            obj.put("antiAfkJumpSwipe", item.antiAfkJumpSwipe)
            obj.put("cpuCapPercent", item.cpuCapPercent.coerceIn(10, 100))
            obj.put("ramLimitMb", item.ramLimitMb.coerceIn(0, 8192))
            obj.put("performanceProfile", item.performanceProfile.name)
            obj.put("orientationMode", item.orientationMode.coerceIn(0, 2))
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
            val profileName = obj.optString("globalProfile", PerformanceProfile.BALANCED.name)
            val profile = runCatching { PerformanceProfile.valueOf(profileName) }
                .getOrDefault(PerformanceProfile.BALANCED)
            GlobalSettings(
                staggerDelaySec = obj.optInt("staggerDelaySec", 10).coerceIn(3, 60),
                keepScreenAwake = obj.optBoolean("keepScreenAwake", true),
                defaultTargetLink = obj.optString("defaultTargetLink", ""),
                showFloatingBubble = obj.optBoolean("showFloatingBubble", true),
                globalProfile = profile,
                globalCpuCapPercent = obj.optInt("globalCpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                globalRamLimitMb = obj.optInt("globalRamLimitMb", profile.defaultRamLimitMb).coerceIn(0, 8192),
                globalAutoRejoin = obj.optBoolean("globalAutoRejoin", true),
                globalScheduledRejoinMin = obj.optInt("globalScheduledRejoinMin", 0).coerceAtLeast(0),
                globalAutoTap = obj.optBoolean("globalAutoTap", false),
                globalTapIntervalSec = obj.optInt("globalTapIntervalSec", 180).coerceIn(1, 900),
                globalAntiAfkSwipe = obj.optBoolean("globalAntiAfkSwipe", false),
                screenOrientationMode = obj.optInt("screenOrientationMode", 0).coerceIn(0, 2),
                targetSmallestWidthDp = obj.optInt("targetSmallestWidthDp", 540).coerceIn(320, 960),
                autoApplyDisplayTweaks = obj.optBoolean("autoApplyDisplayTweaks", false),
                focusBoostEnabled = obj.optBoolean("focusBoostEnabled", true),
                forceLowGraphicsXml = obj.optBoolean("forceLowGraphicsXml", false)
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
        obj.put("showFloatingBubble", settings.showFloatingBubble)
        obj.put("globalProfile", settings.globalProfile.name)
        obj.put("globalCpuCapPercent", settings.globalCpuCapPercent.coerceIn(10, 100))
        obj.put("globalRamLimitMb", settings.globalRamLimitMb.coerceIn(0, 8192))
        obj.put("globalAutoRejoin", settings.globalAutoRejoin)
        obj.put("globalScheduledRejoinMin", settings.globalScheduledRejoinMin.coerceAtLeast(0))
        obj.put("globalAutoTap", settings.globalAutoTap)
        obj.put("globalTapIntervalSec", settings.globalTapIntervalSec.coerceIn(1, 900))
        obj.put("globalAntiAfkSwipe", settings.globalAntiAfkSwipe)
        obj.put("screenOrientationMode", settings.screenOrientationMode.coerceIn(0, 2))
        obj.put("targetSmallestWidthDp", settings.targetSmallestWidthDp.coerceIn(320, 960))
        obj.put("autoApplyDisplayTweaks", settings.autoApplyDisplayTweaks)
        obj.put("focusBoostEnabled", settings.focusBoostEnabled)
        obj.put("forceLowGraphicsXml", settings.forceLowGraphicsXml)
        prefs.edit().putString("global_settings_json", obj.toString()).apply()
    }

    private fun migrateFromLegacy(): MutableList<InstanceConfig> {
        val raw = legacyPrefs.getString("instances_json", null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<InstanceConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val profileName = obj.optString("performanceProfile", PerformanceProfile.BALANCED.name)
                val profile = runCatching { PerformanceProfile.valueOf(profileName) }
                    .getOrDefault(PerformanceProfile.BALANCED)
                val legacyMs = obj.optLong("tapIntervalMs", 180000L)
                val intervalSec = ((legacyMs / 1000L).toInt()).coerceIn(1, 900)
                result.add(
                    InstanceConfig(
                        id = obj.optString("id", "inst_${i + 1}"),
                        accountLabel = obj.optString("accountLabel", "Instance ${i + 1}"),
                        packageName = obj.optString("packageName", "com.roblox.client"),
                        placeIdOrLink = obj.optString("placeIdOrLink", ""),
                        autoRejoin = obj.optBoolean("autoRejoin", true),
                        autoTapEnabled = obj.optBoolean("autoTapEnabled", true),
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
