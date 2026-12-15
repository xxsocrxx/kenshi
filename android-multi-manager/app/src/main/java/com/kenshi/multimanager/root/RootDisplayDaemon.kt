package com.kenshi.multimanager.root

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.system.Os
import android.system.OsConstants
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Root helper daemon launched via `app_process`.
 * Immediately drops to UID 1000 (system) so ActivityThread.systemMain() ("android")
 * matches UID, unlocking full VirtualDisplay creation & live resize, direct ActivityOptions
 * launching, continuous touch injection, and 80ms SIGSTOP/SIGCONT CPU/FPS limiting.
 */
object RootDisplayDaemon {

    private class DisplaySlot(
        val id: String,
        @Volatile var width: Int,
        @Volatile var height: Int,
        @Volatile var dpi: Int,
        val displayId: Int,
        val virtualDisplay: VirtualDisplay,
        @Volatile var imageReader: ImageReader,
        @Volatile var lastJpeg: ByteArray? = null,
        @Volatile var lastFullAtMs: Long = 0L,
        @Volatile var lastThumbJpeg: ByteArray? = null,
        @Volatile var lastThumbAtMs: Long = 0L
    )

    private val slots = ConcurrentHashMap<String, DisplaySlot>()
    private val throttledPids = ConcurrentHashMap<Int, Int>()
    private val pidCache = ConcurrentHashMap<String, Int>()
    private val prevProcTicks = ConcurrentHashMap<Int, Pair<Long, Long>>()
    private val httpPool = Executors.newFixedThreadPool(4)

    @Volatile
    private var prevSysTotal: Long = 0L

    @Volatile
    private var prevSysIdle: Long = 0L
    private var mainHandler: Handler? = null
    private var systemContext: Context? = null
    private var authToken: String = ""

    @Volatile
    private var lastError: String = ""

    @Volatile
    private var shuttingDown = false

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull() ?: 27183
        authToken = args.getOrNull(1).orEmpty()
        val mode = args.getOrNull(2)?.lowercase() ?: "display"

        if (mode == "kernel") {
            Thread({
                runCpuLimiterLoop()
            }, "KenshiCpuLimiter").apply {
                isDaemon = true
                start()
            }
            runHttpServer(port)
            return
        }

        if (Process.myUid() == 0) {
            runCatching {
                Os.setgid(1000)
                Os.setuid(1000)
            }.onFailure { err ->
                lastError = "setuid(1000) failed: ${err.message}"
            }
        }

        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        mainHandler = Handler(Looper.getMainLooper())
        initSystemContext()

        Thread({
            runHttpServer(port)
        }, "KenshiDaemonHttp").apply {
            isDaemon = false
            start()
        }

        Looper.loop()
    }

    @SuppressLint("PrivateApi")
    private fun initSystemContext() {
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val systemMain = atClass.getMethod("systemMain")
            val at = systemMain.invoke(null)
            val getSystemCtx = atClass.getMethod("getSystemContext")
            systemContext = getSystemCtx.invoke(at) as? Context
        }.onFailure { err ->
            lastError = "systemContext failed: ${err.message}"
        }
    }

    private fun runCpuLimiterLoop() {
        val cycleMs = 120L
        while (!shuttingDown) {
            try {
                if (throttledPids.isEmpty()) {
                    Thread.sleep(200L)
                    continue
                }

                val snapshot = throttledPids.entries.toList()
                var minCap = 100
                for (entry in snapshot) {
                    val pid = entry.key
                    val cap = entry.value
                    if (cap in 10..85) {
                        runCatching { Os.kill(pid, OsConstants.SIGCONT) }
                            .onFailure { throttledPids.remove(pid) }
                        if (cap < minCap) minCap = cap
                    } else {
                        runCatching { Os.kill(pid, OsConstants.SIGCONT) }
                        throttledPids.remove(pid)
                    }
                }

                if (minCap > 85) {
                    Thread.sleep(cycleMs)
                    continue
                }

                val sorted = snapshot.filter { it.value in 10..85 }.sortedBy { it.value }
                var elapsedMs = 0L
                for (entry in sorted) {
                    val targetRunMs = ((cycleMs * entry.value) / 100L).coerceIn(12L, cycleMs - 8L)
                    val waitMs = targetRunMs - elapsedMs
                    if (waitMs > 0L) {
                        Thread.sleep(waitMs)
                        elapsedMs += waitMs
                    }
                    runCatching { Os.kill(entry.key, OsConstants.SIGSTOP) }
                }

                val remainingPause = (cycleMs - elapsedMs).coerceAtLeast(8L)
                Thread.sleep(remainingPause)
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                runCatching { Thread.sleep(120L) }
            }
        }
    }

    private fun runHttpServer(port: Int) {
        val server = ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"))
        while (!shuttingDown) {
            val client = runCatching { server.accept() }.getOrNull() ?: continue
            httpPool.execute {
                handleClient(client)
            }
        }
        runCatching { server.close() }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val fullTarget = parts[1]
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
            }

            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) parseQuery(fullTarget.substring(qIdx + 1)) else emptyMap()

            if (authToken.isNotEmpty() && query["token"] != authToken) {
                writeJson(s.getOutputStream(), 403, JSONObject().put("ok", false).put("error", "forbidden"))
                return
            }

            when (path) {
                "/ping" -> {
                    val displaysObj = JSONObject()
                    for ((k, v) in slots) {
                        displaysObj.put(k, v.displayId)
                    }
                    val resp = JSONObject()
                        .put("ok", true)
                        .put("uid", Process.myUid())
                        .put("hasContext", systemContext != null)
                        .put("displayCount", slots.size)
                        .put("lastError", lastError)
                        .put("displays", displaysObj)
                    writeJson(s.getOutputStream(), 200, resp)
                }

                "/test_vd" -> {
                    val testRes = ensureDisplayOnMainThread("__probe__", 320, 180, 120)
                    releaseDisplay("__probe__")
                    writeJson(s.getOutputStream(), 200, testRes)
                }

                "/ensure" -> {
                    val id = query["id"].orEmpty().ifBlank { "default" }
                    val w = (query["w"]?.toIntOrNull() ?: 640).coerceIn(200, 1440)
                    val h = (query["h"]?.toIntOrNull() ?: 360).coerceIn(200, 1440)
                    val dpi = (query["dpi"]?.toIntOrNull() ?: 140).coerceIn(80, 320)
                    val res = ensureDisplayOnMainThread(id, w, h, dpi)
                    writeJson(s.getOutputStream(), if (res.optBoolean("ok")) 200 else 500, res)
                }

                "/resize" -> {
                    val id = query["id"].orEmpty().ifBlank { "default" }
                    val w = (query["w"]?.toIntOrNull() ?: 640).coerceIn(200, 1440)
                    val h = (query["h"]?.toIntOrNull() ?: 360).coerceIn(200, 1440)
                    val dpi = (query["dpi"]?.toIntOrNull() ?: 140).coerceIn(80, 320)
                    val res = resizeDisplayOnMainThread(id, w, h, dpi)
                    writeJson(s.getOutputStream(), if (res.optBoolean("ok")) 200 else 500, res)
                }

                "/launch" -> {
                    val pkg = query["pkg"].orEmpty()
                    val uri = query["uri"].orEmpty()
                    val fallbackUri = query["fallbackUri"].orEmpty()
                    val displayId = query["displayId"]?.toIntOrNull() ?: 0
                    val userId = query["userId"]?.toIntOrNull() ?: 0
                    val warm = query["warm"] == "1"
                    val res = launchOnVirtualDisplay(pkg, uri, fallbackUri, displayId, userId, warm)
                    writeJson(s.getOutputStream(), if (res.optBoolean("ok")) 200 else 500, res)
                }

                "/release" -> {
                    val id = query["id"].orEmpty()
                    releaseDisplay(id)
                    writeJson(s.getOutputStream(), 200, JSONObject().put("ok", true))
                }

                "/frame" -> {
                    val id = query["id"].orEmpty()
                    val isThumb = query["thumb"] == "1"
                    val slot = slots[id]
                    val jpeg = captureFrameJpeg(id, isThumb)
                    if (jpeg != null && slot != null) {
                        val extraHeaders = mapOf(
                            "X-Width" to slot.width.toString(),
                            "X-Height" to slot.height.toString()
                        )
                        writeBytes(s.getOutputStream(), 200, "image/jpeg", jpeg, extraHeaders)
                    } else {
                        writeJson(s.getOutputStream(), 404, JSONObject().put("ok", false).put("error", "no_frame"))
                    }
                }

                "/proc_scan" -> {
                    val pkgs = query["pkgs"].orEmpty()
                    writeJson(s.getOutputStream(), 200, scanProcessesJson(pkgs))
                }

                "/touch", "/tap" -> {
                    val displayId = query["displayId"]?.toIntOrNull() ?: 0
                    val action = query["action"].orEmpty().ifBlank { "tap" }
                    val x = query["x"]?.toFloatOrNull() ?: 100f
                    val y = query["y"]?.toFloatOrNull() ?: 100f
                    val downTime = query["downTime"]?.toLongOrNull() ?: SystemClock.uptimeMillis()
                    val ok = injectTouchEvent(displayId, action, x, y, downTime)
                    writeJson(s.getOutputStream(), if (ok) 200 else 500, JSONObject().put("ok", ok))
                }

                "/throttle" -> {
                    val pid = query["pid"]?.toIntOrNull() ?: -1
                    val cap = query["cap"]?.toIntOrNull() ?: 100
                    if (pid > 0) {
                        if (cap >= 98) {
                            throttledPids.remove(pid)
                            runCatching { Os.kill(pid, OsConstants.SIGCONT) }
                        } else {
                            throttledPids[pid] = cap.coerceIn(10, 95)
                        }
                    }
                    writeJson(s.getOutputStream(), 200, JSONObject().put("ok", true))
                }

                "/shutdown" -> {
                    shuttingDown = true
                    for (pid in throttledPids.keys) {
                        runCatching { Os.kill(pid, OsConstants.SIGCONT) }
                    }
                    throttledPids.clear()
                    for (id in slots.keys.toList()) {
                        releaseDisplay(id)
                    }
                    writeJson(s.getOutputStream(), 200, JSONObject().put("ok", true))
                    Thread {
                        Thread.sleep(100L)
                        kotlin.system.exitProcess(0)
                    }.start()
                }

                else -> {
                    writeJson(s.getOutputStream(), 404, JSONObject().put("ok", false).put("error", "not_found"))
                }
            }
        }
    }

    private fun ensureDisplayOnMainThread(id: String, w: Int, h: Int, dpi: Int): JSONObject {
        val existing = slots[id]
        if (existing != null) {
            if (existing.width == w && existing.height == h && existing.dpi == dpi) {
                return JSONObject().put("ok", true).put("displayId", existing.displayId)
                    .put("w", existing.width).put("h", existing.height)
            }
            return resizeDisplayOnMainThread(id, w, h, dpi)
        }

        val resultObj = JSONObject()
        val latch = CountDownLatch(1)
        mainHandler?.post {
            try {
                val ctx = systemContext ?: throw IllegalStateException("SystemContext unavailable")
                val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    ?: throw IllegalStateException("DisplayManager unavailable")

                val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                val vd = createVirtualDisplayProgressive(dm, "kenshi_$id", w, h, dpi, reader.surface)
                val displayId = vd.display?.displayId ?: -1
                if (displayId <= 0) {
                    runCatching { vd.release() }
                    runCatching { reader.close() }
                    throw IllegalStateException("VirtualDisplay returned invalid displayId=$displayId")
                }
                val slot = DisplaySlot(id, w, h, dpi, displayId, vd, reader)
                slots[id] = slot
                lastError = ""
                resultObj.put("ok", true)
                resultObj.put("displayId", displayId)
                resultObj.put("w", w)
                resultObj.put("h", h)
            } catch (t: Throwable) {
                val msg = "${t.javaClass.simpleName}: ${t.message}"
                lastError = msg
                resultObj.put("ok", false)
                resultObj.put("error", msg)
            } finally {
                latch.countDown()
            }
        } ?: return JSONObject().put("ok", false).put("error", "MainHandler unavailable")

        latch.await(5, TimeUnit.SECONDS)
        return resultObj
    }

    private fun resizeDisplayOnMainThread(id: String, w: Int, h: Int, dpi: Int): JSONObject {
        val slot = slots[id] ?: return ensureDisplayOnMainThread(id, w, h, dpi)
        if (slot.width == w && slot.height == h && slot.dpi == dpi) {
            return JSONObject().put("ok", true).put("displayId", slot.displayId).put("w", w).put("h", h)
        }

        val resultObj = JSONObject()
        val latch = CountDownLatch(1)
        mainHandler?.post {
            try {
                val oldReader = slot.imageReader
                val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                slot.virtualDisplay.setSurface(newReader.surface)
                slot.virtualDisplay.resize(w, h, dpi)
                slot.imageReader = newReader
                slot.width = w
                slot.height = h
                slot.dpi = dpi
                slot.lastJpeg = null
                slot.lastFullAtMs = 0L
                slot.lastThumbJpeg = null
                slot.lastThumbAtMs = 0L
                runCatching { oldReader.close() }
                resultObj.put("ok", true)
                resultObj.put("displayId", slot.displayId)
                resultObj.put("w", w)
                resultObj.put("h", h)
            } catch (t: Throwable) {
                resultObj.put("ok", false)
                resultObj.put("error", "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                latch.countDown()
            }
        } ?: return JSONObject().put("ok", false).put("error", "MainHandler unavailable")

        latch.await(4, TimeUnit.SECONDS)
        return resultObj
    }

    private fun createVirtualDisplayProgressive(
        dm: DisplayManager,
        name: String,
        w: Int,
        h: Int,
        dpi: Int,
        surface: Surface
    ): VirtualDisplay {
        val flagAttempts = intArrayOf(
            1 or 8 or (1 shl 6) or (1 shl 8) or (1 shl 10),
            1 or 8 or (1 shl 8) or (1 shl 10),
            1 or 8 or (1 shl 6),
            1 or 8,
            1
        )
        var lastErr: Throwable? = null
        for (flags in flagAttempts) {
            try {
                val vd = dm.createVirtualDisplay(name, w, h, dpi, surface, flags, null, mainHandler)
                if (vd != null) return vd
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw lastErr ?: IllegalStateException("Unable to create VirtualDisplay")
    }

    private fun launchOnVirtualDisplay(
        pkg: String,
        uriStr: String,
        fallbackUriStr: String,
        displayId: Int,
        userId: Int,
        warm: Boolean = false
    ): JSONObject {
        val ctx = systemContext ?: return JSONObject().put("ok", false).put("error", "no_system_ctx")
        if (pkg.isBlank()) return JSONObject().put("ok", false).put("error", "empty_pkg")
        if (displayId <= 0) {
            return JSONObject().put("ok", false).put("error", "invalid_display_id")
        }

        val candidates = mutableListOf<Intent>()
        val pm = ctx.packageManager

        if (warm) {
            if (uriStr.isBlank()) {
                return JSONObject().put("ok", false).put("error", "empty_warm_uri")
            }
            candidates.add(
                Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                    component = ComponentName(pkg, "com.roblox.client.ActivityProtocolLaunch")
                }
            )
            candidates.add(
                Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                    setPackage(pkg)
                }
            )
            if (fallbackUriStr.isNotBlank()) {
                candidates.add(
                    Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUriStr)).apply {
                        component = ComponentName(pkg, "com.roblox.client.ActivityProtocolLaunch")
                    }
                )
                candidates.add(
                    Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUriStr)).apply {
                        setPackage(pkg)
                    }
                )
            }
        } else {
            if (uriStr.isNotBlank() && uriStr != "roblox://navigation/home") {
                candidates.add(
                    Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                        component = ComponentName(pkg, "com.roblox.client.ActivityProtocolLaunch")
                    }
                )
                candidates.add(
                    Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                        setPackage(pkg)
                    }
                )
                if (fallbackUriStr.isNotBlank()) {
                    candidates.add(
                        Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUriStr)).apply {
                            component = ComponentName(pkg, "com.roblox.client.ActivityProtocolLaunch")
                        }
                    )
                    candidates.add(
                        Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUriStr)).apply {
                            setPackage(pkg)
                        }
                    )
                }
            } else {
                pm.getLaunchIntentForPackage(pkg)?.let { candidates.add(it) }
                candidates.add(
                    Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        component = ComponentName(pkg, "com.roblox.client.startup.LauncherAliasMain")
                    }
                )
                candidates.add(
                    Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        component = ComponentName(pkg, "com.roblox.client.startup.ActivitySplash")
                    }
                )
            }
        }

        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && displayId > 0) {
            options.setLaunchDisplayId(displayId)
        }
        runCatching {
            val method = ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
            method.invoke(options, 1)
        }
        val optsBundle = options.toBundle()

        val flags = if (warm) {
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
        } else {
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
        }

        var errMsg = "no_intent_launched"
        for (intent in candidates) {
            intent.addFlags(flags)
            try {
                startActivityOnDisplayForUser(ctx, intent, optsBundle, userId)
                return JSONObject().put("ok", true).put("displayId", displayId).put("warm", warm)
            } catch (t: Throwable) {
                errMsg = "${t.javaClass.simpleName}: ${t.message}"
            }
        }
        lastError = "launch failed ($pkg -> display $displayId, user $userId, warm=$warm): $errMsg"
        return JSONObject().put("ok", false).put("error", errMsg)
    }

    @SuppressLint("PrivateApi")
    private fun startActivityOnDisplayForUser(
        ctx: Context,
        intent: Intent,
        optsBundle: Bundle?,
        userId: Int
    ) {
        if (userId <= 0) {
            ctx.startActivity(intent, optsBundle)
            return
        }
        val userHandle = runCatching {
            UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType).invoke(null, userId) as UserHandle
        }.getOrElse {
            UserHandle::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(userId)
        }
        val startAsUser = Context::class.java.getMethod(
            "startActivityAsUser",
            Intent::class.java,
            Bundle::class.java,
            UserHandle::class.java
        )
        startAsUser.invoke(ctx, intent, optsBundle, userHandle)
    }

    private fun releaseDisplay(id: String) {
        val latch = CountDownLatch(1)
        mainHandler?.post {
            releaseDisplayInternal(id)
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun releaseDisplayInternal(id: String) {
        val old = slots.remove(id) ?: return
        runCatching { old.virtualDisplay.release() }
        runCatching { old.imageReader.close() }
    }

    private fun scanProcessesJson(pkgsCsv: String): JSONObject {
        val requested = pkgsCsv.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.contains(':')) it else "0:$it" }
            .distinct()
        var ramUsedGb = 0.0
        var ramTotalGb = 0.0
        var ramPct = 0

        runCatching {
            val memText = File("/proc/meminfo").readText()
            var totalKb = 0L
            var availKb = 0L
            var freeKb = 0L
            for (line in memText.lineSequence()) {
                when {
                    line.startsWith("MemTotal:") -> totalKb = line.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: 0L
                    line.startsWith("MemAvailable:") -> availKb = line.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: 0L
                    line.startsWith("MemFree:") -> freeKb = line.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: 0L
                }
            }
            if (totalKb > 0L) {
                val effAvail = if (availKb > 0L) availKb else freeKb
                val usedKb = (totalKb - effAvail).coerceAtLeast(0L)
                ramUsedGb = usedKb / (1024.0 * 1024.0)
                ramTotalGb = totalKb / (1024.0 * 1024.0)
                ramPct = ((usedKb * 100.0) / totalKb.toDouble()).toInt().coerceIn(0, 100)
            }
        }

        var sysTotal = 0L
        var sysCpuPct = 0
        runCatching {
            val firstLine = File("/proc/stat").bufferedReader().use { it.readLine() }.orEmpty()
            if (firstLine.startsWith("cpu ")) {
                val nums = firstLine.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
                if (nums.size >= 4) {
                    sysTotal = nums.sum()
                    val sysIdle = nums[3] + (nums.getOrNull(4) ?: 0L)
                    if (prevSysTotal > 0L && sysTotal > prevSysTotal) {
                        val dt = (sysTotal - prevSysTotal).coerceAtLeast(1L)
                        val di = (sysIdle - prevSysIdle).coerceAtLeast(0L)
                        sysCpuPct = (((dt - di).coerceAtLeast(0L) * 100.0) / dt.toDouble()).toInt().coerceIn(0, 100)
                    }
                    prevSysTotal = sysTotal
                    prevSysIdle = sysIdle
                }
            }
        }

        val resolved = HashMap<String, Int>()
        val missing = HashSet<String>()
        for (targetKey in requested) {
            val cachedPid = pidCache[targetKey]
            if (cachedPid != null && cachedPid > 0) {
                val cmdKey = readProcKey(cachedPid)
                if (cmdKey == targetKey) {
                    resolved[targetKey] = cachedPid
                    continue
                }
            }
            missing.add(targetKey)
        }

        if (missing.isNotEmpty()) {
            val procDirs = File("/proc").listFiles()
            if (procDirs != null) {
                for (dir in procDirs) {
                    val pid = dir.name.toIntOrNull() ?: continue
                    if (pid <= 1) continue
                    val cmdKey = readProcKey(pid) ?: continue
                    if (cmdKey in missing) {
                        val prev = resolved[cmdKey]
                        if (prev == null || pid < prev) {
                            resolved[cmdKey] = pid
                            pidCache[cmdKey] = pid
                        }
                    }
                }
            }
            for (targetKey in missing) {
                if (!resolved.containsKey(targetKey)) {
                    pidCache.remove(targetKey)
                }
            }
        }

        val procsJson = JSONObject()
        for ((pkg, pid) in resolved) {
            var procCpu = 0
            if (sysTotal > 0L) {
                runCatching {
                    val rawStat = File("/proc/$pid/stat").readText()
                    val rparen = rawStat.lastIndexOf(')')
                    if (rparen > 0 && rparen + 2 < rawStat.length) {
                        val fields = rawStat.substring(rparen + 2).trim().split(Regex("\\s+"))
                        val utime = fields.getOrNull(11)?.toLongOrNull() ?: 0L
                        val stime = fields.getOrNull(12)?.toLongOrNull() ?: 0L
                        val ticks = utime + stime
                        val prev = prevProcTicks.put(pid, Pair(ticks, sysTotal))
                        if (prev != null && sysTotal > prev.second) {
                            val dSys = (sysTotal - prev.second).coerceAtLeast(1L)
                            val dProc = (ticks - prev.first).coerceAtLeast(0L)
                            val pct = ((dProc * 100.0) / dSys.toDouble()).toInt().coerceIn(0, 100)
                            procCpu = if (dProc > 0L && pct == 0) 1 else pct
                        }
                    }
                }
            }
            var procRamMb = 0
            runCatching {
                val statusText = File("/proc/$pid/status").readText()
                for (line in statusText.lineSequence()) {
                    if (line.startsWith("VmRSS:")) {
                        val kb = line.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: 0L
                        procRamMb = (kb / 1024L).toInt()
                        break
                    }
                }
            }
            procsJson.put(pkg, JSONObject().put("pid", pid).put("cpu", procCpu).put("ram", procRamMb))
        }

        return JSONObject()
            .put("ok", true)
            .put("ramUsedGb", ramUsedGb)
            .put("ramTotalGb", ramTotalGb)
            .put("ramPct", ramPct)
            .put("cpuPct", sysCpuPct)
            .put("procs", procsJson)
    }

    private fun readProcKey(pid: Int): String? {
        val cmd = readProcCmdline(pid) ?: return null
        if (!cmd.contains('.') || cmd.contains(':')) return null
        val uid = readProcUserId(pid)
        return "$uid:$cmd"
    }

    private fun readProcUserId(pid: Int): Int {
        runCatching {
            val uid = Os.stat("/proc/$pid").st_uid
            return (uid / 100000).coerceAtLeast(0)
        }
        return runCatching {
            val text = File("/proc/$pid/status").readText()
            for (line in text.lineSequence()) {
                if (line.startsWith("Uid:")) {
                    val rawUid = line.trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                    return (rawUid / 100000).coerceAtLeast(0)
                }
            }
            0
        }.getOrDefault(0)
    }

    private fun readProcCmdline(pid: Int): String? {
        return runCatching {
            val bytes = File("/proc/$pid/cmdline").readBytes()
            if (bytes.isEmpty()) return null
            var end = bytes.indexOf(0.toByte())
            if (end < 0) end = bytes.size
            String(bytes, 0, end, Charsets.UTF_8).trim()
        }.getOrNull()
    }

    private fun captureFrameJpeg(id: String, isThumb: Boolean): ByteArray? {
        val slot = slots[id] ?: return null
        val now = System.currentTimeMillis()
        if (isThumb && slot.lastThumbJpeg != null && (now - slot.lastThumbAtMs) < 850L) {
            return slot.lastThumbJpeg
        }
        if (!isThumb && slot.lastJpeg != null && (now - slot.lastFullAtMs) < 110L) {
            return slot.lastJpeg
        }

        val image = runCatching { slot.imageReader.acquireLatestImage() }.getOrNull()
            ?: return if (isThumb) slot.lastThumbJpeg ?: slot.lastJpeg else slot.lastJpeg
        return try {
            val plane = image.planes.firstOrNull()
                ?: return if (isThumb) slot.lastThumbJpeg ?: slot.lastJpeg else slot.lastJpeg
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val rowPadding = rowStride - pixelStride * width
            val bmpWidth = width + (if (pixelStride > 0) rowPadding / pixelStride else 0)
            val fullBmp = Bitmap.createBitmap(bmpWidth.coerceAtLeast(width), height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            fullBmp.copyPixelsFromBuffer(buffer)
            val cropped = if (bmpWidth != width) {
                Bitmap.createBitmap(fullBmp, 0, 0, width, height).also { fullBmp.recycle() }
            } else {
                fullBmp
            }

            if (isThumb) {
                val maxSide = max(width, height).coerceAtLeast(1)
                val outBmp = if (maxSide > 320) {
                    val scale = 320f / maxSide.toFloat()
                    val tw = (width * scale).toInt().coerceAtLeast(80)
                    val th = (height * scale).toInt().coerceAtLeast(80)
                    Bitmap.createScaledBitmap(cropped, tw, th, false).also { cropped.recycle() }
                } else {
                    cropped
                }
                val baos = ByteArrayOutputStream()
                outBmp.compress(Bitmap.CompressFormat.JPEG, 48, baos)
                outBmp.recycle()
                val bytes = baos.toByteArray()
                slot.lastThumbJpeg = bytes
                slot.lastThumbAtMs = now
                bytes
            } else {
                val baos = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 62, baos)
                cropped.recycle()
                val bytes = baos.toByteArray()
                slot.lastJpeg = bytes
                slot.lastFullAtMs = now
                bytes
            }
        } catch (_: Throwable) {
            if (isThumb) slot.lastThumbJpeg ?: slot.lastJpeg else slot.lastJpeg
        } finally {
            runCatching { image.close() }
        }
    }

    @SuppressLint("PrivateApi")
    private fun injectTouchEvent(
        displayId: Int,
        action: String,
        x: Float,
        y: Float,
        downTime: Long
    ): Boolean {
        return try {
            val imClass = InputManager::class.java
            val getInstance = imClass.getMethod("getInstance")
            val im = getInstance.invoke(null)
            val injectMethod = imClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val setDisplayId = runCatching {
                MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            }.getOrNull()

            fun buildFingerEvent(downMs: Long, eventMs: Long, motAction: Int, px: Float, py: Float): MotionEvent {
                val props = arrayOf(
                    MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                )
                val coords = arrayOf(
                    MotionEvent.PointerCoords().apply {
                        this.x = px
                        this.y = py
                        pressure = 1.0f
                        size = 0.08f
                    }
                )
                return MotionEvent.obtain(
                    downMs,
                    eventMs,
                    motAction,
                    1,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0
                ).apply {
                    if (displayId > 0) setDisplayId?.invoke(this, displayId)
                }
            }

            if (action == "tap") {
                val t0 = SystemClock.uptimeMillis()
                val down = buildFingerEvent(t0, t0, MotionEvent.ACTION_DOWN, x, y)
                val up = buildFingerEvent(t0, t0 + 45L, MotionEvent.ACTION_UP, x, y)
                injectMethod.invoke(im, down, 0)
                Thread.sleep(45L)
                injectMethod.invoke(im, up, 0)
                down.recycle()
                up.recycle()
                return true
            }

            val motionAction = when (action) {
                "down" -> MotionEvent.ACTION_DOWN
                "move" -> MotionEvent.ACTION_MOVE
                "up" -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_CANCEL
            }
            val now = SystemClock.uptimeMillis()
            val safeDown = if (action == "down") now else downTime.coerceAtMost(now)
            val ev = buildFingerEvent(safeDown, now, motionAction, x, y)
            injectMethod.invoke(im, ev, 0)
            ev.recycle()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (pair in qs.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun writeJson(out: OutputStream, status: Int, obj: JSONObject) {
        writeBytes(out, status, "application/json", obj.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(
        out: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val statusText = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $statusText\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }
}
