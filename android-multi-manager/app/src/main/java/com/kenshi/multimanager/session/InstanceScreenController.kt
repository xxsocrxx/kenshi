package com.kenshi.multimanager.session

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import com.kenshi.multimanager.util.RobloxLinkParser
import com.kenshi.multimanager.util.SessionLogger
import top.niunaijun.blackbox.BlackBoxCore
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

/**
 * Owns in-process BlackBox VirtualDisplays, embedded DisplayAnchorActivity hosts,
 * zero-copy UI TextureView Surface attachment, background parked ImageReader FPS counters,
 * and APK/XAPK/APKS/APKM archive cloning into BlackBox users.
 */
object InstanceScreenController {

    private class ScreenSlot(
        val instanceId: String,
        val userId: Int,
        @Volatile var width: Int,
        @Volatile var height: Int,
        @Volatile var dpi: Int,
        val displayId: Int,
        val virtualDisplay: VirtualDisplay,
        @Volatile var imageReader: ImageReader,
        val parkingThread: HandlerThread,
        val parkingHandler: Handler,
        @Volatile var activeUiSurface: Surface? = null,
        @Volatile var idlePaused: Boolean = false,
        @Volatile var fpsWindowStartMs: Long = 0L,
        @Volatile var fpsFrameCount: Int = 0,
        @Volatile var parkedFps: Int = 0
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val slots = ConcurrentHashMap<String, ScreenSlot>()
    private val daemonDisplayIds = ConcurrentHashMap<String, Int>()

    fun hasAnyDisplay(): Boolean = slots.isNotEmpty() || daemonDisplayIds.isNotEmpty()

    fun getDisplayId(instanceId: String): Int =
        daemonDisplayIds[instanceId] ?: slots[instanceId]?.displayId ?: -1

    fun getParkedFps(instanceId: String): Int {
        if (daemonDisplayIds.containsKey(instanceId)) {
            return com.kenshi.multimanager.root.DaemonClient.latestParkedFpsBySlot[instanceId] ?: 0
        }
        val s = slots[instanceId] ?: return 0
        val now = System.currentTimeMillis()
        return if (now - s.fpsWindowStartMs > 2500L) 0 else s.parkedFps
    }

    @SuppressLint("WrongConstant")
    fun ensureVirtualDisplay(
        context: Context,
        instanceId: String,
        userId: Int,
        width: Int,
        height: Int,
        dpi: Int
    ): Int {
        // 1) Prefer trusted UID-1000 daemon display (touch injection works on Android 12)
        val knownDaemon = daemonDisplayIds[instanceId]
        if (knownDaemon != null) {
            com.kenshi.multimanager.root.DaemonClient.resizeVirtualDisplay(instanceId, width, height, dpi)
            BlackBoxCore.setLaunchDisplay(userId, knownDaemon)
            return knownDaemon
        }
        if (!slots.containsKey(instanceId) &&
            com.kenshi.multimanager.root.RootShell.isRootAvailable() &&
            com.kenshi.multimanager.root.DaemonClient.ensureRunning(context)
        ) {
            val dId = com.kenshi.multimanager.root.DaemonClient.ensureVirtualDisplay(context, instanceId, width, height, dpi)
            if (dId > 0) {
                daemonDisplayIds[instanceId] = dId
                BlackBoxCore.setLaunchDisplay(userId, dId)
                return dId
            }
        }

        // 2) Fallback: local in-process VirtualDisplay
        val existing = slots[instanceId]
        if (existing != null) {
            if (existing.width != width || existing.height != height || existing.dpi != dpi) {
                resizeVirtualDisplay(instanceId, width, height, dpi)
            }
            BlackBoxCore.setLaunchDisplay(userId, existing.displayId)
            return existing.displayId
        }

        val appCtx = context.applicationContext
        val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val parkThread = HandlerThread("KenshiPark_$instanceId").apply { start() }
        val parkHandler = Handler(parkThread.looper)

        val reader = createParkedReader(width, height, parkHandler)
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            (1 shl 6) // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH on API 29+

        val vd = runCatching {
            dm.createVirtualDisplay(
                "kenshi_vd_$instanceId",
                width,
                height,
                dpi,
                reader.surface,
                flags,
                null,
                mainHandler
            )
        }.getOrElse {
            dm.createVirtualDisplay(
                "kenshi_vd_$instanceId",
                width,
                height,
                dpi,
                reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                null,
                mainHandler
            )
        } ?: run {
            parkThread.quitSafely()
            reader.close()
            return -1
        }

        val displayId = vd.display?.displayId ?: -1
        if (displayId <= 0) {
            runCatching { vd.release() }
            runCatching { reader.close() }
            runCatching { parkThread.quitSafely() }
            return -1
        }

        val slot = ScreenSlot(
            instanceId = instanceId,
            userId = userId,
            width = width,
            height = height,
            dpi = dpi,
            displayId = displayId,
            virtualDisplay = vd,
            imageReader = reader,
            parkingThread = parkThread,
            parkingHandler = parkHandler,
            fpsWindowStartMs = System.currentTimeMillis()
        )
        attachReaderListener(slot, reader)
        slots[instanceId] = slot
        BlackBoxCore.setLaunchDisplay(userId, displayId)

        // Pin embedded anchor Activity on the new VirtualDisplay
        mainHandler.post {
            runCatching {
                val anchor = Intent(appCtx, DisplayAnchorActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val opts = ActivityOptions.makeBasic().apply { setLaunchDisplayId(displayId) }
                    appCtx.startActivity(anchor, opts.toBundle())
                }
            }
        }
        return displayId
    }

    @SuppressLint("WrongConstant")
    fun resizeVirtualDisplay(instanceId: String, width: Int, height: Int, dpi: Int): Boolean {
        if (daemonDisplayIds.containsKey(instanceId)) {
            return com.kenshi.multimanager.root.DaemonClient.resizeVirtualDisplay(instanceId, width, height, dpi)
        }
        val slot = slots[instanceId] ?: return false
        mainHandler.post {
            runCatching {
                slot.width = width
                slot.height = height
                slot.dpi = dpi
                slot.virtualDisplay.resize(width, height, dpi)
                val oldReader = slot.imageReader
                val newReader = createParkedReader(width, height, slot.parkingHandler)
                attachReaderListener(slot, newReader)
                slot.imageReader = newReader
                if (slot.activeUiSurface == null && !slot.idlePaused) {
                    slot.virtualDisplay.setSurface(newReader.surface)
                }
                oldReader.close()
            }
        }
        return true
    }

    fun attachUiSurface(instanceId: String, surface: Surface): Boolean {
        val slot = slots[instanceId] ?: return false
        if (!surface.isValid) return false
        slot.idlePaused = false
        mainHandler.post {
            if (!surface.isValid) return@post
            slot.activeUiSurface = surface
            runCatching { slot.virtualDisplay.setSurface(surface) }
        }
        return true
    }

    fun detachUiSurface(instanceId: String) {
        val slot = slots[instanceId] ?: return
        mainHandler.post {
            slot.activeUiSurface = null
            val targetSurface = if (slot.idlePaused) null else slot.imageReader.surface
            runCatching { slot.virtualDisplay.setSurface(targetSurface) }
        }
    }

    fun setIdleDrawPaused(instanceId: String, paused: Boolean) {
        val slot = slots[instanceId] ?: return
        if (slot.idlePaused == paused) return
        slot.idlePaused = paused
        if (slot.activeUiSurface == null) {
            mainHandler.post {
                val target = if (paused) null else slot.imageReader.surface
                runCatching { slot.virtualDisplay.setSurface(target) }
            }
        }
    }

    fun releaseDisplay(instanceId: String, userId: Int = -1) {
        val dId = daemonDisplayIds.remove(instanceId)
        if (dId != null) {
            com.kenshi.multimanager.root.DaemonClient.releaseVirtualDisplay(instanceId)
            if (userId >= 0) BlackBoxCore.setLaunchDisplay(userId, 0)
            return
        }
        val slot = slots.remove(instanceId)
        if (userId >= 0) {
            BlackBoxCore.setLaunchDisplay(userId, 0)
        } else if (slot != null) {
            BlackBoxCore.setLaunchDisplay(slot.userId, 0)
        }
        slot ?: return
        mainHandler.post {
            slot.activeUiSurface = null
            runCatching { slot.virtualDisplay.release() }
            runCatching { slot.imageReader.close() }
            runCatching { slot.parkingThread.quitSafely() }
        }
    }

    fun releaseAll() {
        for (key in (slots.keys + daemonDisplayIds.keys).toList()) {
            releaseDisplay(key)
        }
    }

    fun ensurePackageInstalled(context: Context, packageName: String, userId: Int): Pair<Boolean, String> {
        val core = BlackBoxCore.get()
        if (runCatching { core.isInstalled(packageName, userId) }.getOrDefault(false)) {
            return true to "Already installed"
        }
        val res = runCatching { core.installPackageAsUser(packageName, userId) }.getOrNull()
        return if (res != null && res.success) {
            true to "Cloned $packageName into Instance #$userId"
        } else {
            false to (res?.msg ?: "Install into BlackBox user $userId failed")
        }
    }

    fun importArchiveAsUser(context: Context, archiveUri: Uri, userId: Int): Triple<Boolean, String, String> {
        val appCtx = context.applicationContext
        val importDir = File(appCtx.cacheDir, "apk_imports/${System.currentTimeMillis()}").apply { mkdirs() }
        return try {
            val rawFile = File(importDir, "input.bin")
            appCtx.contentResolver.openInputStream(archiveUri)?.use { input ->
                FileOutputStream(rawFile).use { out -> input.copyTo(out) }
            } ?: return Triple(false, "", "Cannot open selected file")

            val apkToInstall = extractInstallableApk(rawFile, importDir)
                ?: return Triple(false, "", "No installable APK found inside archive")

            val parsedPkg = runCatching {
                appCtx.packageManager.getPackageArchiveInfo(apkToInstall.absolutePath, 0)?.packageName
            }.getOrNull().orEmpty()

            val res = BlackBoxCore.get().installPackageAsUser(apkToInstall, userId)
            if (res.success) {
                val pkg = res.packageName?.takeIf { it.isNotBlank() } ?: parsedPkg
                Triple(true, pkg, "Imported $pkg into slot #$userId")
            } else {
                Triple(false, parsedPkg, res.msg ?: "BlackBox install failed")
            }
        } catch (t: Throwable) {
            Triple(false, "", t.message ?: "Import failed")
        } finally {
            runCatching { importDir.deleteRecursively() }
        }
    }

    private fun extractInstallableApk(rawFile: File, workDir: File): File? {
        var hasManifest = false
        var nestedApkCount = 0
        var bestNested: File? = null

        ZipInputStream(rawFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val lower = entry.name.lowercase()
                    if (lower == "androidmanifest.xml") {
                        hasManifest = true
                        break
                    }
                    if (lower.endsWith(".apk")) {
                        val outFile = File(workDir, File(entry.name).name)
                        FileOutputStream(outFile).use { out -> zis.copyTo(out) }
                        nestedApkCount++
                        val base = outFile.name.lowercase()
                        if (base == "base.apk" || base.startsWith("com.roblox") || bestNested == null || outFile.length() > bestNested!!.length()) {
                            bestNested = outFile
                        }
                    }
                }
                entry = zis.nextEntry
            }
        }
        return when {
            hasManifest -> rawFile
            nestedApkCount > 0 -> bestNested
            else -> null
        }
    }

    fun launchVirtualizedApp(
        packageName: String,
        userId: Int,
        displayId: Int
    ): Boolean {
        BlackBoxCore.setLaunchDisplay(userId, displayId)
        val ok = runCatching { BlackBoxCore.get().launchApk(packageName, userId) }.getOrDefault(false)
        SessionLogger.log("BB", "launchApk(pkg=$packageName, user=$userId, vd=$displayId) -> $ok")
        return ok
    }

    fun deliverDeepLink(
        packageName: String,
        userId: Int,
        displayId: Int,
        targetInput: String
    ): Boolean {
        if (targetInput.isBlank()) return false
        BlackBoxCore.setLaunchDisplay(userId, displayId)
        val parsed = RobloxLinkParser.parse(targetInput)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(parsed.primaryUri)).apply {
            setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return runCatching {
            BlackBoxCore.get().startActivity(intent, userId)
            SessionLogger.log("BB", "DeepLink(user=$userId, vd=$displayId) -> ${parsed.displaySummary}")
            true
        }.getOrElse {
            val fb = parsed.fallbackHttpsUri ?: return@getOrElse false
            runCatching {
                val fbIntent = Intent(Intent.ACTION_VIEW, Uri.parse(fb)).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                BlackBoxCore.get().startActivity(fbIntent, userId)
                true
            }.getOrDefault(false)
        }
    }

    fun stopVirtualizedPackage(packageName: String, userId: Int) {
        runCatching { BlackBoxCore.get().stopPackage(packageName, userId) }
    }

    @SuppressLint("WrongConstant")
    private fun createParkedReader(width: Int, height: Int, handler: Handler): ImageReader {
        return ImageReader.newInstance(
            width.coerceIn(200, 1440),
            height.coerceIn(200, 1440),
            PixelFormat.RGBA_8888,
            2
        )
    }

    private fun attachReaderListener(slot: ScreenSlot, reader: ImageReader) {
        reader.setOnImageAvailableListener({ r ->
            runCatching {
                val img = r.acquireLatestImage() ?: return@runCatching
                img.close()
                val now = System.currentTimeMillis()
                if (slot.fpsWindowStartMs == 0L) slot.fpsWindowStartMs = now
                slot.fpsFrameCount += 1
                val dt = now - slot.fpsWindowStartMs
                if (dt >= 1000L) {
                    slot.parkedFps = ((slot.fpsFrameCount * 1000L) / dt.coerceAtLeast(1L)).toInt()
                    slot.fpsFrameCount = 0
                    slot.fpsWindowStartMs = now
                }
            }
        }, slot.parkingHandler)
    }
}
