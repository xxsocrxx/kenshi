package com.kenshi.multimanager.session

import com.kenshi.multimanager.root.LogEventType
import com.kenshi.multimanager.root.LogPollResult
import com.kenshi.multimanager.root.RootShell
import top.niunaijun.blackbox.core.env.BEnvironment
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Triple-source Roblox state & event parser modeled after Bagian 5.1:
 * 1) Virtualized sandbox `.log` files in BEnvironment (`files/appData/logs/*.log`)
 * 2) In-process / Root logcat stream filtered to Roblox tags
 * 3) Anti-false-positive teleport verification on `.log` files for Roblox 2.750+
 */
object RobloxStateParser {

    private val lastPidMap = ConcurrentHashMap<String, Int>()
    private val lastLineMap = ConcurrentHashMap<String, String>()
    private val lastTeleportOrJoinMs = ConcurrentHashMap<String, Long>()
    private val lastPlaceIdMap = ConcurrentHashMap<String, String>()
    private val serverAnsweredAtMs = ConcurrentHashMap<String, Long>()

    private val PLACE_CALLBACK_REGEX = Regex("""gameLoadedCallback\(\)\s+(\d+)""", RegexOption.IGNORE_CASE)
    private val PLACE_ID_REGEX = Regex("""(?:placeId[=: ]+|Joining place |gameId=\d+.*placeId=)(\d{5,})""", RegexOption.IGNORE_CASE)

    private val ERROR_DISCONNECT_REGEX = Regex(
        """(?<!HTTP )Error Code: ?(2\d\d|7[67]\d)|You (?:were|have been) kicked|Teleport failed|Failed to connect to server at|Connection attempt failed|ID_CONNECTION_ATTEMPT_FAILED|Failed to connect to the (?:experience|game)|No response from server""",
        RegexOption.IGNORE_CASE
    )
    private val NETWORK_FLOG_REGEX = Regex(
        """\[D?FLog::(?:Network|NetworkClient|RbxTransport\w*)\].*(?:fail|timed out|refused|lost|error|unreachable)""",
        RegexOption.IGNORE_CASE
    )
    private val SERVER_ACCEPT_REGEX = Regex(
        """(?:Connection accepted|NetworkClient:connect|Joining game|ServerId|RakNet.*connect)""",
        RegexOption.IGNORE_CASE
    )
    private val UPDATE_REQ_REGEX = Regex(
        """(?:canStartGame\s*=\s*false:\s*Upgrade required|client is out of date|Error Code:\s*280|ErrorCode:\s*280)""",
        RegexOption.IGNORE_CASE
    )
    private val AUTH_EXPIRED_REGEX = Regex(
        """navigateToMainScreen:\s*IsLoggedIn\s*=\s*false""",
        RegexOption.IGNORE_CASE
    )

    fun clearSlot(userId: Int, packageName: String) {
        val key = "$userId:$packageName"
        lastPidMap.remove(key)
        lastLineMap.remove(key)
        lastTeleportOrJoinMs.remove(key)
        lastPlaceIdMap.remove(key)
        serverAnsweredAtMs.remove(key)
    }

    fun getLastPlaceId(userId: Int, packageName: String): String =
        lastPlaceIdMap["$userId:$packageName"].orEmpty()

    fun poll(packageName: String, userId: Int, pid: Int, hasRoot: Boolean): LogPollResult {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank()) return LogPollResult(LogEventType.NONE)

        val key = "$userId:$safePkg"
        val prevPid = lastPidMap[key]
        if (pid > 0 && prevPid != null && prevPid != pid) {
            lastLineMap.remove(key)
            lastTeleportOrJoinMs.remove(key)
            serverAnsweredAtMs.remove(key)
        }
        if (pid > 0) lastPidMap[key] = pid

        val lines = readRecentLogLines(safePkg, userId, pid, hasRoot)
        if (lines.isEmpty()) {
            return LogPollResult(LogEventType.NONE, placeId = lastPlaceIdMap[key].orEmpty())
        }

        val now = System.currentTimeMillis()
        var discoveredPlaceId = lastPlaceIdMap[key].orEmpty()

        for (line in lines) {
            val cb = PLACE_CALLBACK_REGEX.find(line)
            if (cb != null) {
                val p = cb.groupValues[1]
                if (p != "0" && p.length >= 5) {
                    discoveredPlaceId = p
                    lastPlaceIdMap[key] = p
                }
            }
            val pm = PLACE_ID_REGEX.find(line)
            if (pm != null) {
                val p = pm.groupValues[1]
                if (p != "0" && p.length >= 5) {
                    discoveredPlaceId = p
                    lastPlaceIdMap[key] = p
                }
            }
            if (SERVER_ACCEPT_REGEX.containsMatchIn(line) && !serverAnsweredAtMs.containsKey(key)) {
                serverAnsweredAtMs[key] = now
            }
        }

        val tpGraceActive = (now - (lastTeleportOrJoinMs[key] ?: 0L)) < 22_000L

        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val lower = line.lowercase()
            if (lower.contains("flog::output")) continue

            val matched: LogPollResult? = when {
                UPDATE_REQ_REGEX.containsMatchIn(line) -> {
                    LogPollResult(LogEventType.UPDATE_REQUIRED, "Update Roblox", discoveredPlaceId)
                }
                AUTH_EXPIRED_REGEX.containsMatchIn(line) -> {
                    LogPollResult(LogEventType.DISCONNECTED, "Signed out", discoveredPlaceId)
                }
                isDisconnectCandidate(line, lower) -> {
                    val explicit = hasExplicitDisconnectCode(lower)
                    if (tpGraceActive && !explicit) {
                        // Roblox 2.750+ closes the previous server shortly after teleport handoff.
                        null
                    } else {
                        LogPollResult(LogEventType.DISCONNECTED, extractDisconnectReason(lower), discoveredPlaceId)
                    }
                }
                isTeleportLine(lower) -> {
                    lastTeleportOrJoinMs[key] = now
                    LogPollResult(LogEventType.TELEPORTING, "Teleporting", discoveredPlaceId)
                }
                PLACE_CALLBACK_REGEX.containsMatchIn(line) || isJoinedLine(lower) -> {
                    lastTeleportOrJoinMs[key] = now
                    LogPollResult(LogEventType.JOINED_GAME, "In game", discoveredPlaceId)
                }
                else -> null
            }

            if (matched != null) {
                val prevSeen = lastLineMap[key]
                if (prevSeen == line) {
                    // Check 8-second fallback if server answered without explicit joined line
                    val srvAt = serverAnsweredAtMs[key] ?: 0L
                    if (srvAt > 0L && (now - srvAt) >= 8000L && prevPid == pid) {
                        return LogPollResult(LogEventType.NONE, placeId = discoveredPlaceId)
                    }
                    return LogPollResult(LogEventType.NONE, placeId = discoveredPlaceId)
                }
                lastLineMap[key] = line
                return matched
            }
        }

        // 8-second fallback after server answered
        val srvAt = serverAnsweredAtMs[key] ?: 0L
        if (srvAt > 0L && (now - srvAt) >= 8000L && lastLineMap[key].isNullOrEmpty()) {
            lastTeleportOrJoinMs[key] = now
            return LogPollResult(LogEventType.JOINED_GAME, "In game", discoveredPlaceId)
        }

        return LogPollResult(LogEventType.NONE, placeId = discoveredPlaceId)
    }

    private fun readRecentLogLines(pkg: String, userId: Int, pid: Int, hasRoot: Boolean): List<String> {
        val out = ArrayList<String>(48)

        // Source 1: Direct BlackBox sandbox logs (zero root overhead)
        val candidates = listOfNotNull(
            runCatching { File(BEnvironment.getDataFilesDir(pkg, userId), "appData/logs") }.getOrNull(),
            runCatching { File(BEnvironment.getExternalDataDir(pkg, userId), "files/appData/logs") }.getOrNull(),
            runCatching { File(BEnvironment.getDataDir(pkg, userId), "files/appData/logs") }.getOrNull()
        )
        var latestFile: File? = null
        for (dir in candidates) {
            if (!dir.isDirectory) continue
            val newest = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
                ?.maxByOrNull { it.lastModified() }
            if (newest != null && (latestFile == null || newest.lastModified() > latestFile.lastModified())) {
                latestFile = newest
            }
        }
        if (latestFile != null) {
            runCatching {
                val tail = latestFile.readLines(Charsets.UTF_8).takeLast(45)
                out.addAll(tail.map { it.trim() }.filter { it.isNotEmpty() })
            }
        }

        // Source 2: /proc/<pid>/fd fallback if an executor unlinked files, or filtered logcat
        if (out.isEmpty()) {
            val tagFilter = "Roblox:I ExperienceSession:I GameManager:I rbx.game.callback:I rbx.main:I *:S"
            val cmd = if (pid > 0) {
                "logcat -v threadtime -t 40 --pid=$pid $tagFilter 2>/dev/null"
            } else {
                "logcat -v threadtime -t 40 $tagFilter 2>/dev/null"
            }
            val raw = if (hasRoot) {
                RootShell.exec(cmd, timeoutMs = 1500L).output
            } else {
                runCatching {
                    val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
                    p.inputStream.bufferedReader().use { it.readText() }
                }.getOrDefault("")
            }
            if (raw.isNotBlank()) {
                out.addAll(raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() })
            }
        }

        return out
    }

    private fun isDisconnectCandidate(line: String, lower: String): Boolean {
        if (ERROR_DISCONNECT_REGEX.containsMatchIn(line)) return true
        if (NETWORK_FLOG_REGEX.containsMatchIn(line)) return true
        return lower.contains("connection lost") ||
            lower.contains("disconnected from server") ||
            lower.contains("same account launched") ||
            lower.contains("id=17") ||
            lower.contains("errorcode: 277") ||
            lower.contains("errorcode: 278") ||
            lower.contains("errorcode: 279") ||
            lower.contains("errorcode: 267") ||
            lower.contains("errorcode: 256") ||
            (lower.contains("signalr") && lower.contains("disconnected"))
    }

    private fun hasExplicitDisconnectCode(lower: String): Boolean {
        return lower.contains("277") ||
            lower.contains("278") ||
            lower.contains("279") ||
            lower.contains("267") ||
            lower.contains("256") ||
            lower.contains("same account") ||
            lower.contains("kicked")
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
            lower.contains("278") -> "Disconnected (278)"
            lower.contains("277") || lower.contains("connection lost") -> "Disconnected (277)"
            lower.contains("279") -> "Disconnected (279)"
            lower.contains("267") || lower.contains("kicked") -> "Kicked (267)"
            lower.contains("256") -> "Shutdown (256)"
            lower.contains("same account") -> "Same Account"
            else -> "Disconnected"
        }
    }
}
