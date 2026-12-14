package com.kenshi.multimanager.root

import android.content.Context
import android.os.Build
import com.kenshi.multimanager.util.RobloxLinkParser
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ShellResult(
    val exitCode: Int,
    val output: String
)

object RootShell {

    private val lock = Any()
    private val seq = AtomicInteger(0)
    private val readExecutor = Executors.newCachedThreadPool()

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    @Volatile
    private var cachedRootAvailable: Boolean? = null

    fun isRootAvailable(forceRefresh: Boolean = false): Boolean {
        if (!forceRefresh) {
            cachedRootAvailable?.let { return it }
        }
        val res = exec("id", timeoutMs = 4000L)
        val ok = res.exitCode == 0 && res.output.contains("uid=0")
        cachedRootAvailable = ok
        return ok
    }

    fun exec(command: String, timeoutMs: Long = 8000L): ShellResult {
        synchronized(lock) {
            return try {
                ensureSessionLocked()
                val w = writer ?: return ShellResult(-1, "Root shell writer unavailable")
                val r = reader ?: return ShellResult(-1, "Root shell reader unavailable")
                val id = seq.incrementAndGet()
                val markerPrefix = "___KENSHI_DONE_${id}_"

                w.write(command)
                w.newLine()
                w.write("echo ${markerPrefix}$?___")
                w.newLine()
                w.flush()

                val future = readExecutor.submit(Callable {
                    val sb = StringBuilder()
                    while (true) {
                        val line = r.readLine() ?: break
                        val idx = line.indexOf(markerPrefix)
                        if (idx >= 0) {
                            if (idx > 0) {
                                sb.append(line.substring(0, idx))
                            }
                            val tail = line.substring(idx + markerPrefix.length)
                            val endIdx = tail.indexOf("___")
                            val codeStr = if (endIdx >= 0) tail.substring(0, endIdx) else tail
                            val code = codeStr.trim().toIntOrNull() ?: 0
                            return@Callable ShellResult(code, sb.toString().trimEnd())
                        }
                        sb.append(line).append('\n')
                    }
                    ShellResult(-1, sb.toString().trimEnd())
                })

                try {
                    future.get(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    future.cancel(true)
                    destroySessionLocked()
                    ShellResult(-1, "Command timed out after ${timeoutMs}ms")
                }
            } catch (e: Exception) {
                destroySessionLocked()
                ShellResult(-1, e.message ?: "Root exec error")
            }
        }
    }

    fun execOneshot(command: String, timeoutMs: Long = 6000L): ShellResult {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val readerFuture = readExecutor.submit(Callable {
                proc.inputStream.bufferedReader().use { it.readText() }
            })
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                ShellResult(-1, "Timeout")
            } else {
                out.append(runCatching { readerFuture.get(1000L, TimeUnit.MILLISECONDS) }.getOrDefault(""))
                ShellResult(proc.exitValue(), out.toString().trimEnd())
            }
        } catch (e: Exception) {
            ShellResult(-1, e.message ?: "su error")
        }
    }

    fun applyMultiInstanceSystemTweaks() {
        exec(
            """
            settings put global enable_freeform_support 1
            settings put global force_resizable_activities 1
            settings put global stay_on_while_plugged_in 7
            """.trimIndent()
        )
    }

    fun whitelistDoze(packageName: String) {
        val safePkg = sanitizeShellArg(packageName)
        exec("dumpsys deviceidle whitelist +$safePkg >/dev/null 2>&1 || true")
    }

    fun getPid(packageName: String): Int {
        val safePkg = sanitizeShellArg(packageName)
        val res = exec("pidof $safePkg 2>/dev/null || true", timeoutMs = 3000L)
        if (res.exitCode == 0 && res.output.isNotBlank()) {
            val pids = res.output.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
            if (pids.isNotEmpty()) return pids.last()
        }
        // Fallback for older toolbox/toybox without pidof
        val psRes = exec("ps -A -o PID,NAME 2>/dev/null || ps", timeoutMs = 4000L)
        if (psRes.exitCode == 0) {
            for (line in psRes.output.lineSequence()) {
                val cols = line.trim().split(Regex("\\s+"))
                if (cols.size >= 2 && cols.last() == packageName) {
                    cols.firstOrNull { it.toIntOrNull() != null }?.toIntOrNull()?.let { return it }
                    if (cols.size >= 2) {
                        cols[1].toIntOrNull()?.let { return it }
                    }
                }
            }
        }
        return -1
    }

    fun forceStop(packageName: String) {
        val safePkg = sanitizeShellArg(packageName)
        exec("am force-stop $safePkg")
    }

    fun launchOnDisplay(
        context: Context,
        packageName: String,
        targetInput: String,
        displayId: Int
    ): Boolean {
        val safePkg = sanitizeShellArg(packageName)
        val parsed = RobloxLinkParser.parse(targetInput)
        val displayFlag = if (displayId > 0) "--display $displayId " else ""

        // Pure Home launch when no Place ID or Private Server link is configured
        if (targetInput.isBlank()) {
            val resComp = exec("cmd package resolve-activity --brief $safePkg | tail -n 1")
            val component = resComp.output.lineSequence().lastOrNull()?.trim().orEmpty()
            if (component.contains("/") && !component.contains("No activity", ignoreCase = true)) {
                val startRes = exec("am start --user 0 $displayFlag-f 0x10000000 -n '${sanitizeSingleQuote(component)}'")
                if (isAmStartOk(startRes)) return true
                if (displayId > 0) {
                    val fallbackMain = exec("am start --user 0 -f 0x10000000 -n '${sanitizeSingleQuote(component)}'")
                    if (isAmStartOk(fallbackMain)) return true
                }
            }
            val monkeyRes = exec("monkey -p $safePkg -c android.intent.category.LAUNCHER 1")
            return monkeyRes.exitCode == 0
        }

        // Targeted Deep-Link / Private Server launch strictly to this clone package
        val primary = sanitizeSingleQuote(parsed.primaryUri)
        val attempts = mutableListOf<String>()
        attempts.add("am start --user 0 $displayFlag-f 0x10000000 -a android.intent.action.VIEW -d '$primary' -p $safePkg")
        attempts.add("am start --user 0 $displayFlag-f 0x10000000 -a android.intent.action.VIEW -d '$primary' -n '$safePkg/com.roblox.client.ActivityProtocolLaunch'")

        parsed.fallbackHttpsUri?.let { httpsFallback ->
            val safeHttps = sanitizeSingleQuote(httpsFallback)
            attempts.add("am start --user 0 $displayFlag-f 0x10000000 -a android.intent.action.VIEW -d '$safeHttps' -p $safePkg")
            attempts.add("am start --user 0 $displayFlag-f 0x10000000 -a android.intent.action.VIEW -d '$safeHttps' -n '$safePkg/com.roblox.client.ActivityProtocolLaunch'")
        }

        for (cmd in attempts) {
            val r = exec(cmd, timeoutMs = 8000L)
            if (isAmStartOk(r)) return true
        }

        // Retry without --display if the device's `am` binary does not support --display
        if (displayId > 0) {
            val noDisplayPrimary = exec("am start --user 0 -f 0x10000000 -a android.intent.action.VIEW -d '$primary' -p $safePkg")
            if (isAmStartOk(noDisplayPrimary)) return true
        }

        // Final fallback: launch the clone app directly so it stays alive
        val launcherRes = exec("monkey -p $safePkg -c android.intent.category.LAUNCHER 1")
        return launcherRes.exitCode == 0
    }

    fun sendAntiAfkInput(displayId: Int, x: Int, y: Int, withSwipeJitter: Boolean) {
        val safeX = x.coerceAtLeast(1)
        val safeY = y.coerceAtLeast(1)
        if (displayId > 0) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val tapRes = exec("input -d $displayId tap $safeX $safeY", timeoutMs = 4000L)
                if (tapRes.exitCode == 0 && !tapRes.output.contains("Error", ignoreCase = true)) {
                    if (withSwipeJitter) {
                        exec("input -d $displayId swipe $safeX $safeY ${safeX + 24} $safeY 120", timeoutMs = 4000L)
                    }
                    return
                }
            }
            // Android 8 fallback or if `input -d` rejected: inject directly via RootDisplayDaemon
            DaemonClient.injectTap(displayId, safeX, safeY)
            return
        }

        exec("input tap $safeX $safeY", timeoutMs = 4000L)
        if (withSwipeJitter) {
            exec("input swipe $safeX $safeY ${safeX + 24} $safeY 120", timeoutMs = 4000L)
        }
    }

    private fun isAmStartOk(res: ShellResult): Boolean {
        if (res.exitCode != 0) return false
        val low = res.output.lowercase()
        return !low.contains("error:") &&
            !low.contains("unable to resolve intent") &&
            !low.contains("exception") &&
            !low.contains("unknown option")
    }

    private fun sanitizeShellArg(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._:/-]"), "")

    private fun sanitizeSingleQuote(value: String): String =
        value.replace("'", "'\"'\"'")

    private fun ensureSessionLocked() {
        val p = process
        if (p != null && isProcessAlive(p)) return
        destroySessionLocked()
        val newProc = ProcessBuilder("su")
            .redirectErrorStream(true)
            .start()
        process = newProc
        writer = BufferedWriter(OutputStreamWriter(newProc.outputStream))
        reader = BufferedReader(InputStreamReader(newProc.inputStream))
    }

    private fun isProcessAlive(p: Process): Boolean {
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun destroySessionLocked() {
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching { process?.destroyForcibly() }
        writer = null
        reader = null
        process = null
    }
}
