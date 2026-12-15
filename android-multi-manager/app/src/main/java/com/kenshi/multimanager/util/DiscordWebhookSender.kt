package com.kenshi.multimanager.util

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object DiscordWebhookSender {

    private val executor = Executors.newSingleThreadExecutor()

    fun sendEventAsync(
        webhookUrl: String,
        title: String,
        description: String,
        colorHex: Int = 0x06B6D4
    ) {
        val cleanUrl = webhookUrl.trim()
        if (!cleanUrl.startsWith("https://discord.com/api/webhooks/") &&
            !cleanUrl.startsWith("https://discordapp.com/api/webhooks/")
        ) {
            return
        }
        executor.execute {
            sendSync(cleanUrl, title, description, colorHex)
        }
    }

    fun sendTestSync(webhookUrl: String): Pair<Boolean, String> {
        val cleanUrl = webhookUrl.trim()
        if (!cleanUrl.startsWith("https://discord.com/api/webhooks/") &&
            !cleanUrl.startsWith("https://discordapp.com/api/webhooks/")
        ) {
            return false to "Enter a valid Discord webhook URL"
        }
        return sendSync(
            cleanUrl,
            "Kenshi Webhook Connected",
            "Discord notifications for disconnects, rejoins, and session status are active.",
            0x10B981
        )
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
                .put("footer", JSONObject().put("text", "Kenshi v1.0"))
            val payload = JSONObject()
                .put("username", "Kenshi AFK Manager")
                .put("embeds", JSONArray().put(embed))
                .toString()

            val url = URL(webhookUrl)
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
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
