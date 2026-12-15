package com.kenshi.multimanager.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Rolling privacy-safe session logger (rotates on app launch so bugs can be copied cleanly).
 * Redacts cookies and private share codes automatically.
 */
object SessionLogger {

    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var currentFile: File? = null
    private var previousFile: File? = null
    private var initialized = false

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val dir = File(context.filesDir, "session_logs").apply { mkdirs() }
            val cur = File(dir, "current.log")
            val prev = File(dir, "previous.log")
            if (cur.exists() && cur.length() > 0L) {
                runCatching { cur.copyTo(prev, overwrite = true) }
            }
            runCatching { cur.writeText("") }
            currentFile = cur
            previousFile = prev
            initialized = true
            log("SYS", "Kenshi v1.0 session log started")
        }
    }

    fun log(tag: String, message: String) {
        val safeMsg = redact(message)
        val ts = fmt.format(Date())
        val line = "[$ts] [$tag] $safeMsg\n"
        synchronized(lock) {
            val f = currentFile ?: return
            runCatching {
                if (f.length() > 200_000L) {
                    val tail = f.readLines().takeLast(200).joinToString("\n") + "\n"
                    f.writeText(tail)
                }
                f.appendText(line)
            }
        }
    }

    fun readCurrentRun(): String {
        synchronized(lock) {
            return runCatching { currentFile?.readText().orEmpty() }.getOrDefault("")
        }
    }

    fun hasPreviousRun(): Boolean {
        synchronized(lock) {
            return (previousFile?.length() ?: 0L) > 0L
        }
    }

    fun readPreviousRun(): String {
        synchronized(lock) {
            return runCatching { previousFile?.readText().orEmpty() }.getOrDefault("")
        }
    }

    private fun redact(input: String): String {
        return input
            .replace(Regex("""_\|WARNING:[^\s"']+"""), "[COOKIE_REDACTED]")
            .replace(Regex("""code=[A-Za-z0-9_-]{6,}"""), "code=[REDACTED]")
            .replace(Regex("""privateServerLinkCode=[A-Za-z0-9_-]{6,}"""), "privateServerLinkCode=[REDACTED]")
    }
}
