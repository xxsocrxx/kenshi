package com.kenshi.multimanager.service

import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.root.TelemetrySnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

data class InstanceRuntime(
    val instanceId: String,
    val userId: Int = 0,
    val pid: Int = -1,
    val displayId: Int = -1,
    val cpuPercent: Int = 0,
    val ramUsedMb: Int = 0,
    val fps: Int = 0,
    val frameWidth: Int = 640,
    val frameHeight: Int = 360,
    val isPortrait: Boolean = false,
    val detectedUsername: String = "",
    val currentPlaceId: String = "",
    val placeEnteredAtMs: Long = 0L,
    val hasTeleportedYet: Boolean = false,
    val state: InstanceState = InstanceState.STOPPED,
    val isAutoTapping: Boolean = false,
    val lastTapEpochMs: Long = 0L,
    val lastUserTouchEpochMs: Long = 0L,
    val lastLaunchEpochMs: Long = 0L,
    val lastRejoinEpochMs: Long = 0L,
    val startedAtEpochMs: Long = 0L,
    val rejoinCount: Int = 0,
    val tapCycleIndex: Int = 0,
    val tapCount: Int = 0,
    val nextTapInSec: Int = 0,
    val lastAutoTapAtMs: Long = 0L,
    val teleportingSinceMs: Long = 0L,
    val lastLogReason: String = "",
    val statusNote: String = "Stopped"
)

object SessionRuntimeState {

    @Volatile
    var telemetry: TelemetrySnapshot = TelemetrySnapshot(0f, 0f, 0, 0)

    @Volatile
    var rootAvailable: Boolean = false

    @Volatile
    var daemonConnected: Boolean = false

    @Volatile
    var screenBridgeStatus: String = "Ready · embedded"

    @Volatile
    var activeFocusedInstanceId: String? = null

    @Volatile
    var isRecordingTap: Boolean = false

    @Volatile
    var ecoPreviewPaused: Boolean = false

    @Volatile
    var lastUserUiInteractionMs: Long = System.currentTimeMillis()

    val runtimeById = ConcurrentHashMap<String, InstanceRuntime>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun markUiInteraction() {
        lastUserUiInteractionMs = System.currentTimeMillis()
    }

    fun markUserTouched(instanceId: String) {
        val now = System.currentTimeMillis()
        lastUserUiInteractionMs = now
        val cur = runtimeById[instanceId] ?: return
        runtimeById[instanceId] = cur.copy(lastUserTouchEpochMs = now)
    }

    fun isIdleDrawPaused(idleStopEnabled: Boolean): Boolean {
        if (ecoPreviewPaused) return true
        if (!idleStopEnabled) return false
        return (System.currentTimeMillis() - lastUserUiInteractionMs) >= 180_000L
    }

    fun notifyChanged() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }
}
