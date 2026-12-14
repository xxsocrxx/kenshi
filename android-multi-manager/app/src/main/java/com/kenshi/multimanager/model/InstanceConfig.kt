package com.kenshi.multimanager.model

enum class LiveViewMode(val label: String, val spanCount: Int) {
    GRID("Grid", 2),
    WALL("Wall", 2),
    LIST("List", 1),
    FOCUS("Focus", 1)
}

enum class PerformanceProfile(
    val label: String,
    val defaultCpuCapPercent: Int,
    val virtualWidth: Int,
    val virtualHeight: Int,
    val virtualDpi: Int,
    val niceLevel: Int
) {
    OFF("Off (Unlimited)", 100, 854, 480, 160, 0),
    ULTRA_SAVER("Ultra Saver", 25, 426, 240, 110, 12),
    BALANCED("Balanced", 50, 640, 360, 140, 5),
    PERFORMANCE("Performance", 80, 854, 480, 160, 0),
    CUSTOM("Custom Slider", 60, 640, 360, 140, 4)
}

data class TapPoint(
    val xRatio: Float,
    val yRatio: Float
)

enum class InstanceState(val label: String) {
    STOPPED("Stopped"),
    QUEUED("Queued"),
    STARTING("Starting"),
    IN_GAME("In game"),
    REJOINING("Rejoining"),
    ERROR("Error")
}

data class InstanceConfig(
    val id: String,
    val accountLabel: String,
    val packageName: String = "com.roblox.client",
    val placeIdOrLink: String = "",
    val autoRejoin: Boolean = true,
    val scheduledRejoinMinutes: Int = 0,
    val autoTapEnabled: Boolean = true,
    val tapIntervalSec: Int = 180,
    val antiAfkJumpSwipe: Boolean = true,
    val tapPoints: List<TapPoint> = listOf(TapPoint(0.5f, 0.65f)),
    val cpuCapPercent: Int = 50,
    val performanceProfile: PerformanceProfile = PerformanceProfile.BALANCED,
    val isRunning: Boolean = false,
    val virtualDisplayId: Int = -1,
    val rejoinCount: Int = 0,
    val startedAtEpochMs: Long = 0L,
    val statusText: String = "Stopped"
)

data class GlobalSettings(
    val staggerDelaySec: Int = 10,
    val keepScreenAwake: Boolean = true,
    val defaultTargetLink: String = "",
    val showFloatingBubble: Boolean = true
)
