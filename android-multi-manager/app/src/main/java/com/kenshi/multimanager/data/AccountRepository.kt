package com.kenshi.multimanager.data

import android.content.Context
import com.kenshi.multimanager.model.SavedAccount
import com.kenshi.multimanager.vault.CryptoVault
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class AccountRepository(context: Context) {

    private val appCtx = context.applicationContext
    private val configFile = File(File(appCtx.filesDir, "config").apply { mkdirs() }, "accounts.json")
    private val legacyPrefs = appCtx.getSharedPreferences("kenshi_v1_accounts", Context.MODE_PRIVATE)

    @Synchronized
    fun loadAccounts(): MutableList<SavedAccount> {
        val raw = when {
            configFile.exists() -> runCatching { configFile.readText(Charsets.UTF_8) }.getOrNull()
            legacyPrefs.contains("accounts_json") -> legacyPrefs.getString("accounts_json", null)
            else -> null
        } ?: return mutableListOf()

        if (raw.isBlank()) return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<SavedAccount>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("id", "acc_${i + 1}")
                val ck = CryptoVault.readAccountCookie(appCtx, id)
                    ?.takeIf { it.isNotBlank() }
                    ?: obj.optString("cookie", "")
                if (ck.isBlank()) continue
                list.add(
                    SavedAccount(
                        id = id,
                        robloxUserId = obj.optLong("robloxUserId", 0L),
                        username = obj.optString("username", ""),
                        displayName = obj.optString("displayName", ""),
                        cookie = ck,
                        avatarUrl = obj.optString("avatarUrl", ""),
                        customGameLink = obj.optString("customGameLink", ""),
                        customGameName = obj.optString("customGameName", ""),
                        status = obj.optString("status", "Saved"),
                        presenceText = obj.optString("presenceText", ""),
                        presencePlaceId = obj.optString("presencePlaceId", ""),
                        lastCheckedMs = obj.optLong("lastCheckedMs", 0L)
                    )
                )
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun saveAccounts(accounts: List<SavedAccount>) {
        val arr = JSONArray()
        for (a in accounts) {
            CryptoVault.saveAccountCookie(appCtx, a.id, a.cookie)
            val obj = JSONObject()
            obj.put("id", a.id)
            obj.put("robloxUserId", a.robloxUserId)
            obj.put("username", a.username)
            obj.put("displayName", a.displayName)
            obj.put("avatarUrl", a.avatarUrl)
            obj.put("customGameLink", a.customGameLink)
            obj.put("customGameName", a.customGameName)
            obj.put("status", a.status)
            obj.put("presenceText", a.presenceText)
            obj.put("presencePlaceId", a.presencePlaceId)
            obj.put("lastCheckedMs", a.lastCheckedMs)
            arr.put(obj)
        }
        val tmp = File(configFile.parentFile, "accounts.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    @Synchronized
    fun upsertAccount(account: SavedAccount): SavedAccount {
        val list = loadAccounts()
        val existingIdx = list.indexOfFirst {
            it.id == account.id ||
                (account.robloxUserId > 0L && it.robloxUserId == account.robloxUserId) ||
                it.cookie == account.cookie
        }
        if (existingIdx >= 0) {
            val old = list[existingIdx]
            val merged = account.copy(
                id = old.id,
                avatarUrl = account.avatarUrl.ifBlank { old.avatarUrl },
                customGameLink = account.customGameLink.ifBlank { old.customGameLink },
                customGameName = account.customGameName.ifBlank { old.customGameName }
            )
            list[existingIdx] = merged
            saveAccounts(list)
            return merged
        }
        list.add(account)
        saveAccounts(list)
        return account
    }

    @Synchronized
    fun removeAccount(id: String) {
        CryptoVault.removeAccountCookie(appCtx, id)
        val updated = loadAccounts().filterNot { it.id == id }
        saveAccounts(updated)
    }

    companion object {
        private val COOKIE_REGEX = Regex("""_\|WARNING:-DO-NOT-SHARE[^\s"',;|}\]]{30,}""")

        fun cookieHash(cookie: String): String = CryptoVault.sha256Short(cookie)

        /**
         * Parses raw lines, user:cookie, user:pass:cookie, pipe/csv/semicolon delimiters,
         * Night Manager JSON, and Midnight JSON exports.
         */
        fun parseBulkCookies(rawText: String): List<Pair<String?, String>> {
            val seen = LinkedHashSet<String>()
            val out = mutableListOf<Pair<String?, String>>()
            val trimmed = rawText.trim()

            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                runCatching {
                    val arr = if (trimmed.startsWith("[")) {
                        JSONArray(trimmed)
                    } else {
                        val root = JSONObject(trimmed)
                        root.optJSONArray("accounts") ?: JSONArray().put(root)
                    }
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val ck = item.optString("cookie", "")
                            .ifBlank { item.optString(".ROBLOSECURITY", "") }
                            .ifBlank { item.optString("Cookie", "") }
                            .trim()
                        val m = COOKIE_REGEX.find(ck) ?: continue
                        val cleanCk = m.value.trim()
                        if (seen.add(cleanCk)) {
                            val hint = item.optString("username", "")
                                .ifBlank { item.optString("name", "") }
                                .ifBlank { item.optString("user", "") }
                                .trim().ifBlank { null }
                            out.add(hint to cleanCk)
                        }
                    }
                }
            }

            val lines = rawText.split(Regex("[\r\n]+"))
            for (rawLine in lines) {
                val matches = COOKIE_REGEX.findAll(rawLine).toList()
                for (m in matches) {
                    val ck = m.value.trim()
                    if (seen.add(ck)) {
                        val prefix = rawLine.substring(0, m.range.first).trim()
                        var hintUser: String? = null
                        if (prefix.isNotEmpty() && !prefix.contains("{") && !prefix.contains("[")) {
                            val parts = prefix.trimEnd(':', '|', ',', ';').split(':', '|', ',', ';')
                            val candidate = parts.firstOrNull()?.trim()?.trim('"', '\'')
                            if (!candidate.isNullOrBlank() && candidate.length in 3..24 && candidate.all { it.isLetterOrDigit() || it == '_' }) {
                                hintUser = candidate
                            }
                        }
                        out.add(hintUser to ck)
                    }
                }
            }
            return out
        }

        fun newId(): String = "acc_${UUID.randomUUID().toString().take(8)}"
    }
}
