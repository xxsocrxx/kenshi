package com.kenshi.multimanager.model

enum class LiveViewMode(val label: String, val spanCount: Int) {
    GRID("Grid", 3),
    WALL("Wall", 5),
    LIST("List", 1),
    FOCUS("Focus", 1)
}

enum class ScreenConnectionMode(val label: String) {
    AUTO("Auto"),
    ROOT("Root"),
    ADB("ADB"),
    WIRELESS("Wireless")
}

enum class UiLookTheme(val label: String) {
    NIGHT("Night"),
    CLASSIC("Classic")
}

enum class PerformanceProfile(
    val label: String,
    val subtitle: String,
    val defaultCpuCapPercent: Int,
    val defaultRamLimitMb: Int,
    val virtualWidth: Int,
    val virtualHeight: Int,
    val virtualDpi: Int,
    val niceLevel: Int,
    val bgFpsLimit: Int,
    val estGbPerInstance: Float
) {
    PERFORMANCE(
        label = "Performance",
        subtitle = "Full quality for strong devices. Fewer instances.",
        defaultCpuCapPercent = 100,
        defaultRamLimitMb = 0,
        virtualWidth = 960,
        virtualHeight = 540,
        virtualDpi = 180,
        niceLevel = 0,
        bgFpsLimit = 0,
        estGbPerInstance = 1.85f
    ),
    BALANCED(
        label = "Balanced",
        subtitle = "Smooth play with sensible limits. The default.",
        defaultCpuCapPercent = 65,
        defaultRamLimitMb = 2048,
        virtualWidth = 854,
        virtualHeight = 480,
        virtualDpi = 160,
        niceLevel = 4,
        bgFpsLimit = 12,
        estGbPerInstance = 1.45f
    ),
    OPTIMIZED(
        label = "Optimized",
        subtitle = "For AFK farming on mid and low devices. More instances.",
        defaultCpuCapPercent = 45,
        defaultRamLimitMb = 1700,
        virtualWidth = 720,
        virtualHeight = 405,
        virtualDpi = 140,
        niceLevel = 8,
        bgFpsLimit = 8,
        estGbPerInstance = 1.25f
    ),
    ULTRA_SAVER(
        label = "Ultra saver",
        subtitle = "Lowest RAM and CPU use. For weak cloud phones.",
        defaultCpuCapPercent = 25,
        defaultRamLimitMb = 1400,
        virtualWidth = 640,
        virtualHeight = 360,
        virtualDpi = 130,
        niceLevel = 12,
        bgFpsLimit = 5,
        estGbPerInstance = 1.00f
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
    val userId: Int = 0, // BlackBox virtual user slot (0, 1, 2, ...)
    val appSourceType: String = "device copy",
    val appVersionName: String = "",
    val robloxUsername: String = "",
    val assignedAccountId: String = "",
    val lastInjectedCookieHash: String = "",
    val placeIdOrLink: String = "",
    val gameName: String = "",
    val lastKnownPlaceId: String = "",
    val autoExecDir: String = "Delta/Autoexecute",
    val autoRejoin: Boolean = true,
    val scheduledRejoinMinutes: Int = 0,
    val stallWatchMinutes: Int = 0,
    val rejoinLastPlace: Boolean = true,
    val autoTapEnabled: Boolean = false,
    val tapIntervalMs: Long = 180_000L,
    val tapOnlyInGame: Boolean = true,
    val tapRecordedPlaceId: String = "",
    val antiAfkJumpSwipe: Boolean = false,
    val tapPoints: List<TapPoint> = listOf(TapPoint(0.50f, 0.50f)),
    val cpuCapPercent: Int = 25,
    val ramLimitMb: Int = 1400,
    val performanceProfile: PerformanceProfile = PerformanceProfile.ULTRA_SAVER,
    val orientationMode: Int = 0, // 0 = Landscape default, 1 = Portrait
    val isRunning: Boolean = false,
    val virtualDisplayId: Int = -1,
    val rejoinCount: Int = 0,
    val startedAtEpochMs: Long = 0L,
    val statusText: String = "Stopped"
) {
    val tapIntervalSec: Int
        get() = ((tapIntervalMs / 1000L).toInt()).coerceAtLeast(1)
}

data class GlobalSettings(
    val uiLookTheme: UiLookTheme = UiLookTheme.NIGHT,
    val gridColumns: Int = 3,
    val showCardTelemetry: Boolean = true,
    val showCardUsername: Boolean = true,
    val staggerDelaySec: Int = 20,
    val keepScreenAwake: Boolean = true,
    val defaultTargetLink: String = "",
    val defaultGameName: String = "",
    val showFloatingBubble: Boolean = true,
    val globalProfile: PerformanceProfile = PerformanceProfile.ULTRA_SAVER,
    val globalCpuCapPercent: Int = 25,
    val globalRamLimitMb: Int = 1400,
    val globalAutoRejoin: Boolean = true,
    val globalScheduledRejoinMin: Int = 0,
    val globalStallWatchMin: Int = 0,
    val globalRejoinLastPlace: Boolean = true,
    val globalAutoTap: Boolean = false,
    val globalTapIntervalMs: Long = 180_000L,
    val globalTapOnlyInGame: Boolean = true,
    val globalTapPlaceLock: Boolean = true,
    val globalAntiAfkSwipe: Boolean = false,
    val screenOrientationMode: Int = 0, // 0 = Auto, 1 = Portrait, 2 = Landscape
    val targetSmallestWidthDp: Int = 700,
    val autoApplyDisplayTweaks: Boolean = false,
    val screenConnectionMode: ScreenConnectionMode = ScreenConnectionMode.AUTO,
    val adbPort: Int = 5555,
    val lowerHiddenCpu: Boolean = true,
    val idleDrawStop3Min: Boolean = false,
    val focusBoostEnabled: Boolean = true,
    val frameLimiterBg: Boolean = true,
    val swapOutUnwatched: Boolean = false,
    val periodicRamTrim5Min: Boolean = true,
    val muteBackgroundAudio: Boolean = true,
    val forceLowGraphicsXml: Boolean = true,
    val discordWebhookUrl: String = "",
    val benchmarkGips: Int = 0
) {
    val globalTapIntervalSec: Int
        get() = ((globalTapIntervalMs / 1000L).toInt()).coerceAtLeast(1)
}
