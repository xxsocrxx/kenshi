package com.kenshi.multimanager.adb

import android.app.NotificationManager
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kenshi.multimanager.data.InstanceRepository
import com.kenshi.multimanager.model.ScreenConnectionMode
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.util.SessionLogger

class PairingReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val results = RemoteInput.getResultsFromIntent(intent)
        val code = results?.getCharSequence(KEY_PAIRING_CODE)?.toString()?.trim().orEmpty()
        val hostPort = intent.getStringExtra(EXTRA_HOST_PORT).orEmpty()

        Thread {
            try {
                if (code.length == 6 && hostPort.contains(":")) {
                    val (ok, msg) = AdbRootBridge.pairWirelessAdb(hostPort, code)
                    SessionLogger.log("ADB", "Wireless pair ($hostPort): $msg")
                    if (ok) {
                        val repo = InstanceRepository(context)
                        val mode = repo.loadGlobalSettings().screenConnectionMode
                        SessionRuntimeState.screenBridgeStatus = AdbRootBridge.probeConnectionStatus(mode, 5555)
                        SessionRuntimeState.notifyChanged()
                    }
                }
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIF_PAIRING_ID)
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION_PAIR_WIRELESS = "com.kenshi.cloner.ACTION_PAIR_WIRELESS"
        const val KEY_PAIRING_CODE = "code"
        const val EXTRA_HOST_PORT = "host_port"
        const val NOTIF_PAIRING_ID = 9042
    }
}
