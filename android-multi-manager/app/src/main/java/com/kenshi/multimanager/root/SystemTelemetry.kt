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
        // deltaSys from /proc/stat already sums across all cores, so do not multiply by core count
        val rawPct = (deltaProc * 100.0) / deltaSys.toDouble()
        val rounded = rawPct.toInt().coerceIn(0, 100)
        return if (deltaProc > 0L && rounded == 0) 1 else rounded
    }

    fun applyPerformanceControls(
        pid: Int,
        profile: PerformanceProfile,
        cpuCapPercent: Int
    ) {
        if (pid <= 0) return
        val effectiveCap = if (profile == PerformanceProfile.OFF) 100 else cpuCapPercent.coerceIn(10, 100)

        if (appliedNiceForPid[pid] != profile.niceLevel) {
            appliedNiceForPid[pid] = profile.niceLevel
            RootShell.exec("renice -n ${profile.niceLevel} -p $pid >/dev/null 2>&1 || true", timeoutMs = 2000L)
            RootShell.exec("echo -300 > /proc/$pid/oom_score_adj 2>/dev/null || true", timeoutMs = 2000L)
        }

        // Delegate real 80ms high-frequency SIGSTOP/SIGCONT duty-cycle throttling to UID-1000 daemon
        DaemonClient.setPidCpuCap(pid, effectiveCap)
    }

    fun ensureResumed(pid: Int) {
        if (pid <= 0) return
        appliedNiceForPid.remove(pid)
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
