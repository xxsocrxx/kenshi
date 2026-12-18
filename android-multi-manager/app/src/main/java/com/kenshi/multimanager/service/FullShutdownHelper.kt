package com.kenshi.multimanager.service

import android.app.Activity

object FullShutdownHelper {
    fun shutdownAndExit(activity: Activity, stopInstances: Boolean) {
        if (stopInstances) {
            SessionHost.shutdownCompletely(activity)
        } else {
            SessionHost.shutdownCompletely(activity)
        }
    }
}
