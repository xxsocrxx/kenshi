package com.kenshi.multimanager.data

import android.content.Context
import com.kenshi.multimanager.model.SavedAccount
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

class AccountRepository(context: Context) {

    private val prefs = context.getSharedPreferences("kenshi_v1_accounts", Context.MODE_PRIVATE)

    @Synchronized
    fun loadAccounts(): MutableList<SavedAccount> {
        val raw = prefs.getString("accounts_json", null) ?: return mutableListOf()
        if (raw.isBlank()) return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<SavedAccount>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val ck = obj.optString("cookie", "")
                if (ck.isBlank()) continue
                list.add(
                    SavedAccount(
                        id = obj.optString("id", "acc_${i + 1}"),
                        robloxUserId = obj.optLong("robloxUserId", 0L),
                        username = obj.optString("username", ""),
                        displayName = obj.optString("displayName", ""),
                        cookie = ck,
                        customGameLink = obj.optString("customGameLink", ""),
                        customGameName = obj.optString("customGameName", ""),
                        status = obj.optString("status", "Saved"),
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
            val obj = JSONObject()
            obj.put("id", a.id)
            obj.put("robloxUserId", a.robloxUserId)
            obj.put("username", a.username)
            obj.put("displayName", a.displayName)
            obj.put("cookie", a.cookie)
            obj.put("customGameLink", a.customGameLink)
            obj.put("customGameName", a.customGameName)
            obj.put("status", a.status)
            obj.put("lastCheckedMs", a.lastCheckedMs)
            arr.put(obj)
        }
        prefs.edit().putString("accounts_json", arr.toString()).apply()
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
        val updated = loadAccounts().filterNot { it.id == id }
        saveAccounts(updated)
    }

    companion object {
        private val COOKIE_REGEX = Regex("""_\|WARNING:-DO-NOT-SHARE[^\s"',;|}\]]{30,}""")

        fun cookieHash(cookie: String): String {
            if (cookie.isBlank()) return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(cookie.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }

        /**
         * Parses single or bulk cookies from raw text, user:cookie, user:pass:cookie, CSV, pipes, or JSON.
         * Returns distinct pairs of (optionalHintUsername, cleanCookie).
         */
        fun parseBulkCookies(rawText: String): List<Pair<String?, String>> {
            val seen = LinkedHashSet<String>()
            val out = mutableListOf<Pair<String?, String>>()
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
