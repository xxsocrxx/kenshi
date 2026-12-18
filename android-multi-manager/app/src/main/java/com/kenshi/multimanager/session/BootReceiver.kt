package com.kenshi.multimanager.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.service.SessionHost

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val repo = InstanceRepository(context)
            val settings = repo.loadGlobalSettings()
            if (settings.globalAutoRejoin && repo.loadInstances().isNotEmpty()) {
                SessionHost.startMonitorOnly(context)
            }
        }
    }
}
