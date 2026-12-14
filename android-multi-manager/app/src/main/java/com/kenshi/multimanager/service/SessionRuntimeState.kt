package com.kenshi.multimanager.service

import android.graphics.Bitmap
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.root.TelemetrySnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

data class InstanceRuntime(
    val instanceId: String,
    val pid: Int = -1,
    val displayId: Int = -1,
    val cpuPercent: Int = 0,
    val ramUsedMb: Int = 0,
    val frameWidth: Int = 640,
    val frameHeight: Int = 360,
    val isPortrait: Boolean = false,
    val detectedUsername: String = "",
    val state: InstanceState = InstanceState.STOPPED,
    val isAutoTapping: Boolean = false,
    val lastTapEpochMs: Long = 0L,
    val lastUserTouchEpochMs: Long = 0L,
    val lastLaunchEpochMs: Long = 0L,
    val lastRejoinEpochMs: Long = 0L,
    val startedAtEpochMs: Long = 0L,
    val rejoinCount: Int = 0,
    val tapCycleIndex: Int = 0,
    val latestFrame: Bitmap? = null,
    val statusNote: String = "Stopped"
)

object SessionRuntimeState {

    @Volatile
    var telemetry: TelemetrySnapshot = TelemetrySnapshot(0f, 0f, 0, 0)

    @Volatile
    var rootAvailable: Boolean = false

    @Volatile
    var daemonConnected: Boolean = false

    val runtimeById = ConcurrentHashMap<String, InstanceRuntime>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun markUserTouched(instanceId: String) {
        val cur = runtimeById[instanceId] ?: return
        runtimeById[instanceId] = cur.copy(lastUserTouchEpochMs = System.currentTimeMillis())
    }

    fun notifyChanged() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }
}
