package com.kenshi.multimanager.util

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class RobloxAuthResult(
    val valid: Boolean,
    val invalidCookie: Boolean = false,
    val userId: Long = 0L,
    val username: String = "",
    val displayName: String = "",
    val error: String = ""
)

object RobloxApiHelper {

    fun verifyCookie(cookie: String): RobloxAuthResult {
        if (!cookie.startsWith("_|WARNING:") || cookie.length < 40) {
            return RobloxAuthResult(valid = false, invalidCookie = true, error = "Invalid cookie format")
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://users.roblox.com/v1/users/authenticated")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                requestMethod = "GET"
                setRequestProperty("Cookie", ".ROBLOSECURITY=$cookie")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val code = conn.responseCode
            when (code) {
                200 -> {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val obj = JSONObject(body)
                    RobloxAuthResult(
                        valid = true,
                        userId = obj.optLong("id", 0L),
                        username = obj.optString("name", ""),
                        displayName = obj.optString("displayName", "")
                    )
                }
                401, 403 -> RobloxAuthResult(valid = false, invalidCookie = true, error = "Signed out ($code)")
                429 -> RobloxAuthResult(valid = false, invalidCookie = false, error = "Rate limited (429)")
                else -> RobloxAuthResult(valid = false, invalidCookie = false, error = "HTTP $code")
            }
        } catch (t: Throwable) {
            RobloxAuthResult(valid = false, invalidCookie = false, error = t.message ?: "Network error")
        } finally {
            conn?.disconnect()
        }
    }

    fun resolveGameTitle(rawLinkOrPlaceId: String): String {
        val trimmed = rawLinkOrPlaceId.trim()
        if (trimmed.isBlank()) return "Roblox Home"
        val parsed = RobloxLinkParser.parse(trimmed)
        val placeMatch = Regex("""(?:placeId=|/games/)(\d{5,})""").find(trimmed + " " + parsed.primaryUri)
        val placeId = placeMatch?.groupValues?.getOrNull(1) ?: return parsed.displaySummary

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://www.roblox.com/places/api-get-details?assetId=$placeId")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val name = JSONObject(body).optString("Name", "").trim()
                if (name.isNotBlank()) name else parsed.displaySummary
            } else {
                parsed.displaySummary
            }
        } catch (_: Throwable) {
            parsed.displaySummary
        } finally {
            conn?.disconnect()
        }
    }
}
