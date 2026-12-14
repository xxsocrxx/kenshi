package com.kenshi.multimanager.model

enum class LiveViewMode(val label: String, val spanCount: Int) {
    GRID("Grid", 2),
    WALL("Wall", 3),
    LIST("List", 1),
    FOCUS("Focus", 1)
}

enum class PerformanceProfile(val label: String, val defaultCpuCapPercent: Int) {
    ULTRA_SAVER("Ultra Saver", 35),
    BALANCED("Balanced", 60),
    PERFORMANCE("Performance", 85)
}

data class TapPoint(
    val xRatio: Float,
    val yRatio: Float,
    val intervalMs: Long = 1000L
)

data class InstanceConfig(
    val id: String,
    val accountLabel: String,
    val placeIdOrLink: String,
    val autoRejoin: Boolean = true,
    val autoTapEnabled: Boolean = false,
    val tapIntervalMs: Long = 1000L,
    val tapPoints: List<TapPoint> = emptyList(),
    val autoExecuteScript: String = "",
    val cpuCapPercent: Int = 60,
    val performanceProfile: PerformanceProfile = PerformanceProfile.BALANCED,
    val isRunning: Boolean = false,
    val statusText: String = "Idle"
)
