package com.kenshi.multimanager.session

import top.niunaijun.blackbox.core.env.BEnvironment
import java.io.File

data class AutoExecScript(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val modifiedMs: Long
)

/**
 * Manages executor auto-execute script folders (e.g. Delta/Autoexecute) inside each
 * BlackBox virtual user's isolated external storage directory.
 */
object AutoExecuteManager {

    fun resolveFolder(userId: Int, relativeDir: String): File {
        val cleanRel = relativeDir.trim().trim('/').ifBlank { "Delta/Autoexecute" }
        val userExt = BEnvironment.getExternalUserDir(userId.coerceAtLeast(0))
        return File(userExt, cleanRel).apply {
            if (!exists()) mkdirs()
        }
    }

    fun listScripts(userId: Int, relativeDir: String): List<AutoExecScript> {
        val dir = resolveFolder(userId, relativeDir)
        val files = dir.listFiles { f -> f.isFile } ?: return emptyList()
        return files.sortedBy { it.name.lowercase() }.map {
            AutoExecScript(
                file = it,
                name = it.name,
                sizeBytes = it.length(),
                modifiedMs = it.lastModified()
            )
        }
    }

    fun saveScript(
        userId: Int,
        relativeDir: String,
        fileName: String,
        content: String
    ): Pair<Boolean, String> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return false to "Script content is empty"
        var cleanName = fileName.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (cleanName.isBlank()) cleanName = "script_${System.currentTimeMillis() % 10000}.lua"
        if (!cleanName.endsWith(".lua", ignoreCase = true) && !cleanName.endsWith(".txt", ignoreCase = true)) {
            cleanName = "$cleanName.lua"
        }
        return runCatching {
            val dir = resolveFolder(userId, relativeDir)
            val target = File(dir, cleanName)
            target.writeText(content, Charsets.UTF_8)
            true to "Saved ${target.name} (${trimmed.length} chars)"
        }.getOrElse { false to (it.message ?: "Write failed") }
    }

    fun deleteScript(script: AutoExecScript): Boolean {
        return runCatching { script.file.delete() }.getOrDefault(false)
    }

    fun clearAllForUser(userId: Int, relativeDir: String): Int {
        val dir = resolveFolder(userId, relativeDir)
        var removed = 0
        dir.listFiles { f -> f.isFile }?.forEach {
            if (it.delete()) removed++
        }
        return removed
    }
}
