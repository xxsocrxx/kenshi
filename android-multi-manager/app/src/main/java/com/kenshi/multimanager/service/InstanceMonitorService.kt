package com.kenshi.multimanager.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Compatibility shim forwarding legacy InstanceMonitorService actions directly to SessionHost.
 */
class InstanceMonitorService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SessionHost.dispatchAction(
            this,
            intent?.action ?: SessionHost.ACTION_MONITOR_ONLY,
            intent?.getStringExtra(EXTRA_INSTANCE_ID),
            intent?.getStringArrayListExtra(EXTRA_SELECTED_IDS)
        )
        stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        const val NOTIFICATION_ID = SessionHost.NOTIFICATION_ID
        const val ACTION_START_ALL = SessionHost.ACTION_START_ALL
        const val ACTION_START_SELECTED = SessionHost.ACTION_START_SELECTED
        const val ACTION_REJOIN_ALL = SessionHost.ACTION_REJOIN_ALL
        const val ACTION_STOP_ALL = SessionHost.ACTION_STOP_ALL
        const val ACTION_START_ONE = SessionHost.ACTION_START_ONE
        const val ACTION_STOP_ONE = SessionHost.ACTION_STOP_ONE
        const val ACTION_REJOIN_ONE = SessionHost.ACTION_REJOIN_ONE
        const val ACTION_JUMP_MAIN = "com.kenshi.cloner.ACTION_JUMP_MAIN"
        const val ACTION_ROTATE_ONE = SessionHost.ACTION_ROTATE_ONE
        const val ACTION_TEST_TAP_ONE = SessionHost.ACTION_TEST_TAP_ONE
        const val ACTION_INSTANT_FOCUS = SessionHost.ACTION_INSTANT_FOCUS
        const val EXTRA_INSTANCE_ID = SessionHost.EXTRA_INSTANCE_ID
        const val EXTRA_SELECTED_IDS = SessionHost.EXTRA_SELECTED_IDS

        fun dispatchAction(
            context: Context,
            action: String,
            instanceId: String? = null,
            selectedIds: ArrayList<String>? = null
        ) {
            SessionHost.dispatchAction(context, action, instanceId, selectedIds)
        }

        fun sendCommand(context: Context, action: String, instanceId: String? = null) {
            SessionHost.dispatchAction(context, action, instanceId, null)
        }

        fun startOrUpdate(context: Context) {
            SessionHost.startMonitorOnly(context)
        }

        fun sendStartSelected(context: Context, ids: Collection<String>) {
            SessionHost.dispatchAction(context, ACTION_START_SELECTED, null, ArrayList(ids))
        }
    }
}
