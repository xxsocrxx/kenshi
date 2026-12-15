package com.kenshi.multimanager.root

import java.util.concurrent.ConcurrentHashMap

enum class LogEventType {
    NONE,
    JOINED_GAME,
    TELEPORTING,
    DISCONNECTED
}

data class LogPollResult(
    val event: LogEventType,
    val reason: String = ""
)

/**
 * Read-only Roblox log tailer for clone/Lite packages.
 * Never modifies game APKs or injects into Roblox memory.
 * Ignores user/game script prints (`FLog::Output`) to avoid false disconnect triggers.
 */
object RobloxLogWatcher {

    private val lastPidMap = ConcurrentHashMap<String, Int>()
    private val lastLineMap = ConcurrentHashMap<String, String>()
    private val cachedLogFileMap = ConcurrentHashMap<String, String>()

    fun clearPackage(packageName: String, userId: Int = 0) {
        if (packageName.isBlank()) return
        val key = "${userId.coerceAtLeast(0)}:$packageName"
        lastPidMap.remove(key)
        lastLineMap.remove(key)
        cachedLogFileMap.remove(key)
    }

    fun pollLogEvent(packageName: String, pid: Int, userId: Int = 0): LogPollResult {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank() || pid <= 0) return LogPollResult(LogEventType.NONE)
        val uid = userId.coerceAtLeast(0)
        val key = "$uid:$safePkg"

        val prevPid = lastPidMap[key]
        if (prevPid != null && prevPid != pid) {
            lastLineMap.remove(key)
            cachedLogFileMap.remove(key)
        }
        lastPidMap[key] = pid

        val cachedPath = cachedLogFileMap[key].orEmpty().replace("'", "")
        val cmd = """
            LATEST="$cachedPath"
            if [ -n "${'$'}LATEST" ] && [ -f "${'$'}LATEST" ]; then
              echo "__LOGPATH__:${'$'}LATEST"
              tail -n 30 "${'$'}LATEST" 2>/dev/null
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
                tail -n 30 "${'$'}LATEST" 2>/dev/null
              else
                logcat -d -t 30 --pid=$pid 2>/dev/null
              fi
            fi
        """.trimIndent()

        val res = RootShell.exec(cmd, timeoutMs = 2500L)
        if (res.output.isBlank()) return LogPollResult(LogEventType.NONE)

        val rawLines = res.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val firstLine = rawLines.firstOrNull().orEmpty()
        if (firstLine.startsWith("__LOGPATH__:")) {
            val discovered = firstLine.removePrefix("__LOGPATH__:").trim()
            if (discovered.isNotEmpty()) cachedLogFileMap[key] = discovered
        }

        val lines = if (firstLine.startsWith("__LOGPATH__:")) rawLines.drop(1) else rawLines

        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val lower = line.lowercase()
            if (lower.contains("flog::output")) continue

            val matched: LogPollResult? = when {
                isDisconnectLine(lower) -> LogPollResult(LogEventType.DISCONNECTED, extractDisconnectReason(lower))
                isTeleportLine(lower) -> LogPollResult(LogEventType.TELEPORTING, "Teleporting")
                isJoinedLine(lower) -> LogPollResult(LogEventType.JOINED_GAME, "Joined game")
                else -> null
            }

            if (matched != null) {
                val lastSeen = lastLineMap[key]
                if (lastSeen == line) {
                    return LogPollResult(LogEventType.NONE)
                }
                lastLineMap[key] = line
                return matched
            }
        }
        return LogPollResult(LogEventType.NONE)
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
