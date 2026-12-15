package com.kenshi.multimanager.root

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.kenshi.multimanager.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors

object DaemonClient {

    data class ProcScanEntry(
        val pid: Int,
        val cpuPercent: Int,
        val ramMb: Int
    )

    data class ProcScanSnapshot(
        val telemetry: TelemetrySnapshot,
        val byPkg: Map<String, ProcScanEntry>
    )

    private val DISPLAY_PORT = BuildConfig.DAEMON_PORT
    private val KERNEL_PORT = BuildConfig.DAEMON_PORT + 10
    private val DISPLAY_NAME = BuildConfig.DAEMON_NAME
    private val KERNEL_NAME = "${BuildConfig.DAEMON_NAME}_root"
    private val token: String = UUID.randomUUID().toString().replace("-", "")
    private val startLock = Any()
    private val boostExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var lastStartAttemptMs = 0L

    @Volatile
    var latestParkedFpsBySlot: Map<String, Int> = emptyMap()
        private set

    fun ensureRunning(context: Context, forceRestart: Boolean = false): Boolean {
        if (!forceRestart && ping()) {
            if (!DisplaySurfaceBridge.isConnected()) {
                getText("/push_binder", port = DISPLAY_PORT)
            }
            return true
        }
        synchronized(startLock) {
            if (!forceRestart && ping()) {
                if (!DisplaySurfaceBridge.isConnected()) {
                    getText("/push_binder", port = DISPLAY_PORT)
                }
                return true
            }
            if (forceRestart || !pingDisplay() || !pingKernel()) {
                shutdownDaemon()
                lastStartAttemptMs = 0L
            }
            val now = System.currentTimeMillis()
            if (now - lastStartAttemptMs < 2500L) return false
            lastStartAttemptMs = now

            if (!RootShell.isRootAvailable(forceRefresh = forceRestart)) return false
            val apkPath = runCatching {
                context.packageManager.getApplicationInfo(context.packageName, 0).sourceDir
            }.getOrNull() ?: return false

            val appPkg = context.packageName
            val displayCmd = "CLASSPATH='$apkPath' app_process /system/bin --nice-name=$DISPLAY_NAME " +
                "com.kenshi.multimanager.root.RootDisplayDaemon $DISPLAY_PORT $token display $appPkg >/dev/null 2>&1 &"
            val kernelCmd = "CLASSPATH='$apkPath' app_process /system/bin --nice-name=$KERNEL_NAME " +
                "com.kenshi.multimanager.root.RootDisplayDaemon $KERNEL_PORT $token kernel $appPkg >/dev/null 2>&1 &"

            RootShell.exec("$displayCmd\n$kernelCmd", timeoutMs = 4500L)
            for (i in 0 until 16) {
                Thread.sleep(180L)
                if (pingDisplay() && pingKernel()) {
                    if (!DisplaySurfaceBridge.isConnected()) {
                        getText("/push_binder", port = DISPLAY_PORT)
                    }
                    return true
                }
            }
            return pingDisplay()
        }
    }

    fun pingDisplay(): Boolean {
        val needBinder = if (!DisplaySurfaceBridge.isConnected()) "&needBinder=1" else ""
        val resp = getText("/ping?$needBinder".trimEnd('?'), port = DISPLAY_PORT) ?: return false
        return runCatching {
            val obj = JSONObject(resp)
            val fpsObj = obj.optJSONObject("fpsBySlot")
            if (fpsObj != null) {
                val map = HashMap<String, Int>()
                val keys = fpsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = fpsObj.optInt(k, 0)
                }
                latestParkedFpsBySlot = map
            }
            obj.optBoolean("ok", false)
        }.getOrDefault(false)
    }

    fun pingKernel(): Boolean {
        val resp = getText("/ping", port = KERNEL_PORT) ?: return false
        return runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun ping(): Boolean = pingDisplay() && pingKernel()

    fun pingDetailed(): JSONObject? {
        val resp = getText("/ping", port = DISPLAY_PORT) ?: return null
        return runCatching { JSONObject(resp) }.getOrNull()
    }

    fun testVirtualDisplayCapability(context: Context): Pair<Boolean, String> {
        if (!ensureRunning(context)) {
            return false to "Daemon offline (Root permission required)"
        }
        val resp = getText("/test_vd", port = DISPLAY_PORT) ?: return false to "Daemon timeout"
        return runCatching {
            val obj = JSONObject(resp)
            val ok = obj.optBoolean("ok", false)
            val detail = if (ok) {
                "Ready · root (Display #${obj.optInt("displayId")})"
            } else {
                obj.optString("error", "VirtualDisplay unavailable")
            }
            ok to detail
        }.getOrDefault(false to "Invalid daemon response")
    }

    fun ensureVirtualDisplay(context: Context, instanceId: String, width: Int, height: Int, dpi: Int): Int {
        if (!ensureRunning(context)) return -1
        val resp = getText(
            "/ensure?id=${enc(instanceId)}&w=$width&h=$height&dpi=$dpi",
            port = DISPLAY_PORT
        ) ?: return -1
        return runCatching {
            val obj = JSONObject(resp)
            if (obj.optBoolean("ok", false)) obj.optInt("displayId", -1) else -1
        }.getOrDefault(-1)
    }

    fun resizeVirtualDisplay(instanceId: String, width: Int, height: Int, dpi: Int): Boolean {
        val resp = getText("/resize?id=${enc(instanceId)}&w=$width&h=$height&dpi=$dpi", port = DISPLAY_PORT)
            ?: return false
        return runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun launchPackageOnDisplay(
        context: Context,
        packageName: String,
        primaryUri: String,
        fallbackHttpsUri: String?,
        displayId: Int,
        userId: Int = 0,
        warm: Boolean = false
    ): Boolean {
        if (!ensureRunning(context)) return false
        val path = "/launch?pkg=${enc(packageName)}&uri=${enc(primaryUri)}&fallbackUri=${enc(fallbackHttpsUri.orEmpty())}" +
            "&displayId=$displayId&userId=$userId&warm=${if (warm) "1" else "0"}"
        val resp = getText(path, readTimeoutMs = 3500, port = DISPLAY_PORT) ?: return false
        return runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun releaseVirtualDisplay(instanceId: String) {
        getText("/release?id=${enc(instanceId)}", port = DISPLAY_PORT)
    }

    fun scanProcesses(packages: List<String>): ProcScanSnapshot? {
        val pkgCsv = packages.distinct().filter { it.isNotBlank() }.joinToString(",")
        val q = "/proc_scan?pkgs=${enc(pkgCsv)}"
        val resp = getText(q, readTimeoutMs = 1500, port = KERNEL_PORT)
            ?: getText(q, readTimeoutMs = 1500, port = DISPLAY_PORT)
            ?: return null
        return runCatching {
            val obj = JSONObject(resp)
            if (!obj.optBoolean("ok", false)) return null
            val tel = TelemetrySnapshot(
                ramUsedGb = obj.optDouble("ramUsedGb", 0.0).toFloat(),
                ramTotalGb = obj.optDouble("ramTotalGb", 0.0).toFloat(),
                ramPercent = obj.optInt("ramPct", 0),
                totalCpuPercent = obj.optInt("cpuPct", 0)
            )
            val procsObj = obj.optJSONObject("procs") ?: JSONObject()
            val map = HashMap<String, ProcScanEntry>()
            val keys = procsObj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val pObj = procsObj.optJSONObject(pkg) ?: continue
                map[pkg] = ProcScanEntry(
                    pid = pObj.optInt("pid", -1),
                    cpuPercent = pObj.optInt("cpu", 0),
                    ramMb = pObj.optInt("ram", 0)
                )
            }
            ProcScanSnapshot(tel, map)
        }.getOrNull()
    }

    fun fetchFrame(instanceId: String, thumbnail: Boolean = false): Bitmap? {
        val q = if (thumbnail) "&thumb=1" else ""
        val bytes = getBytes("/frame?id=${enc(instanceId)}$q", port = DISPLAY_PORT) ?: return null
        return runCatching {
            if (thumbnail) {
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } else {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.getOrNull()
    }

    fun injectTouch(displayId: Int, action: String, x: Float, y: Float, downTime: Long): Boolean {
        val resp = getText(
            "/touch?displayId=$displayId&action=${enc(action)}&x=$x&y=$y&downTime=$downTime",
            port = DISPLAY_PORT
        ) ?: return false
        return runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun injectTap(displayId: Int, x: Int, y: Int): Boolean =
        injectTouch(displayId, "tap", x.toFloat(), y.toFloat(), 0L)

    fun setPidCpuCap(pid: Int, capPercent: Int) {
        if (pid <= 0) return
        val q = "/throttle?pid=$pid&cap=$capPercent"
        if (getText(q, port = KERNEL_PORT) == null) {
            getText(q, port = DISPLAY_PORT)
        }
    }

    fun instantFocusBoost(focusPid: Int) {
        if (focusPid <= 0) return
        boostExecutor.execute {
            runCatching { getText("/boost?focusPid=$focusPid", readTimeoutMs = 600, port = KERNEL_PORT) }
        }
    }

    fun shutdownDaemon() {
        runCatching { getText("/shutdown", readTimeoutMs = 450, port = KERNEL_PORT) }
        runCatching { getText("/shutdown", readTimeoutMs = 450, port = DISPLAY_PORT) }
        DisplaySurfaceBridge.setDaemonBinder(null)
        RootShell.exec(
            "pkill -9 -f $KERNEL_NAME >/dev/null 2>&1 || true; pkill -9 -f $DISPLAY_NAME >/dev/null 2>&1 || true",
            timeoutMs = 2000L
        )
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun getText(pathAndQuery: String, readTimeoutMs: Int = 1400, port: Int = DISPLAY_PORT): String? {
        val bytes = getBytes(pathAndQuery, readTimeoutMs, port) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun getBytes(pathAndQuery: String, readTimeoutMs: Int = 1400, port: Int = DISPLAY_PORT): ByteArray? {
        val sep = if (pathAndQuery.contains('?')) '&' else '?'
        val url = URL("http://127.0.0.1:$port$pathAndQuery${sep}token=$token")
        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 600
                readTimeout = readTimeoutMs
                requestMethod = "GET"
            }
            if (conn.responseCode != 200) return null
            conn.inputStream.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
