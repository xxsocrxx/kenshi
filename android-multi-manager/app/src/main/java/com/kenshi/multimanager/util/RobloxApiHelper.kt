package com.kenshi.multimanager.util

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class RobloxAuthResult(
    val valid: Boolean,
    val invalidCookie: Boolean = false,
    val userId: Long = 0L,
    val username: String = "",
    val displayName: String = "",
    val avatarUrl: String = "",
    val error: String = ""
)

data class RobloxPresenceResult(
    val userId: Long,
    val presenceType: Int, // 0=Offline, 1=Online, 2=InGame, 3=InStudio
    val lastLocation: String = "",
    val placeId: Long = 0L,
    val rootPlaceId: Long = 0L,
    val gameId: String = ""
) {
    val isInGame: Boolean get() = presenceType == 2
}

object RobloxApiHelper {

    fun verifyCookie(cookie: String): RobloxAuthResult {
        if (!cookie.startsWith("_|WARNING:") || cookie.length < 40) {
            return RobloxAuthResult(valid = false, invalidCookie = true, error = "Invalid cookie format")
        }
        // Retry once to avoid false "Signed out" on transient responses (matching Bagian 3 C4).
        var lastErr = ""
        for (attempt in 1..2) {
            val res = verifyCookieSingle(cookie)
            if (res.valid) {
                val avatar = if (res.userId > 0L) fetchAvatarHeadshotUrl(res.userId) else ""
                return res.copy(avatarUrl = avatar)
            }
            if (!res.invalidCookie) {
                return res
            }
            lastErr = res.error
            if (attempt == 1) runCatching { Thread.sleep(350L) }
        }
        return RobloxAuthResult(valid = false, invalidCookie = true, error = lastErr)
    }

    private fun verifyCookieSingle(cookie: String): RobloxAuthResult {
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

    fun fetchAvatarHeadshotUrl(userId: Long): String {
        if (userId <= 0L) return ""
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://thumbnails.roblox.com/v1/users/avatar-headshot?userIds=$userId&size=150x150&format=Png&isCircular=false")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode == 200) {
                val obj = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val arr = obj.optJSONArray("data")
                arr?.optJSONObject(0)?.optString("imageUrl", "").orEmpty()
            } else ""
        } catch (_: Throwable) {
            ""
        } finally {
            conn?.disconnect()
        }
    }

    fun fetchPresence(userIds: List<Long>, cookie: String? = null): Map<Long, RobloxPresenceResult> {
        val clean = userIds.filter { it > 0L }.distinct()
        if (clean.isEmpty()) return emptyMap()
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().put("userIds", JSONArray(clean)).toString()
            val url = URL("https://presence.roblox.com/v1/presence/users")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                if (!cookie.isNullOrBlank()) {
                    setRequestProperty("Cookie", ".ROBLOSECURITY=$cookie")
                }
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) return emptyMap()
            val root = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val arr = root.optJSONArray("userPresences") ?: return emptyMap()
            val out = HashMap<Long, RobloxPresenceResult>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val uid = p.optLong("userId", 0L)
                if (uid > 0L) {
                    out[uid] = RobloxPresenceResult(
                        userId = uid,
                        presenceType = p.optInt("userPresenceType", 0),
                        lastLocation = p.optString("lastLocation", ""),
                        placeId = p.optLong("placeId", 0L),
                        rootPlaceId = p.optLong("rootPlaceId", 0L),
                        gameId = p.optString("gameId", "")
                    )
                }
            }
            out
        } catch (_: Throwable) {
            emptyMap()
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

        // 1. Try universes + games API
        runCatching {
            val uniUrl = URL("https://apis.roblox.com/universes/v1/places/$placeId/universe")
            val uniConn = (uniUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
            }
            if (uniConn.responseCode == 200) {
                val universeId = JSONObject(uniConn.inputStream.bufferedReader().use { it.readText() }).optLong("universeId", 0L)
                uniConn.disconnect()
                if (universeId > 0L) {
                    val gUrl = URL("https://games.roblox.com/v1/games?universeIds=$universeId")
                    val gConn = (gUrl.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4500
                        readTimeout = 4500
                    }
                    if (gConn.responseCode == 200) {
                        val arr = JSONObject(gConn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("data")
                        val name = arr?.optJSONObject(0)?.optString("name", "").orEmpty().trim()
                        gConn.disconnect()
                        if (name.isNotBlank()) return name
                    }
                    gConn.disconnect()
                }
            } else {
                uniConn.disconnect()
            }
        }

        // 2. Fallback to economy asset details
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://economy.roblox.com/v2/assets/$placeId/details")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode == 200) {
                val name = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("Name", "").trim()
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
