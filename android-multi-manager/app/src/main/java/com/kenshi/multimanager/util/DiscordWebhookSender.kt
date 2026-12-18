package com.kenshi.multimanager.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue

/**
 * Persistent disk-queued Discord Webhook sender with Retry-After rate-limit handling.
 * Avoids dropping events during simultaneous mass disconnects.
 */
object DiscordWebhookSender {

    private val queue = LinkedBlockingQueue<String>(256)
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile
    private var queueFile: File? = null

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val dir = File(context.applicationContext.filesDir, "webhook_queue").apply { mkdirs() }
        queueFile = File(dir, "pending.json")
        runCatching {
            val f = queueFile ?: return@runCatching
            if (f.exists()) {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    queue.offer(arr.optString(i))
                }
            }
        }
    }

    fun isValidDiscordWebhook(url: String): Boolean {
        val clean = url.trim()
        return clean.startsWith("https://discord.com/api/webhooks/") ||
            clean.startsWith("https://discordapp.com/api/webhooks/")
    }

    fun sendEventAsync(
        webhookUrl: String,
        title: String,
        description: String,
        colorHex: Int = 0x22D3EE
    ) {
        val cleanUrl = webhookUrl.trim()
        if (!isValidDiscordWebhook(cleanUrl)) return

        val item = JSONObject()
            .put("url", cleanUrl)
            .put("title", title)
            .put("description", description)
            .put("color", colorHex)
            .toString()

        if (!queue.offer(item)) {
            queue.poll()
            queue.offer(item)
        }
        persistQueue()
        worker.execute { drainQueue() }
    }

    fun sendTestSync(webhookUrl: String): Pair<Boolean, String> {
        val cleanUrl = webhookUrl.trim()
        if (!isValidDiscordWebhook(cleanUrl)) {
            return false to "Enter a valid Discord webhook URL (https://discord.com/api/webhooks/...)"
        }
        return sendSync(
            cleanUrl,
            "Kenshi Cloner Webhook Connected",
            "Discord alerts for disconnects, rejoins, and session health are active.",
            0x10B981
        )
    }

    private fun drainQueue() {
        while (true) {
            val raw = queue.poll() ?: break
            runCatching {
                val obj = JSONObject(raw)
                val (ok, msg) = sendSync(
                    obj.getString("url"),
                    obj.getString("title"),
                    obj.getString("description"),
                    obj.optInt("color", 0x22D3EE)
                )
                if (!ok && msg.contains("429")) {
                    Thread.sleep(1500L)
                }
            }
            persistQueue()
        }
    }

    private fun persistQueue() {
        val f = queueFile ?: return
        runCatching {
            val arr = JSONArray()
            for (item in queue) arr.put(item)
            f.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    private fun sendSync(
        webhookUrl: String,
        title: String,
        description: String,
        colorInt: Int
    ): Pair<Boolean, String> {
        var conn: HttpURLConnection? = null
        return try {
            val embed = JSONObject()
                .put("title", title)
                .put("description", description)
                .put("color", colorInt)
                .put("footer", JSONObject().put("text", "Kenshi Cloner 2.0"))
            val payload = JSONObject()
                .put("username", "Kenshi Cloner")
                .put("embeds", JSONArray().put(embed))
                .toString()

            val url = URL(webhookUrl)
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "Kenshi-Webhook")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code == 429) {
                val retryAfterSec = conn.getHeaderField("Retry-After")?.toDoubleOrNull() ?: 1.5
                runCatching { Thread.sleep((retryAfterSec * 1000.0).toLong().coerceIn(500L, 10_000L)) }
                false to "Rate limited (429)"
            } else if (code in 200..299) {
                true to "Webhook sent ($code)"
            } else {
                false to "Discord returned HTTP $code"
            }
        } catch (t: Throwable) {
            false to (t.message ?: "Webhook failed")
        } finally {
            conn?.disconnect()
        }
    }
}
