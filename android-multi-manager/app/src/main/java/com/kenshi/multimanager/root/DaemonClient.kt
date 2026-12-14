package com.kenshi.multimanager.root

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

object DaemonClient {

    private const val PORT = 27183
    private val token: String = UUID.randomUUID().toString().replace("-", "")
    private val startLock = Any()

    @Volatile
    private var lastStartAttemptMs = 0L

    fun ensureRunning(context: Context): Boolean {
        if (ping()) return true
        synchronized(startLock) {
            if (ping()) return true
            val now = System.currentTimeMillis()
            if (now - lastStartAttemptMs < 4000L) return false
            lastStartAttemptMs = now

            if (!RootShell.isRootAvailable()) return false
            val apkPath = runCatching {
                context.packageManager.getApplicationInfo(context.packageName, 0).sourceDir
            }.getOrNull() ?: return false

            val baseCmd = "CLASSPATH='$apkPath' app_process /system/bin --nice-name=kenshi_daemon " +
                "com.kenshi.multimanager.root.RootDisplayDaemon $PORT $token >/dev/null 2>&1 &"

            // Try UID 1000 (system) first for best VirtualDisplay compatibility on Android 10–12
            val systemStart = RootShell.exec("su 1000 -c \"$baseCmd\"", timeoutMs = 4000L)
            if (systemStart.exitCode == 0) {
                for (i in 0 until 8) {
                    Thread.sleep(200L)
                    if (ping()) return true
                }
            }

            // Fallback: standard root (UID 0)
            RootShell.exec(baseCmd, timeoutMs = 4000L)
            for (i in 0 until 10) {
                Thread.sleep(200L)
                if (ping()) return true
            }
            return false
        }
    }

    fun ping(): Boolean {
        val resp = getText("/ping") ?: return false
        return runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
    }

    fun ensureVirtualDisplay(context: Context, instanceId: String, width: Int, height: Int, dpi: Int): Int {
        if (!ensureRunning(context)) return -1
        val resp = getText(
            "/ensure?id=${enc(instanceId)}&w=$width&h=$height&dpi=$dpi"
        ) ?: return -1
        return runCatching {
            val obj = JSONObject(resp)
            if (obj.optBoolean("ok", false)) obj.optInt("displayId", -1) else -1
        }.getOrDefault(-1)
    }

    fun releaseVirtualDisplay(instanceId: String) {
        getText("/release?id=${enc(instanceId)}")
    }

    fun fetchFrame(instanceId: String): Bitmap? {
        val bytes = getBytes("/frame?id=${enc(instanceId)}") ?: return null
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
    }

    fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        val resp = getText("/tap?displayId=$displayId&x=$x&y=$y") ?: return false
        return runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun getText(pathAndQuery: String): String? {
        val bytes = getBytes(pathAndQuery) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun getBytes(pathAndQuery: String): ByteArray? {
        val sep = if (pathAndQuery.contains('?')) '&' else '?'
        val url = URL("http://127.0.0.1:$PORT$pathAndQuery${sep}token=$token")
        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 600
                readTimeout = 1400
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
