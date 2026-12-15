package com.kenshi.multimanager.service

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.InstanceState
import com.kenshi.multimanager.root.DaemonClient
import com.kenshi.multimanager.root.RootShell
import com.kenshi.multimanager.root.SystemTelemetry
import kotlin.system.exitProcess

object FullShutdownHelper {

    fun shutdownAndExit(activity: Activity, stopInstances: Boolean) {
        val appCtx = activity.applicationContext
        val repo = InstanceRepository(appCtx)

        runCatching {
            appCtx.stopService(Intent(appCtx, FloatingReturnService::class.java))
        }
        runCatching {
            appCtx.stopService(Intent(appCtx, InstanceMonitorService::class.java))
        }
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(InstanceMonitorService.NOTIFICATION_ID)
        }

        val instances = repo.loadInstances()
        if (stopInstances) {
            repo.markAllStoppedSync()
        }

        Thread {
            runCatching {
                val hasRoot = RootShell.isRootAvailable()
                if (hasRoot) {
                    for (inst in instances) {
                        for (pid in RootShell.getAllPids(inst.packageName, inst.userId)) {
                            SystemTelemetry.ensureResumed(pid)
                        }
                        if (stopInstances) {
                            RootShell.forceStop(inst.packageName, inst.userId)
                            DaemonClient.releaseVirtualDisplay(inst.id)
                        }
                        SessionRuntimeState.runtimeById[inst.id] = InstanceRuntime(
                            instanceId = inst.id,
                            state = InstanceState.STOPPED,
                            statusNote = "Stopped"
                        )
                    }
                }
                DaemonClient.shutdownDaemon()
                RootShell.shutdown()
            }

            activity.runOnUiThread {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        activity.finishAndRemoveTask()
                    } else {
                        activity.finishAffinity()
                    }
                }
                Thread {
                    Thread.sleep(150L)
                    Process.killProcess(Process.myPid())
                    exitProcess(0)
                }.start()
            }
        }.start()
    }
}
