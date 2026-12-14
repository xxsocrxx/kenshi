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
    OFF("Off (Unlimited)", 100, 0, 854, 480, 160, 0),
    ULTRA_SAVER("Ultra Saver", 25, 1536, 480, 270, 115, 12),
    BALANCED("Balanced", 50, 2048, 640, 360, 140, 5),
    PERFORMANCE("Performance", 80, 3584, 854, 480, 160, 0),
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
    val robloxUsername: String = "",
    val placeIdOrLink: String = "",
    val autoRejoin: Boolean = true,
    val scheduledRejoinMinutes: Int = 0,
    val autoTapEnabled: Boolean = true,
    val tapIntervalSec: Int = 180,
    val antiAfkJumpSwipe: Boolean = true,
    val tapPoints: List<TapPoint> = listOf(TapPoint(0.88f, 0.76f)),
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
    val globalAutoTap: Boolean = true,
    val globalTapIntervalSec: Int = 180,
    val globalAntiAfkSwipe: Boolean = true,
    val screenOrientationMode: Int = 2, // 0 = Auto, 1 = Portrait, 2 = Landscape
    val targetSmallestWidthDp: Int = 540,
    val autoApplyDisplayTweaks: Boolean = false,
    val focusBoostEnabled: Boolean = true,
    val forceLowGraphicsXml: Boolean = false
)
