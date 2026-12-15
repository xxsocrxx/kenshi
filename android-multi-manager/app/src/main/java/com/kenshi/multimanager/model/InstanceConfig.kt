package com.kenshi.multimanager.model

enum class LiveViewMode(val label: String, val spanCount: Int) {
    GRID("Grid", 2),
    WALL("Wall", 3),
    LIST("List", 1),
    FOCUS("Focus", 1)
}

enum class PerformanceProfile(
    val label: String,
    val description: String,
    val defaultCpuCapPercent: Int,
    val defaultRamLimitMb: Int,
    val virtualWidth: Int,
    val virtualHeight: Int,
    val virtualDpi: Int,
    val niceLevel: Int,
    val estGbPerInstance: Float
) {
    ULTRA_SAVER(
        label = "Ultra Saver",
        description = "Lowest RAM & CPU. 640x360 • Gfx 1 • Mute • 5m trim.",
        defaultCpuCapPercent = 25,
        defaultRamLimitMb = 1400,
        virtualWidth = 640,
        virtualHeight = 360,
        virtualDpi = 130,
        niceLevel = 12,
        estGbPerInstance = 1.05f
    ),
    OPTIMIZED(
        label = "Optimized",
        description = "Balanced AFK farming for 4-6 accounts.",
        defaultCpuCapPercent = 40,
        defaultRamLimitMb = 1700,
        virtualWidth = 640,
        virtualHeight = 360,
        virtualDpi = 140,
        niceLevel = 8,
        estGbPerInstance = 1.25f
    ),
    BALANCED(
        label = "Balanced",
        description = "Smooth play with sensible background limits.",
        defaultCpuCapPercent = 55,
        defaultRamLimitMb = 2048,
        virtualWidth = 854,
        virtualHeight = 480,
        virtualDpi = 160,
        niceLevel = 4,
        estGbPerInstance = 1.50f
    ),
    PERFORMANCE(
        label = "Performance",
        description = "Full uncapped quality for fewer instances.",
        defaultCpuCapPercent = 100,
        defaultRamLimitMb = 0,
        virtualWidth = 960,
        virtualHeight = 540,
        virtualDpi = 180,
        niceLevel = 0,
        estGbPerInstance = 1.85f
    );

    companion object {
        fun fromSavedName(raw: String?): PerformanceProfile {
            return when (raw?.uppercase()) {
                "ULTRA_SAVER" -> ULTRA_SAVER
                "OPTIMIZED" -> OPTIMIZED
                "BALANCED", "CUSTOM" -> BALANCED
                "PERFORMANCE", "OFF" -> PERFORMANCE
                else -> ULTRA_SAVER
            }
        }
    }
}

data class TapPoint(
    val xRatio: Float,
    val yRatio: Float
)

enum class InstanceState(val label: String) {
    STOPPED("Stopped"),
    QUEUED("Queued"),
    STARTING("Starting"),
    ON_HOME("On home"),
    JOINING("Joining"),
    IN_GAME("In game"),
    TELEPORTING("Teleporting"),
    DISCONNECTED("Disconnected"),
    REJOINING("Rejoining"),
    UPDATE_REQUIRED("Update Roblox"),
    ERROR("Error")
}

data class InstanceConfig(
    val id: String,
    val accountLabel: String,
    val packageName: String = "com.roblox.client",
    val userId: Int = 0,
    val robloxUsername: String = "",
    val assignedAccountId: String = "",
    val lastInjectedCookieHash: String = "",
    val placeIdOrLink: String = "",
    val gameName: String = "",
    val lastKnownPlaceId: String = "",
    val autoRejoin: Boolean = true,
    val scheduledRejoinMinutes: Int = 0,
    val stallWatchMinutes: Int = 0,
    val rejoinLastPlace: Boolean = true,
    val autoTapEnabled: Boolean = false,
    val tapIntervalSec: Int = 180,
    val tapOnlyInGame: Boolean = true,
    val tapRecordedPlaceId: String = "",
    val antiAfkJumpSwipe: Boolean = false,
    val tapPoints: List<TapPoint> = listOf(TapPoint(0.50f, 0.50f)),
    val cpuCapPercent: Int = 25,
    val ramLimitMb: Int = 1400,
    val performanceProfile: PerformanceProfile = PerformanceProfile.ULTRA_SAVER,
    val orientationMode: Int = 0, // 0 = Landscape default VD locked, 1 = Portrait VD
    val isRunning: Boolean = false,
    val virtualDisplayId: Int = -1,
    val rejoinCount: Int = 0,
    val startedAtEpochMs: Long = 0L,
    val statusText: String = "Stopped"
)

data class GlobalSettings(
    val staggerDelaySec: Int = 20,
    val keepScreenAwake: Boolean = true,
    val defaultTargetLink: String = "",
    val defaultGameName: String = "",
    val showFloatingBubble: Boolean = false,
    val globalProfile: PerformanceProfile = PerformanceProfile.ULTRA_SAVER,
    val globalCpuCapPercent: Int = 25,
    val globalRamLimitMb: Int = 1400,
    val globalAutoRejoin: Boolean = true,
    val globalScheduledRejoinMin: Int = 0,
    val globalStallWatchMin: Int = 0,
    val globalRejoinLastPlace: Boolean = true,
    val globalAutoTap: Boolean = false,
    val globalTapIntervalSec: Int = 180,
    val globalTapOnlyInGame: Boolean = true,
    val globalTapPlaceLock: Boolean = true,
    val globalAntiAfkSwipe: Boolean = false,
    val screenOrientationMode: Int = 0, // 0 = Auto (UNSPECIFIED), 1 = Portrait, 2 = Landscape
    val targetSmallestWidthDp: Int = 700,
    val autoApplyDisplayTweaks: Boolean = false,
    val lowerHiddenCpu: Boolean = true,
    val idleDrawStop3Min: Boolean = false,
    val focusBoostEnabled: Boolean = true,
    val frameLimiterBg: Boolean = true,
    val periodicRamTrim5Min: Boolean = true,
    val muteBackgroundAudio: Boolean = true,
    val forceLowGraphicsXml: Boolean = true,
    val discordWebhookUrl: String = ""
)
