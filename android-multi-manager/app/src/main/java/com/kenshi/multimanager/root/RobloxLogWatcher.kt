package com.kenshi.multimanager.root

import java.util.concurrent.ConcurrentHashMap

enum class LogEventType {
    NONE,
    JOINED_GAME,
    TELEPORTING,
    DISCONNECTED,
    UPDATE_REQUIRED
}

data class LogPollResult(
    val event: LogEventType,
    val reason: String = "",
    val placeId: String = ""
)

/**
 * Read-only Roblox log tailer supporting Roblox 2.750+ teleport grace windows and placeId tracking.
 * Never modifies game APKs or injects into Roblox memory.
 * Ignores user/game script prints (`FLog::Output`) to avoid false disconnect triggers.
 */
object RobloxLogWatcher {

    private val lastPidMap = ConcurrentHashMap<String, Int>()
    private val lastLineMap = ConcurrentHashMap<String, String>()
    private val cachedLogFileMap = ConcurrentHashMap<String, String>()
    private val lastTeleportOrJoinMs = ConcurrentHashMap<String, Long>()
    private val lastPlaceIdMap = ConcurrentHashMap<String, String>()

    private val PLACE_ID_REGEX = Regex("""(?:placeId[=: ]+|Joining place |gameId=\d+.*placeId=)(\d{5,})""", RegexOption.IGNORE_CASE)

    fun clearPackage(packageName: String, userId: Int = 0) {
        if (packageName.isBlank()) return
        val key = "${userId.coerceAtLeast(0)}:$packageName"
        lastPidMap.remove(key)
        lastLineMap.remove(key)
        cachedLogFileMap.remove(key)
        lastTeleportOrJoinMs.remove(key)
        lastPlaceIdMap.remove(key)
    }

    fun getLastPlaceId(packageName: String, userId: Int = 0): String =
        lastPlaceIdMap["${userId.coerceAtLeast(0)}:$packageName"].orEmpty()

    fun pollLogEvent(packageName: String, pid: Int, userId: Int = 0): LogPollResult {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank() || pid <= 0) return LogPollResult(LogEventType.NONE)
        val uid = userId.coerceAtLeast(0)
        val key = "$uid:$safePkg"

        val prevPid = lastPidMap[key]
        if (prevPid != null && prevPid != pid) {
            lastLineMap.remove(key)
            cachedLogFileMap.remove(key)
            lastTeleportOrJoinMs.remove(key)
        }
        lastPidMap[key] = pid

        val cachedPath = cachedLogFileMap[key].orEmpty().replace("'", "")
        val cmd = """
            LATEST="$cachedPath"
            if [ -n "${'$'}LATEST" ] && [ -f "${'$'}LATEST" ]; then
              echo "__LOGPATH__:${'$'}LATEST"
              tail -n 35 "${'$'}LATEST" 2>/dev/null
            else
              LATEST=""
              for d in "/data/user/$uid/$safePkg/files/appData/logs" "/data/data/$safePkg/files/appData/logs"; do
                if [ -d "${'$'}d" ]; then
                  F=${'$'}(ls -t "${'$'}d"/*.log 2>/dev/null | head -n 1)
                  if [ -n "${'$'}F" ]; then
                    LATEST="${'$'}F"
                    break
                  fi
                fi
              done
              if [ -n "${'$'}LATEST" ]; then
                echo "__LOGPATH__:${'$'}LATEST"
                tail -n 35 "${'$'}LATEST" 2>/dev/null
              else
                logcat -d -t 35 --pid=$pid 2>/dev/null
              fi
            fi
        """.trimIndent()

        val res = RootShell.exec(cmd, timeoutMs = 2500L)
        if (res.output.isBlank()) return LogPollResult(LogEventType.NONE, placeId = lastPlaceIdMap[key].orEmpty())

        val rawLines = res.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val firstLine = rawLines.firstOrNull().orEmpty()
        if (firstLine.startsWith("__LOGPATH__:")) {
            val discovered = firstLine.removePrefix("__LOGPATH__:").trim()
            if (discovered.isNotEmpty()) cachedLogFileMap[key] = discovered
        }

        val lines = if (firstLine.startsWith("__LOGPATH__:")) rawLines.drop(1) else rawLines
        val now = System.currentTimeMillis()
        var discoveredPlaceId = lastPlaceIdMap[key].orEmpty()

        for (line in lines) {
            val pm = PLACE_ID_REGEX.find(line)
            if (pm != null) {
                val pVal = pm.groupValues[1]
                if (pVal != "0" && pVal.length >= 5) {
                    discoveredPlaceId = pVal
                    lastPlaceIdMap[key] = pVal
                }
            }
        }

        val tpGraceActive = (now - (lastTeleportOrJoinMs[key] ?: 0L)) < 22_000L

        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val lower = line.lowercase()
            if (lower.contains("flog::output")) continue

            val matched: LogPollResult? = when {
                isUpdateRequiredLine(lower) -> {
                    LogPollResult(LogEventType.UPDATE_REQUIRED, "Update Roblox", discoveredPlaceId)
                }
                isDisconnectLine(lower) -> {
                    val explicitErrorCode = hasExplicitDisconnectCode(lower)
                    // During Roblox 2.750+ server-to-server teleport handoff, the old server closes with
                    // generic "connection lost"/"signalr disconnected" right after joining the new one.
                    if (tpGraceActive && !explicitErrorCode) {
                        null
                    } else {
                        LogPollResult(LogEventType.DISCONNECTED, extractDisconnectReason(lower), discoveredPlaceId)
                    }
                }
                isTeleportLine(lower) -> {
                    lastTeleportOrJoinMs[key] = now
                    LogPollResult(LogEventType.TELEPORTING, "Teleporting", discoveredPlaceId)
                }
                isJoinedLine(lower) -> {
                    lastTeleportOrJoinMs[key] = now
                    LogPollResult(LogEventType.JOINED_GAME, "In game", discoveredPlaceId)
                }
                else -> null
            }

            if (matched != null) {
                val lastSeen = lastLineMap[key]
                if (lastSeen == line) {
                    return LogPollResult(LogEventType.NONE, placeId = discoveredPlaceId)
                }
                lastLineMap[key] = line
                return matched
            }
        }
        return LogPollResult(LogEventType.NONE, placeId = discoveredPlaceId)
    }

    private fun isUpdateRequiredLine(lower: String): Boolean {
        return lower.contains("upgrade required") ||
            lower.contains("client is out of date") ||
            lower.contains("errorcode: 280") ||
            lower.contains("error code: 280")
    }

    private fun hasExplicitDisconnectCode(lower: String): Boolean {
        return lower.contains("277") ||
            lower.contains("278") ||
            lower.contains("279") ||
            lower.contains("267") ||
            lower.contains("256") ||
            lower.contains("same account") ||
            lower.contains("you were kicked")
    }

    private fun isDisconnectLine(lower: String): Boolean {
        return lower.contains("connection lost") ||
            lower.contains("disconnected from server") ||
            lower.contains("same account launched") ||
            lower.contains("you were kicked") ||
            lower.contains("id=17") ||
            lower.contains("errorcode: 277") ||
            lower.contains("errorcode: 278") ||
            lower.contains("errorcode: 279") ||
            lower.contains("errorcode: 267") ||
            lower.contains("errorcode: 256") ||
            lower.contains("reason: 277") ||
            lower.contains("reason: 278") ||
            lower.contains("error code: 277") ||
            lower.contains("error code: 278") ||
            lower.contains("error code: 279") ||
            lower.contains("error code: 267") ||
            (lower.contains("signalr") && lower.contains("disconnected"))
    }

    private fun isTeleportLine(lower: String): Boolean {
        return lower.contains("teleport initiated") ||
            lower.contains("preparing to teleport") ||
            lower.contains("teleportservice")
    }

    private fun isJoinedLine(lower: String): Boolean {
        return lower.contains("report game_join") ||
            lower.contains("connection accepted") ||
            lower.contains("networkclient:connect") ||
            lower.contains("joined game") ||
            lower.contains("gamejoinloadtime") ||
            lower.contains("time to enter game") ||
            lower.contains("localplayer added") ||
            lower.contains("notifyserverhasinitialized")
    }

    private fun extractDisconnectReason(lower: String): String {
        return when {
            lower.contains("278") -> "Idle Kick (278)"
            lower.contains("277") || lower.contains("connection lost") -> "Lost Conn (277)"
            lower.contains("279") -> "Failed Join (279)"
            lower.contains("267") || lower.contains("kicked") -> "Kicked (267)"
            lower.contains("256") -> "Shutdown (256)"
            lower.contains("same account") -> "Same Account"
            else -> "Disconnected"
        }
    }
}
