package com.kenshi.multimanager.model

enum class LiveViewMode(val label: String, val spanCount: Int) {
    GRID("Grid", 2),
    WALL("Wall", 3),
    LIST("List", 1),
    FOCUS("Focus", 1)
}

enum class PerformanceProfile(
    val label: String,
    val defaultCpuCapPercent: Int,
    val defaultRamLimitMb: Int,
    val virtualWidth: Int,
    val virtualHeight: Int,
    val virtualDpi: Int,
    val niceLevel: Int
) {
    OFF("Unlimited", 100, 0, 854, 480, 160, 0),
    ULTRA_SAVER("Low", 25, 1536, 480, 270, 115, 12),
    BALANCED("Balanced", 50, 2048, 640, 360, 140, 5),
    PERFORMANCE("High", 80, 3584, 854, 480, 160, 0),
    CUSTOM("Custom", 50, 2048, 640, 360, 140, 4)
}

data class TapPoint(
    val xRatio: Float,
    val yRatio: Float
)

enum class InstanceState(val label: String) {
    STOPPED("Stopped"),
    QUEUED("Queued"),
    STARTING("Starting"),
    JOINING("Joining"),
    IN_GAME("In game"),
    TELEPORTING("Teleporting"),
    DISCONNECTED("Disconnected"),
    REJOINING("Rejoining"),
    ERROR("Error")
}

data class InstanceConfig(
    val id: String,
    val accountLabel: String,
    val packageName: String = "com.roblox.client",
    val userId: Int = 0,
    val robloxUsername: String = "",
    val placeIdOrLink: String = "",
    val autoRejoin: Boolean = true,
    val scheduledRejoinMinutes: Int = 0,
    val autoTapEnabled: Boolean = false,
    val tapIntervalSec: Int = 180,
    val antiAfkJumpSwipe: Boolean = false,
    val tapPoints: List<TapPoint> = listOf(TapPoint(0.50f, 0.50f)),
    val cpuCapPercent: Int = 50,
    val ramLimitMb: Int = 2048,
    val performanceProfile: PerformanceProfile = PerformanceProfile.BALANCED,
    val orientationMode: Int = 0, // 0 = Auto, 1 = Portrait, 2 = Landscape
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
    val showFloatingBubble: Boolean = true,
    val globalProfile: PerformanceProfile = PerformanceProfile.BALANCED,
    val globalCpuCapPercent: Int = 50,
    val globalRamLimitMb: Int = 2048,
    val globalAutoRejoin: Boolean = true,
    val globalScheduledRejoinMin: Int = 0,
    val globalAutoTap: Boolean = false,
    val globalTapIntervalSec: Int = 180,
    val globalAntiAfkSwipe: Boolean = false,
    val screenOrientationMode: Int = 0, // 0 = Otomatis, 1 = Tegak, 2 = Miring
    val targetSmallestWidthDp: Int = 540,
    val autoApplyDisplayTweaks: Boolean = false,
    val focusBoostEnabled: Boolean = true,
    val forceLowGraphicsXml: Boolean = false
)
