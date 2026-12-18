package com.kenshi.multimanager.adb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.kenshi.multimanager.R
import com.kenshi.multimanager.model.ScreenConnectionMode
import com.kenshi.multimanager.root.RootShell
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Unified Root + Localhost ADB (127.0.0.1:5555) + Wireless ADB bridge for input injection
 * and display management, while keeping BlackBox VirtualDisplay operational even without root.
 */
object AdbRootBridge {

    enum class ActiveRoute(val label: String) {
        ROOT("root"),
        ADB("adb"),
        WIRELESS("wireless"),
        EMBEDDED("embedded")
    }

    @Volatile
    var activeRoute: ActiveRoute = ActiveRoute.EMBEDDED
        private set

    fun isTcpOpen(host: String = "127.0.0.1", port: Int = 5555, timeoutMs: Int = 350): Boolean {
        return runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    fun probeConnectionStatus(mode: ScreenConnectionMode, adbPort: Int = 5555): String {
        val rootOk = RootShell.isRootAvailable(forceRefresh = mode == ScreenConnectionMode.ROOT)
        val adbOk = isTcpOpen("127.0.0.1", adbPort)

        activeRoute = when (mode) {
            ScreenConnectionMode.ROOT -> if (rootOk) ActiveRoute.ROOT else ActiveRoute.EMBEDDED
            ScreenConnectionMode.ADB -> if (adbOk) ActiveRoute.ADB else ActiveRoute.EMBEDDED
            ScreenConnectionMode.WIRELESS -> if (adbOk) ActiveRoute.WIRELESS else ActiveRoute.EMBEDDED
            ScreenConnectionMode.AUTO -> when {
                rootOk -> ActiveRoute.ROOT
                adbOk -> ActiveRoute.ADB
                else -> ActiveRoute.EMBEDDED
            }
        }

        return when (activeRoute) {
            ActiveRoute.ROOT -> "Ready · root"
            ActiveRoute.ADB -> "Ready · adb"
            ActiveRoute.WIRELESS -> "Ready · wireless"
            ActiveRoute.EMBEDDED -> "Ready · embedded"
        }
    }

    fun pairWirelessAdb(hostPort: String, code: String): Pair<Boolean, String> {
        val adbBin = findAdbBinary() ?: return false to "adb binary unavailable on device; use Root or port 5555"
        return runCatching {
            val proc = ProcessBuilder(adbBin, "pair", hostPort, code)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().use { it.readText().trim() }
            val finished = proc.waitFor(6000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false to "Pairing timeout"
            } else {
                (proc.exitValue() == 0) to out.ifBlank { "Paired" }
            }
        }.getOrElse { false to (it.message ?: "Pairing error") }
    }

    fun showWirelessPairingNotification(context: Context, hostPort: String = "127.0.0.1:37000") {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val chId = "kenshi_adb_pairing"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(chId, "Wireless ADB Pairing", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val remoteInput = RemoteInput.Builder(PairingReceiver.KEY_PAIRING_CODE)
            .setLabel("Enter 6-digit pairing code")
            .build()
        val intent = Intent(context, PairingReceiver::class.java).apply {
            action = PairingReceiver.ACTION_PAIR_WIRELESS
            putExtra(PairingReceiver.EXTRA_HOST_PORT, hostPort)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getBroadcast(context, 42, intent, flags)
        val action = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Enter Code",
            pending
        ).addRemoteInput(remoteInput).build()

        val notif = NotificationCompat.Builder(context, chId)
            .setSmallIcon(R.drawable.ic_kenshi_logo)
            .setContentTitle("Kenshi Wireless ADB Pairing")
            .setContentText("Reply with the 6-digit code from Wireless Debugging")
            .addAction(action)
            .setAutoCancel(true)
            .build()
        nm.notify(PairingReceiver.NOTIF_PAIRING_ID, notif)
    }

    private fun findAdbBinary(): String? {
        val candidates = listOf("/system/bin/adb", "/system/xbin/adb", "/data/local/tmp/adb")
        return candidates.firstOrNull { java.io.File(it).canExecute() }
    }
}
