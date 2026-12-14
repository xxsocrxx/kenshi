package com.kenshi.multimanager.root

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
    private val processorCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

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
        val pct = ((deltaProc * 100.0 * processorCount) / deltaSys.toDouble()).toInt()
        return pct.coerceIn(0, 100)
    }

    fun applyPerformanceControls(pid: Int, niceLevel: Int, cpuCapPercent: Int, measuredCpuPct: Int) {
        if (pid <= 0) return
        RootShell.exec("renice -n $niceLevel -p $pid >/dev/null 2>&1 || true", timeoutMs = 2000L)
        RootShell.exec("echo -300 > /proc/$pid/oom_score_adj 2>/dev/null || true", timeoutMs = 2000L)

        // Gentle duty-cycle throttle only when measured CPU significantly exceeds the configured cap
        if (cpuCapPercent < 90 && measuredCpuPct > cpuCapPercent + 8) {
            val overRatio = ((measuredCpuPct - cpuCapPercent).toFloat() / 100f).coerceIn(0.05f, 0.45f)
            val pauseUs = (overRatio * 180_000f).toInt().coerceIn(15_000, 85_000)
            RootShell.exec(
                "kill -STOP $pid 2>/dev/null; usleep $pauseUs 2>/dev/null || sleep 0.04; kill -CONT $pid 2>/dev/null || true",
                timeoutMs = 2500L
            )
        }
    }

    fun ensureResumed(pid: Int) {
        if (pid <= 0) return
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
        // utime is field index 11 (14th total), stime is index 12 (15th total) after comm
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        return utime + stime
    }
}
