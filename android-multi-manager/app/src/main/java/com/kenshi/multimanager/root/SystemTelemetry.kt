package com.kenshi.multimanager.root

import com.kenshi.multimanager.model.PerformanceProfile
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class TelemetrySnapshot(
    val ramUsedGb: Float,
    val ramTotalGb: Float,
    val ramPercent: Int,
    val totalCpuPercent: Int
)

object SystemTelemetry {

    private data class CpuSample(val total: Long, val idle: Long)
    private data class ProcCpuSample(val procTicks: Long, val sysTotalTicks: Long)

    @Volatile
    private var prevSysCpu: CpuSample? = null

    private val prevProcSamples = ConcurrentHashMap<Int, ProcCpuSample>()
    private val appliedNiceForPid = ConcurrentHashMap<Int, Int>()
    private val appliedCpuCapForPid = ConcurrentHashMap<Int, Int>()
    private val appliedMemCgForPid = ConcurrentHashMap<Int, Int>()
    private val lastReclaimEpochForPid = ConcurrentHashMap<Int, Long>()
    private val hardOomStrikeCount = ConcurrentHashMap<Int, Int>()

    fun readSystemSnapshot(): TelemetrySnapshot {
        val (usedGb, totalGb, ramPct) = readMemInfo()
        val cpuPct = readTotalCpuPercent()
        return TelemetrySnapshot(
            ramUsedGb = usedGb,
            ramTotalGb = totalGb,
            ramPercent = ramPct,
            totalCpuPercent = cpuPct
        )
    }

    fun readProcessCpuPercent(pid: Int): Int {
        if (pid <= 0) return 0
        val sysTotal = readSysTotalTicks() ?: return 0
        val procTicks = readProcTicks(pid) ?: return 0
        val prev = prevProcSamples.put(pid, ProcCpuSample(procTicks, sysTotal)) ?: return 0
        val deltaSys = (sysTotal - prev.sysTotalTicks).coerceAtLeast(1L)
        val deltaProc = (procTicks - prev.procTicks).coerceAtLeast(0L)
        val rawPct = (deltaProc * 100.0) / deltaSys.toDouble()
        val rounded = rawPct.toInt().coerceIn(0, 100)
        return if (deltaProc > 0L && rounded == 0) 1 else rounded
    }

    fun readProcessRamMb(pid: Int): Int {
        if (pid <= 0) return 0
        val text = runCatching { File("/proc/$pid/status").readText() }.getOrNull()
            ?: RootShell.exec("grep -E '^(VmRSS|RssAnon|RssFile):' /proc/$pid/status 2>/dev/null || true", timeoutMs = 2000L).output
        if (text.isBlank()) return 0
        for (line in text.lineSequence()) {
            if (line.startsWith("VmRSS:")) {
                val kb = extractKb(line)
                if (kb > 0L) return (kb / 1024L).toInt()
            }
        }
        return 0
    }

    /**
     * Applies both CPU throttling (renice + 80ms daemon duty-cycle) and RAM limiting
     * (cgroup soft limit if supported + trim-memory + kernel /proc/<pid>/reclaim).
     * Returns true if hard RAM ceiling (>115% of ramLimitMb) persisted 3 ticks and clean rejoin is advised.
     */
    fun applyPerformanceControls(
        pid: Int,
        packageName: String,
        profile: PerformanceProfile,
        cpuCapPercent: Int,
        ramLimitMb: Int,
        measuredRamMb: Int,
        userId: Int = 0,
        periodicRamTrimEnabled: Boolean = true
    ): Boolean {
        if (pid <= 0) return false
        val effectiveCpuCap = if (profile == PerformanceProfile.PERFORMANCE && cpuCapPercent >= 95) 100 else cpuCapPercent.coerceIn(10, 100)
        val effectiveRamMb = if (profile == PerformanceProfile.PERFORMANCE && ramLimitMb <= 0) 0 else ramLimitMb.coerceAtLeast(0)

        if (appliedNiceForPid[pid] != profile.niceLevel) {
            appliedNiceForPid[pid] = profile.niceLevel
            RootShell.exec("renice -n ${profile.niceLevel} -p $pid >/dev/null 2>&1 || true", timeoutMs = 2000L)
            RootShell.exec("echo -300 > /proc/$pid/oom_score_adj 2>/dev/null || true", timeoutMs = 2000L)
        }

        if (appliedCpuCapForPid[pid] != effectiveCpuCap) {
            appliedCpuCapForPid[pid] = effectiveCpuCap
            DaemonClient.setPidCpuCap(pid, effectiveCpuCap)
            RootShell.exec(
                if (effectiveCpuCap <= 65) {
                    "echo $pid > /dev/cpuctl/bg_non_interactive/tasks 2>/dev/null || true; " +
                        "echo $pid > /dev/stune/background/tasks 2>/dev/null || true"
                } else {
                    "echo $pid > /dev/cpuctl/tasks 2>/dev/null || true; " +
                        "echo $pid > /dev/stune/top-app/tasks 2>/dev/null || true"
                },
                timeoutMs = 2000L
            )
        }

        if (effectiveRamMb in 512..8192) {
            if (appliedMemCgForPid[pid] != effectiveRamMb) {
                appliedMemCgForPid[pid] = effectiveRamMb
                val bytes = effectiveRamMb.toLong() * 1024L * 1024L
                RootShell.exec(
                    """
                    for d in /dev/memcg /sys/fs/cgroup/memory; do
                      if [ -d "${'$'}d" ]; then
                        mkdir -p "${'$'}d/kenshi_$pid" 2>/dev/null || true
                        echo $bytes > "${'$'}d/kenshi_$pid/memory.soft_limit_in_bytes" 2>/dev/null || true
                        echo $bytes > "${'$'}d/kenshi_$pid/memory.high" 2>/dev/null || true
                        echo $pid > "${'$'}d/kenshi_$pid/cgroup.procs" 2>/dev/null || true
                      fi
                    done
                    """.trimIndent(),
                    timeoutMs = 2500L
                )
            }

            if (measuredRamMb > 0) {
                val now = System.currentTimeMillis()
                val softThreshold = (effectiveRamMb * 88) / 100
                if (measuredRamMb >= softThreshold) {
                    val lastReclaim = lastReclaimEpochForPid[pid] ?: 0L
                    if (now - lastReclaim >= 20_000L) {
                        lastReclaimEpochForPid[pid] = now
                        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
                        val uid = userId.coerceAtLeast(0)
                        RootShell.exec(
                            "am send-trim-memory --user $uid $safePkg RUNNING_CRITICAL >/dev/null 2>&1 || true; " +
                                "echo all > /proc/$pid/reclaim 2>/dev/null || true",
                            timeoutMs = 2500L
                        )
                    }
                }

                val hardThreshold = (effectiveRamMb * 115) / 100
                if (measuredRamMb >= hardThreshold) {
                    val strikes = (hardOomStrikeCount[pid] ?: 0) + 1
                    hardOomStrikeCount[pid] = strikes
                    if (strikes >= 3) {
                        hardOomStrikeCount[pid] = 0
                        return true
                    }
                } else {
                    hardOomStrikeCount[pid] = 0
                }
            }
        }
        if (periodicRamTrimEnabled) {
            val now = System.currentTimeMillis()
            val lastTrim = lastReclaimEpochForPid[pid] ?: 0L
            if (now - lastTrim >= 300_000L) {
                lastReclaimEpochForPid[pid] = now
                val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
                val uid = userId.coerceAtLeast(0)
                RootShell.exec(
                    "am send-trim-memory --user $uid $safePkg RUNNING_LOW >/dev/null 2>&1 || true; " +
                        "echo all > /proc/$pid/reclaim 2>/dev/null || true",
                    timeoutMs = 2000L
                )
            }
        }
        return false
    }

    fun ensureResumed(pid: Int) {
        if (pid <= 0) return
        appliedNiceForPid.remove(pid)
        appliedCpuCapForPid.remove(pid)
        appliedMemCgForPid.remove(pid)
        lastReclaimEpochForPid.remove(pid)
        hardOomStrikeCount.remove(pid)
        DaemonClient.setPidCpuCap(pid, 100)
        RootShell.exec("kill -CONT $pid 2>/dev/null || true", timeoutMs = 2000L)
    }

    private fun readMemInfo(): Triple<Float, Float, Int> {
        val text = runCatching { File("/proc/meminfo").readText() }.getOrNull()
            ?: RootShell.exec("cat /proc/meminfo", timeoutMs = 2500L).output
        var totalKb = 0L
        var availKb = 0L
        var freeKb = 0L
        for (line in text.lineSequence()) {
            when {
                line.startsWith("MemTotal:") -> totalKb = extractKb(line)
                line.startsWith("MemAvailable:") -> availKb = extractKb(line)
                line.startsWith("MemFree:") -> freeKb = extractKb(line)
            }
        }
        if (totalKb <= 0L) return Triple(0f, 0f, 0)
        val effectiveAvail = if (availKb > 0L) availKb else freeKb
        val usedKb = (totalKb - effectiveAvail).coerceAtLeast(0L)
        val usedGb = usedKb / (1024f * 1024f)
        val totalGb = totalKb / (1024f * 1024f)
        val pct = ((usedKb * 100.0) / totalKb.toDouble()).toInt().coerceIn(0, 100)
        return Triple(usedGb, totalGb, pct)
    }

    private fun extractKb(line: String): Long {
        val parts = line.trim().split(Regex("\\s+"))
        return parts.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    private fun readTotalCpuPercent(): Int {
        val sample = readCpuSample() ?: return 0
        val prev = prevSysCpu
        prevSysCpu = sample
        if (prev == null) return 0
        val totalDelta = (sample.total - prev.total).coerceAtLeast(1L)
        val idleDelta = (sample.idle - prev.idle).coerceAtLeast(0L)
        val busy = (totalDelta - idleDelta).coerceAtLeast(0L)
        return ((busy * 100.0) / totalDelta.toDouble()).toInt().coerceIn(0, 100)
    }

    private fun readCpuSample(): CpuSample? {
        val firstLine = runCatching {
            File("/proc/stat").bufferedReader().use { it.readLine() }
        }.getOrNull() ?: RootShell.exec("head -n 1 /proc/stat", timeoutMs = 2000L).output.lineSequence().firstOrNull()
            ?: return null

        if (!firstLine.startsWith("cpu ")) return null
        val nums = firstLine.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        val total = nums.sum()
        val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
        return CpuSample(total, idle)
    }

    private fun readSysTotalTicks(): Long? = readCpuSample()?.total

    private fun readProcTicks(pid: Int): Long? {
        val raw = runCatching { File("/proc/$pid/stat").readText() }.getOrNull()
            ?: RootShell.exec("cat /proc/$pid/stat 2>/dev/null || true", timeoutMs = 2000L).output
        if (raw.isBlank()) return null
        val rparen = raw.lastIndexOf(')')
        if (rparen < 0 || rparen + 2 >= raw.length) return null
        val fields = raw.substring(rparen + 2).trim().split(Regex("\\s+"))
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        return utime + stime
    }
}
