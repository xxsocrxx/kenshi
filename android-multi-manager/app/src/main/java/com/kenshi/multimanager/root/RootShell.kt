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
        if (!forceRefresh && cachedRootAvailable == true) {
            return true
        }
        if (forceRefresh) {
            resetSession()
        }
        val res = execOneshot("id", timeoutMs = 3000L)
        val ok = res.exitCode == 0 && res.output.contains("uid=0")
        cachedRootAvailable = if (ok) true else null
        return ok
    }

    fun resetSession() {
        synchronized(lock) {
            cachedRootAvailable = null
            destroySessionLocked()
        }
    }

    fun shutdown() {
        resetSession()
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

    fun execOneshot(command: String, timeoutMs: Long = 5000L): ShellResult {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val readerFuture = readExecutor.submit(Callable {
                proc.inputStream.bufferedReader().use { it.readText() }
            })
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                ShellResult(-1, "Timeout")
            } else {
                val out = runCatching { readerFuture.get(1000L, TimeUnit.MILLISECONDS) }.getOrDefault("")
                ShellResult(proc.exitValue(), out.trimEnd())
            }
        } catch (e: Exception) {
            ShellResult(-1, e.message ?: "su error")
        }
    }

    fun applyMultiInstanceSystemTweaks() {
        exec(
            """
            settings put global enable_freeform_support 0
            settings put global force_resizable_activities 1
            settings put global stay_on_while_plugged_in 7
            """.trimIndent(),
            timeoutMs = 5000L
        )
    }

    fun whitelistDoze(packageName: String) {
        val safePkg = sanitizeShellArg(packageName)
        exec("dumpsys deviceidle whitelist +$safePkg >/dev/null 2>&1 || true", timeoutMs = 3000L)
    }

    fun getMainPid(packageName: String): Int {
        val safePkg = sanitizeShellArg(packageName)
        if (safePkg.isBlank()) return -1
        val pidofRes = exec("pidof $safePkg 2>/dev/null || true", timeoutMs = 2000L)
        val pids = pidofRes.output.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        if (pids.isNotEmpty()) return pids.minOrNull() ?: -1

        val cmd = """
            for p in /proc/[0-9]*; do
              c=${'$'}(tr '\0' '\n' < "${'$'}p/cmdline" 2>/dev/null | head -n 1)
              if [ "${'$'}c" = "$safePkg" ]; then
                echo "${'$'}{p#/proc/}"
                exit 0
              fi
            done
        """.trimIndent()
        val res = exec(cmd, timeoutMs = 2500L)
        return res.output.lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: -1
    }

    fun getAllPids(packageName: String): List<Int> {
        val safePkg = sanitizeShellArg(packageName)
        if (safePkg.isBlank()) return emptyList()
        val cmd = """
            for p in /proc/[0-9]*; do
              c=${'$'}(tr '\0' '\n' < "${'$'}p/cmdline" 2>/dev/null | head -n 1)
              case "${'$'}c" in
                "$safePkg"|"$safePkg":*) echo "${'$'}{p#/proc/}" ;;
              esac
            done
        """.trimIndent()
        val res = exec(cmd, timeoutMs = 3000L)
        return res.output.lineSequence().mapNotNull { it.trim().toIntOrNull() }.toList()
    }

    fun getPid(packageName: String): Int = getMainPid(packageName)

    fun detectRobloxUsername(packageName: String): String? {
        val safePkg = sanitizeShellArg(packageName)
        if (safePkg.isBlank()) return null
        val cmd = """
            for f in "/data/data/$safePkg/files/appStorage.json" "/data/user/0/$safePkg/files/appStorage.json"; do
              if [ -f "${'$'}f" ]; then
                grep -oE '"Username"\s*:\s*"[^"]+"' "${'$'}f" | head -n 1
                exit 0
              fi
            done
            for d in "/data/data/$safePkg/shared_prefs" "/data/user/0/$safePkg/shared_prefs"; do
              if [ -d "${'$'}d" ]; then
                grep -rhE 'Username|username' "${'$'}d" 2>/dev/null | head -n 3
                exit 0
              fi
            done
        """.trimIndent()
        val res = exec(cmd, timeoutMs = 3000L)
        if (res.exitCode != 0 || res.output.isBlank()) return null
        val jsonMatch = Regex(""""Username"\s*:\s*"([A-Za-z0-9_]{2,24})"""").find(res.output)
        if (jsonMatch != null) return jsonMatch.groupValues[1]
        val xmlMatch = Regex(""">([A-Za-z0-9_]{3,20})<""").find(res.output)
        return xmlMatch?.groupValues?.getOrNull(1)
    }

    /**
     * Inspects ActivityManager for the active orientation of a package:
     * Returns 1 = Portrait, 2 = Landscape, 0 = Unknown.
     */
    fun detectPackageOrientation(packageName: String): Int {
        val safePkg = sanitizeShellArg(packageName)
        if (safePkg.isBlank()) return 0
        val res = exec(
            "dumpsys activity activities 2>/dev/null | grep -E 'ActivityRecord\\{.*$safePkg|mOrientation=' | grep -A 3 '$safePkg' | head -n 8",
            timeoutMs = 2500L
        )
        val out = res.output
        if (out.isBlank()) return 0

        // Check if Roblox is currently in Login/Home activity (portrait) vs GameEngine (landscape)
        if (out.contains("ActivityNativeMain") || out.contains("RobloxActivity") || out.contains("GameActivity")) {
            val oriMatch = Regex("""mOrientation=(-?\d+)""").find(out)
            val ori = oriMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            return when (ori) {
                1, 7, 9, 12 -> 1 // SCREEN_ORIENTATION_PORTRAIT / SENSOR_PORTRAIT
                0, 6, 8, 11 -> 2 // SCREEN_ORIENTATION_LANDSCAPE / SENSOR_LANDSCAPE
                else -> 0
            }
        }
        val oriMatch = Regex("""mOrientation=(-?\d+)""").find(out)
        val ori = oriMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        return when (ori) {
            1, 7, 9, 12 -> 1
            0, 6, 8, 11 -> 2
            else -> 0
        }
    }

    fun forceStop(packageName: String) {
        val safePkg = sanitizeShellArg(packageName)
        exec("am force-stop $safePkg", timeoutMs = 4000L)
    }

    fun launchOnDisplay(
        context: Context,
        packageName: String,
        targetInput: String,
        displayId: Int
    ): Boolean {
        val safePkg = sanitizeShellArg(packageName)
        val parsed = RobloxLinkParser.parse(targetInput)

        if (displayId > 0) {
            val existing = getMainPid(packageName)
            if (existing > 0) {
                forceStop(packageName)
                Thread.sleep(250L)
            }
            if (DaemonClient.launchPackageOnDisplay(
                    context = context,
                    packageName = packageName,
                    primaryUri = if (targetInput.isBlank()) "" else parsed.primaryUri,
                    fallbackHttpsUri = parsed.fallbackHttpsUri,
                    displayId = displayId
                )
            ) {
                return true
            }
        }

        val displayFlag = if (displayId > 0) "--display $displayId " else ""
        val windowFlags = if (displayId > 0) "--windowingMode 1 " else ""

        if (targetInput.isBlank()) {
            val resComp = exec("cmd package resolve-activity --brief $safePkg | tail -n 1")
            val component = resComp.output.lineSequence().lastOrNull()?.trim().orEmpty()
            if (component.contains("/") && !component.contains("No activity", ignoreCase = true)) {
                val withWindowMode = exec("am start --user 0 $displayFlag$windowFlags-f 0x10008000 -n '${sanitizeSingleQuote(component)}'")
                if (isAmStartOk(withWindowMode)) return true
                val withoutWindowMode = exec("am start --user 0 $displayFlag-f 0x10008000 -n '${sanitizeSingleQuote(component)}'")
                if (isAmStartOk(withoutWindowMode)) return true
            }
            val monkeyRes = exec("monkey -p $safePkg -c android.intent.category.LAUNCHER 1")
            return monkeyRes.exitCode == 0
        }

        val primary = sanitizeSingleQuote(parsed.primaryUri)
        val attempts = mutableListOf<String>()
        if (windowFlags.isNotBlank()) {
            attempts.add("am start --user 0 $displayFlag$windowFlags-f 0x10008000 -a android.intent.action.VIEW -d '$primary' -p $safePkg")
            attempts.add("am start --user 0 $displayFlag$windowFlags-f 0x10008000 -a android.intent.action.VIEW -d '$primary' -n '$safePkg/com.roblox.client.ActivityProtocolLaunch'")
        }
        attempts.add("am start --user 0 $displayFlag-f 0x10008000 -a android.intent.action.VIEW -d '$primary' -p $safePkg")
        attempts.add("am start --user 0 $displayFlag-f 0x10008000 -a android.intent.action.VIEW -d '$primary' -n '$safePkg/com.roblox.client.ActivityProtocolLaunch'")

        parsed.fallbackHttpsUri?.let { httpsFallback ->
            val safeHttps = sanitizeSingleQuote(httpsFallback)
            attempts.add("am start --user 0 $displayFlag-f 0x10008000 -a android.intent.action.VIEW -d '$safeHttps' -p $safePkg")
            attempts.add("am start --user 0 $displayFlag-f 0x10008000 -a android.intent.action.VIEW -d '$safeHttps' -n '$safePkg/com.roblox.client.ActivityProtocolLaunch'")
        }

        for (cmd in attempts) {
            val r = exec(cmd, timeoutMs = 8000L)
            if (isAmStartOk(r)) return true
        }

        if (displayId > 0) {
            val noDisplayPrimary = exec("am start --user 0 -f 0x10008000 -a android.intent.action.VIEW -d '$primary' -p $safePkg")
            if (isAmStartOk(noDisplayPrimary)) return true
        }

        val launcherRes = exec("monkey -p $safePkg -c android.intent.category.LAUNCHER 1")
        return launcherRes.exitCode == 0
    }

    fun sendExactTap(displayId: Int, x: Int, y: Int): Boolean {
        val safeX = x.coerceAtLeast(1)
        val safeY = y.coerceAtLeast(1)
        if (displayId > 0) {
            if (DaemonClient.injectTap(displayId, safeX, safeY)) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val tapRes = exec("input -d $displayId tap $safeX $safeY", timeoutMs = 3500L)
                return tapRes.exitCode == 0 && !tapRes.output.contains("Error", ignoreCase = true)
            }
            return false
        }
        return exec("input tap $safeX $safeY", timeoutMs = 3500L).exitCode == 0
    }

    fun sendAntiAfkInput(displayId: Int, x: Int, y: Int, withSwipeJitter: Boolean): Boolean {
        val safeX = x.coerceAtLeast(1)
        val safeY = y.coerceAtLeast(1)
        if (displayId > 0) {
            var injected = DaemonClient.injectTouch(displayId, "tap", safeX.toFloat(), safeY.toFloat(), 0L)
            if (injected) {
                if (withSwipeJitter) {
                    val now = System.currentTimeMillis()
                    DaemonClient.injectTouch(displayId, "down", safeX.toFloat(), safeY.toFloat(), now)
                    DaemonClient.injectTouch(displayId, "move", (safeX + 26).toFloat(), (safeY - 12).coerceAtLeast(1).toFloat(), now)
                    DaemonClient.injectTouch(displayId, "up", (safeX + 26).toFloat(), (safeY - 12).coerceAtLeast(1).toFloat(), now)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        exec("input -d $displayId keyevent 62 >/dev/null 2>&1 || true", timeoutMs = 2500L)
                    }
                }
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val tapRes = exec("input -d $displayId tap $safeX $safeY", timeoutMs = 4000L)
                if (tapRes.exitCode == 0 && !tapRes.output.contains("Error", ignoreCase = true)) {
                    injected = true
                    if (withSwipeJitter) {
                        exec("input -d $displayId swipe $safeX $safeY ${safeX + 24} $safeY 120", timeoutMs = 4000L)
                        exec("input -d $displayId keyevent 62 >/dev/null 2>&1 || true", timeoutMs = 2500L)
                    }
                }
            }
            return injected
        }

        val tapRes = exec("input tap $safeX $safeY", timeoutMs = 4000L)
        if (withSwipeJitter) {
            exec("input swipe $safeX $safeY ${safeX + 24} $safeY 120", timeoutMs = 4000L)
            exec("input keyevent 62 >/dev/null 2>&1 || true", timeoutMs = 2500L)
        }
        return tapRes.exitCode == 0
    }

    /**
     * System-wide screen orientation helper for Redfinger landscape/portrait lock.
     * mode: 0 = Auto, 1 = Portrait (user_rotation 0), 2 = Landscape (user_rotation 1).
     */
    fun applyScreenOrientationLock(mode: Int): Boolean {
        val cmd = when (mode) {
            2 -> "settings put system accelerometer_rotation 0\nsettings put system user_rotation 1"
            1 -> "settings put system accelerometer_rotation 0\nsettings put system user_rotation 0"
            else -> "settings put system accelerometer_rotation 1"
        }
        return exec(cmd, timeoutMs = 3000L).exitCode == 0
    }

    /**
     * Converts desired Developer Options "Smallest Width" (e.g. 540dp / 560dp / 360dp)
     * into exact `wm density` based on the device's active resolution.
     * targetDp <= 0 resets density back to hardware default.
     */
    fun applySmallestWidthDp(targetDp: Int): Pair<Boolean, String> {
        if (targetDp <= 0) {
            val res = exec("wm density reset", timeoutMs = 3000L)
            return Pair(res.exitCode == 0, "DPI direset ke default ROM")
        }
        val sizeOut = exec("wm size", timeoutMs = 2500L).output
        val overrideMatch = Regex("""Override size:\s*(\d+)x(\d+)""").find(sizeOut)
        val physMatch = Regex("""Physical size:\s*(\d+)x(\d+)""").find(sizeOut)
        val m = overrideMatch ?: physMatch
            ?: return Pair(false, "Gagal membaca resolusi wm size")
        val w = m.groupValues[1].toIntOrNull() ?: 720
        val h = m.groupValues[2].toIntOrNull() ?: 1280
        val minDim = minOf(w, h).coerceAtLeast(240)
        val targetDensity = ((minDim * 160f) / targetDp.coerceIn(320, 960)).toInt().coerceIn(120, 640)
        val res = exec("wm density $targetDensity", timeoutMs = 3000L)
        return Pair(
            res.exitCode == 0,
            if (res.exitCode == 0) "Smallest Width ~${targetDp}dp (density=$targetDensity, ${w}x${h})"
            else "wm density gagal: ${res.output}"
        )
    }

    /**
     * Optional GlobalBasicSettings_13.xml low-graphics patch (only run when user explicitly enables it).
     */
    fun patchLowGraphicsXml(packageName: String) {
        val safePkg = sanitizeShellArg(packageName)
        if (safePkg.isBlank()) return
        val cmd = """
            for base in "/data/data/$safePkg/files" "/data/user/0/$safePkg/files"; do
              for f in "${'$'}base/GlobalBasicSettings_13.xml" "${'$'}base/appData/GlobalBasicSettings_13.xml"; do
                if [ -f "${'$'}f" ]; then
                  sed -i -E 's/(<int name="SavedQualityLevel">)[^<]*(<\/int>)/\11\2/g' "${'$'}f" 2>/dev/null || true
                  sed -i -E 's/(<int name="GraphicsQualityLevel">)[^<]*(<\/int>)/\11\2/g' "${'$'}f" 2>/dev/null || true
                  sed -i -E 's/(<int name="QualityLevel">)[^<]*(<\/int>)/\11\2/g' "${'$'}f" 2>/dev/null || true
                fi
              done
            done
        """.trimIndent()
        exec(cmd, timeoutMs = 3000L)
    }

    /**
     * Injects a .ROBLOSECURITY cookie into the package WebView SQLite cookie database if sqlite3 is available.
     * Supports raw cookie or `user:pass:_|WARNING:...` format.
     */
    fun injectRobloxCookie(packageName: String, rawInput: String): Pair<Boolean, String> {
        val safePkg = sanitizeShellArg(packageName)
        if (safePkg.isBlank()) return Pair(false, "Package tidak valid")
        val trimmed = rawInput.trim()
        val idx = trimmed.indexOf("_|WARNING:")
        val cookie = if (idx >= 0) trimmed.substring(idx).trim() else trimmed
        if (!cookie.startsWith("_|WARNING:") || cookie.length < 40) {
            return Pair(false, "Format cookie harus diawali _|WARNING:-DO-NOT-SHARE-THIS...")
        }
        val sqlSafeCookie = cookie.replace("'", "''")
        val nowSec = System.currentTimeMillis() / 1000L
        // Chrome WebView timestamp uses microseconds since Jan 1, 1601
        val createdUtc = (nowSec + 11644473600L) * 1_000_000L
        val expiresUtc = createdUtc + (365L * 24L * 3600L * 1_000_000L)

        val script = """
            if ! command -v sqlite3 >/dev/null 2>&1; then
              echo "NO_SQLITE3"
              exit 2
            fi
            DB=""
            for p in \
              "/data/data/$safePkg/app_webview/Default/Cookies" \
              "/data/data/$safePkg/app_webview/Cookies" \
              "/data/user/0/$safePkg/app_webview/Default/Cookies" \
              "/data/user/0/$safePkg/app_webview/Cookies"; do
              if [ -f "${'$'}p" ]; then
                DB="${'$'}p"
                break
              fi
            done
            if [ -z "${'$'}DB" ]; then
              echo "NO_DB"
              exit 3
            fi
            cp "${'$'}DB" "${'$'}DB.bak" 2>/dev/null || true
            sqlite3 "${'$'}DB" "DELETE FROM cookies WHERE host_key LIKE '%roblox.com' AND name='.ROBLOSECURITY'; INSERT OR REPLACE INTO cookies (creation_utc, host_key, top_frame_site_key, name, value, encrypted_value, path, expires_utc, is_secure, is_httponly, last_access_utc, has_expires, is_persistent, priority, samesite, source_scheme, source_port, is_same_party, last_update_utc) VALUES ($createdUtc, '.roblox.com', '', '.ROBLOSECURITY', '$sqlSafeCookie', X'', '/', $expiresUtc, 1, 1, $createdUtc, 1, 1, 1, 0, 2, 443, 0, $createdUtc);" 2>&1
        """.trimIndent()
        val res = exec(script, timeoutMs = 5000L)
        return when {
            res.output.contains("NO_SQLITE3") -> Pair(false, "Binary sqlite3 tidak ada di ROM; cookie disalin ke clipboard")
            res.output.contains("NO_DB") -> Pair(false, "Database cookie WebView belum dibuat — buka Roblox sekali dulu")
            res.exitCode == 0 -> {
                forceStop(packageName)
                Pair(true, ".ROBLOSECURITY berhasil di-inject ke $packageName")
            }
            else -> Pair(false, "Inject SQLite gagal: ${res.output}")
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
