package com.kenshi.multimanager.util

import android.net.Uri

data class ParsedRobloxTarget(
    val primaryUri: String,
    val fallbackHttpsUri: String?,
    val displaySummary: String
)

object RobloxLinkParser {

    private val PLACE_ID_PATH_REGEX = Regex("""/games/(\d+)""")
    private val DIGITS_ONLY_REGEX = Regex("""^\d+$""")

    fun parse(rawInput: String?): ParsedRobloxTarget {
        val trimmed = rawInput?.trim().orEmpty()
        if (trimmed.isBlank()) {
            return ParsedRobloxTarget(
                primaryUri = "roblox://navigation/home",
                fallbackHttpsUri = null,
                displaySummary = "Roblox Home"
            )
        }

        if (DIGITS_ONLY_REGEX.matches(trimmed)) {
            return ParsedRobloxTarget(
                primaryUri = "roblox://experiences/start?placeId=$trimmed",
                fallbackHttpsUri = null,
                displaySummary = "Place $trimmed"
            )
        }

        if (trimmed.startsWith("roblox://", ignoreCase = true)) {
            return ParsedRobloxTarget(
                primaryUri = trimmed,
                fallbackHttpsUri = null,
                displaySummary = "Deep Link"
            )
        }

        val normalizedUrl = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else if (trimmed.contains("roblox.com", ignoreCase = true)) {
            "https://$trimmed"
        } else {
            return ParsedRobloxTarget(
                primaryUri = trimmed,
                fallbackHttpsUri = null,
                displaySummary = "Custom Target"
            )
        }

        val uri = runCatching { Uri.parse(normalizedUrl) }.getOrNull()
        val path = uri?.path.orEmpty()

        // 1. Modern Private Server Share URL: https://www.roblox.com/share?code=xxx&type=Server
        val shareCode = runCatching { uri?.getQueryParameter("code") }.getOrNull()
        if (!shareCode.isNullOrBlank() && (path.contains("/share", ignoreCase = true) ||
                normalizedUrl.contains("share?code=", ignoreCase = true) ||
                normalizedUrl.contains("share-links", ignoreCase = true))
        ) {
            val type = runCatching { uri?.getQueryParameter("type") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: "Server"
            return ParsedRobloxTarget(
                primaryUri = "roblox://navigation/share_links?code=$shareCode&type=$type",
                fallbackHttpsUri = normalizedUrl,
                displaySummary = "Private Share (${shareCode.take(8)}…)"
            )
        }

        // 2. Classic VIP / Private Server URL: https://www.roblox.com/games/<placeId>/...?privateServerLinkCode=xxx
        val placeMatch = PLACE_ID_PATH_REGEX.find(path)
        val placeId = placeMatch?.groupValues?.getOrNull(1)
        val vipCode = runCatching {
            uri?.getQueryParameter("privateServerLinkCode")
                ?: uri?.getQueryParameter("linkCode")
        }.getOrNull()

        if (!placeId.isNullOrBlank() && !vipCode.isNullOrBlank()) {
            return ParsedRobloxTarget(
                primaryUri = "roblox://experiences/start?placeId=$placeId&linkCode=$vipCode",
                fallbackHttpsUri = normalizedUrl,
                displaySummary = "VIP Server ($placeId)"
            )
        }

        // 3. Standard game URL: https://www.roblox.com/games/<placeId>/...
        if (!placeId.isNullOrBlank()) {
            return ParsedRobloxTarget(
                primaryUri = "roblox://experiences/start?placeId=$placeId",
                fallbackHttpsUri = normalizedUrl,
                displaySummary = "Place $placeId"
            )
        }

        return ParsedRobloxTarget(
            primaryUri = normalizedUrl,
            fallbackHttpsUri = null,
            displaySummary = "Web URL"
        )
    }
}
