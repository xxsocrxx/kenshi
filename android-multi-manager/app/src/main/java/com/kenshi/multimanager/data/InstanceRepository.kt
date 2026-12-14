package com.kenshi.multimanager.data

import android.content.Context
import com.kenshi.multimanager.model.InstanceConfig
import com.kenshi.multimanager.model.PerformanceProfile
import com.kenshi.multimanager.model.TapPoint
import org.json.JSONArray
import org.json.JSONObject

class InstanceRepository(context: Context) {

    private val prefs = context.getSharedPreferences("kenshi_instances_prefs", Context.MODE_PRIVATE)

    fun loadInstances(): MutableList<InstanceConfig> {
        val raw = prefs.getString("instances_json", null)
        if (raw.isNullOrBlank()) {
            return createDefaultInstances().also { saveInstances(it) }
        }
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
                            xRatio = tObj.optDouble("xRatio", 0.5).toFloat(),
                            yRatio = tObj.optDouble("yRatio", 0.5).toFloat(),
                            intervalMs = tObj.optLong("intervalMs", 1000L)
                        )
                    )
                }
                val profileName = obj.optString("performanceProfile", PerformanceProfile.BALANCED.name)
                val profile = runCatching { PerformanceProfile.valueOf(profileName) }
                    .getOrDefault(PerformanceProfile.BALANCED)

                result.add(
                    InstanceConfig(
                        id = obj.optString("id", "inst_${i + 1}"),
                        accountLabel = obj.optString("accountLabel", "Account ${i + 1}"),
                        placeIdOrLink = obj.optString("placeIdOrLink", ""),
                        autoRejoin = obj.optBoolean("autoRejoin", true),
                        autoTapEnabled = obj.optBoolean("autoTapEnabled", false),
                        tapIntervalMs = obj.optLong("tapIntervalMs", 1000L),
                        tapPoints = taps,
                        autoExecuteScript = obj.optString("autoExecuteScript", ""),
                        cpuCapPercent = obj.optInt("cpuCapPercent", profile.defaultCpuCapPercent).coerceIn(10, 100),
                        performanceProfile = profile,
                        isRunning = obj.optBoolean("isRunning", false),
                        statusText = obj.optString("statusText", "Idle")
                    )
                )
            }
            if (result.isEmpty()) createDefaultInstances() else result
        } catch (_: Exception) {
            createDefaultInstances()
        }
    }

    fun saveInstances(instances: List<InstanceConfig>) {
        val arr = JSONArray()
        for (item in instances) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("accountLabel", item.accountLabel)
            obj.put("placeIdOrLink", item.placeIdOrLink)
            obj.put("autoRejoin", item.autoRejoin)
            obj.put("autoTapEnabled", item.autoTapEnabled)
            obj.put("tapIntervalMs", item.tapIntervalMs)
            obj.put("autoExecuteScript", item.autoExecuteScript)
            obj.put("cpuCapPercent", item.cpuCapPercent.coerceIn(10, 100))
            obj.put("performanceProfile", item.performanceProfile.name)
            obj.put("isRunning", item.isRunning)
            obj.put("statusText", item.statusText)

            val tapArr = JSONArray()
            for (tp in item.tapPoints) {
                val tObj = JSONObject()
                tObj.put("xRatio", tp.xRatio.toDouble())
                tObj.put("yRatio", tp.yRatio.toDouble())
                tObj.put("intervalMs", tp.intervalMs)
                tapArr.put(tObj)
            }
            obj.put("tapPoints", tapArr)
            arr.put(obj)
        }
        prefs.edit().putString("instances_json", arr.toString()).apply()
    }

    private fun createDefaultInstances(): MutableList<InstanceConfig> = mutableListOf(
        InstanceConfig(
            id = "inst_1",
            accountLabel = "Instance 1 (@MainFarm)",
            placeIdOrLink = "2753915549",
            autoRejoin = true,
            autoTapEnabled = true,
            tapIntervalMs = 750L,
            tapPoints = listOf(TapPoint(0.5f, 0.72f, 750L)),
            autoExecuteScript = "print('Kenshi AutoExec #1')",
            cpuCapPercent = 65,
            performanceProfile = PerformanceProfile.BALANCED
        ),
        InstanceConfig(
            id = "inst_2",
            accountLabel = "Instance 2 (@AltAFK)",
            placeIdOrLink = "",
            autoRejoin = true,
            autoTapEnabled = false,
            tapIntervalMs = 1200L,
            tapPoints = listOf(TapPoint(0.8f, 0.8f, 1200L)),
            autoExecuteScript = "",
            cpuCapPercent = 35,
            performanceProfile = PerformanceProfile.ULTRA_SAVER
        )
    )
}
