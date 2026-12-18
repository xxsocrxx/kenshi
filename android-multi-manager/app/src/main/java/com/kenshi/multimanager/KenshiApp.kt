package com.kenshi.multimanager

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.webkit.CookieManager
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.util.DiscordWebhookSender
import com.kenshi.multimanager.util.SessionLogger
import com.kenshi.multimanager.vault.CryptoVault
import com.kenshi.multimanager.vault.RobloxVaultLifecycleCallback
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.BActivityThread
import top.niunaijun.blackbox.app.configuration.ClientConfiguration
import top.niunaijun.blackbox.core.NativeCore
import top.niunaijun.blackbox.fake.delegate.AppInstrumentation
import java.io.File

class KenshiApp : Application() {

    private class KenshiClientConfiguration(private val appBase: Context) : ClientConfiguration() {
        override fun getHostPackageName(): String = appBase.packageName
        override fun isHideRoot(): Boolean = true
        override fun isDisableFlagSecure(): Boolean = true
        override fun isEnableDaemonService(): Boolean = true
        override fun isEnableLauncherActivity(): Boolean = false
        override fun isUseVpnNetwork(): Boolean = false
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }

        val core = BlackBoxCore.get()
        core.onBeforeMainApplicationAttach(this, base)
        core.doAttachBaseContext(base, KenshiClientConfiguration(base))
        core.onAfterMainApplicationAttach(this, base)

        core.addAppLifecycleCallback(RobloxVaultLifecycleCallback)

        AppInstrumentation.sKeepForegroundPolicy = object : AppInstrumentation.KeepForegroundPolicy {
            override fun keepForeground(activity: Activity): Boolean {
                val pkg = activity.packageName.orEmpty().lowercase()
                return pkg.contains("roblox") || pkg.startsWith("com.roblox")
            }

            override fun onHeldVisibilityChanged(activity: Activity, held: Boolean) {
                // Keep background GL/network loop alive seamlessly on VirtualDisplay
            }
        }

        if (core.isBlackProcess()) {
            startVirtualProcessController(base)
        }
    }

    override fun onCreate() {
        super.onCreate()
        BlackBoxCore.get().doCreate()

        if (BlackBoxCore.get().isMainProcess()) {
            SessionLogger.init(this)
            DiscordWebhookSender.init(this)
            val repo = InstanceRepository(this)
            val settings = repo.loadGlobalSettings()
            if (settings.globalAutoRejoin && repo.loadInstances().any { it.isRunning }) {
                com.kenshi.multimanager.service.SessionHost.startMonitorOnly(this)
            }
        }
    }

    private fun startVirtualProcessController(base: Context) {
        val thread = Thread({
            var limiterInitialized = false
            var lastTrimSeq = -1L
            var cookieSyncedOnce = false
            runCatching { Thread.sleep(1200L) }

            while (true) {
                try {
                    val userId = BActivityThread.getUserId()
                    if (userId >= 0) {
                        runCatching {
                            val pidDir = File(base.filesDir, "kenshi_pids").apply { mkdirs() }
                            File(pidDir, "u_$userId.json").writeText(
                                JSONObject().put("pid", Process.myPid())
                                    .put("ts", System.currentTimeMillis()).toString(),
                                Charsets.UTF_8
                            )
                        }
                        val ctrlFile = File(File(base.filesDir, "kenshi_ctrl"), "u_$userId.json")
                        if (ctrlFile.exists()) {
                            val obj = runCatching { JSONObject(ctrlFile.readText(Charsets.UTF_8)) }.getOrNull()
                            if (obj != null) {
                                val useLimiter = obj.optBoolean("frameLimiter", true)
                                val targetFps = obj.optInt("fpsLimit", 0)
                                val nice = obj.optInt("nice", 0)
                                val trimSeq = obj.optLong("trimSeq", 0L)
                                val forceSwapOut = obj.optBoolean("swapOut", false)

                                if (useLimiter && !limiterInitialized) {
                                    if (runCatching { NativeCore.startFrameLimiter() }.getOrDefault(false)) {
                                        limiterInitialized = true
                                    }
                                }
                                if (limiterInitialized) {
                                    runCatching {
                                        NativeCore.setFrameLimit(if (useLimiter) targetFps else 0)
                                    }
                                }

                                runCatching {
                                    Process.setThreadPriority(Process.myPid(), nice)
                                }.onFailure {
                                    runCatching { Os.setpriority(0, 0, nice) }
                                }

                                if (trimSeq > lastTrimSeq) {
                                    lastTrimSeq = trimSeq
                                    runCatching { NativeCore.trimNativeHeap() }
                                    if (forceSwapOut) {
                                        runCatching { NativeCore.pageOutAnon() }
                                    }
                                }
                            }
                        }

                        // Sync any rotated .ROBLOSECURITY cookie opportunistically
                        if (!cookieSyncedOnce) {
                            cookieSyncedOnce = true
                            val pair = CryptoVault.readInstanceCookie(base, userId)
                            if (pair != null && pair.first.isNotBlank()) {
                                runCatching {
                                    val cm = CookieManager.getInstance()
                                    cm.setAcceptCookie(true)
                                    val current = cm.getCookie("https://www.roblox.com").orEmpty()
                                    if (!current.contains(".ROBLOSECURITY=_|WARNING:")) {
                                        RobloxVaultLifecycleCallback.applyCookieToManager(cm, pair.first)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
                runCatching { Thread.sleep(1000L) }
            }
        }, "kenshi-vproc-ctrl").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
        // Hold reference only as daemon thread
        thread.name = "kenshi-vproc-ctrl"
    }
}
