package com.kenshi.multimanager.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.kenshi.multimanager.MainActivity
import com.kenshi.multimanager.data.AccountRepository
import com.kenshi.multimanager.model.SavedAccount
import com.kenshi.multimanager.util.RobloxApiHelper
import java.net.URL

class AccountsTab(
    private val host: MainActivity,
    private val core: KenshiCore,
    private val kit: UiKit
) {

    private lateinit var listBox: LinearLayout
    private val avatarCache = LruCache<String, Bitmap>(32)

    fun build(): View {
        val col = kit.vbox()
        col.setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(16))
        col.addView(kit.title("Accounts"))
        col.addView(kit.muted("Stored encrypted on this device only. Each account can farm its own game.", 12f).apply {
            setPadding(0, kit.dp(4), 0, kit.dp(12))
        })

        val row1 = kit.hbox()
        row1.addView(kit.button("Browser login", 0) { host.openBrowserLogin() }, kit.lp(0, kit.wrap(), 1f))
        row1.addView(kit.button("Paste cookie", 1) { showPasteCookie() }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        col.addView(row1)

        val row2 = kit.hbox().apply { setPadding(0, kit.dp(8), 0, kit.dp(8)) }
        row2.addView(kit.button("Auto-assign", 1) { autoAssignAll() }, kit.lp(0, kit.wrap(), 1f))
        row2.addView(kit.button("Check all", 1) { checkAllAccounts() }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        row2.addView(kit.button("Export", 1) { exportAllCookies() }, kit.lp(0, kit.wrap(), 1f).apply { marginStart = kit.dp(8) })
        col.addView(row2)

        listBox = kit.vbox()
        col.addView(listBox, kit.lp(kit.match(), kit.wrap()).apply { topMargin = kit.dp(6) })
        col.addView(kit.muted("Tap an account to choose its game. Roblox home is the default.", 11.5f).apply {
            setPadding(kit.dp(4), kit.dp(10), 0, 0)
        })

        refresh()
        return kit.vscroll(col)
    }

    fun refresh() {
        if (!::listBox.isInitialized) return
        val accs = core.accounts.loadAccounts()
        val instances = core.repo.loadInstances()
        listBox.removeAllViews()

        if (accs.isEmpty()) {
            listBox.addView(kit.muted("No accounts yet. Sign in with Browser login or Paste cookie.", 12.5f).apply {
                setPadding(kit.dp(4), kit.dp(10), 0, 0)
            })
            return
        }

        for (acc in accs) {
            val inst = instances.find { it.assignedAccountId == acc.id }
            listBox.addView(accountRow(acc, inst?.accountLabel), kit.lp(kit.match(), kit.wrap()).apply { bottomMargin = kit.dp(8) })
        }
    }

    private fun accountRow(acc: SavedAccount, instLabel: String?): View {
        val card = kit.hbox().apply {
            background = kit.rounded(kit.p.surface, 12, kit.p.border)
            setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
            setOnClickListener { showAccountMenu(acc) }
        }

        val avatarSize = kit.dp(38)
        val avatarView = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = kit.rounded(kit.p.surface2, 19, kit.p.border)
        }
        val cachedBmp = if (acc.avatarUrl.isNotBlank()) avatarCache.get(acc.avatarUrl) else null
        if (cachedBmp != null) {
            avatarView.setImageBitmap(cachedBmp)
        } else if (acc.avatarUrl.isNotBlank()) {
            loadAvatarAsync(acc.avatarUrl, avatarView)
        }
        card.addView(avatarView, kit.lp(avatarSize, avatarSize).apply { marginEnd = kit.dp(12) })

        val col = kit.vbox()
        val title = acc.displayName.ifBlank { acc.username.ifBlank { "Roblox Account" } }
        col.addView(kit.text(title, 14f, kit.p.text, true))
        val meta = buildString {
            if (acc.username.isNotBlank()) append("@").append(acc.username)
            if (!instLabel.isNullOrBlank()) append(" \u00B7 ").append(instLabel)
            if (acc.customGameName.isNotBlank()) append(" \u00B7 ").append(acc.customGameName)
            append(" \u00B7 ").append(acc.status)
        }
        col.addView(kit.muted(meta, 11.5f).apply { setPadding(0, kit.dp(2), 0, 0) })
        card.addView(col, kit.lp(0, kit.wrap(), 1f))
        card.addView(kit.button("\u22EF", 3) { showAccountMenu(acc) })
        return card
    }

    private fun loadAvatarAsync(url: String, iv: ImageView) {
        core.io.execute {
            val bmp = runCatching {
                URL(url).openStream().use { BitmapFactory.decodeStream(it) }
            }.getOrNull() ?: return@execute
            avatarCache.put(url, bmp)
            core.runMain { iv.setImageBitmap(bmp) }
        }
    }

    private fun showAccountMenu(acc: SavedAccount) {
        kit.menu(
            "@${acc.username.ifBlank { acc.displayName }}",
            listOf(
                "Game\u2026" to { showAccountGameDialog(acc) },
                "Assign to instance\u2026" to { showAssignInstance(acc) },
                "Check" to { checkSingleAccount(acc) },
                "Copy cookie" to {
                    core.copySensitive("Roblox Cookie", acc.cookie)
                    host.toast("Cookie copied (auto-clears in 60s)")
                },
                "Remove" to {
                    core.accounts.removeAccount(acc.id)
                    val updated = core.repo.loadInstances().map {
                        if (it.assignedAccountId == acc.id) it.copy(assignedAccountId = "", robloxUsername = "", lastInjectedCookieHash = "") else it
                    }
                    core.repo.saveInstances(updated)
                    host.refreshAll()
                }
            )
        )
    }

    private fun showAccountGameDialog(acc: SavedAccount) {
        val et = kit.input("Place ID, game link or private server link", acc.customGameLink)
        kit.sheet(
            "Game for @${acc.username}", "Used when this account starts or rejoins.", et,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Save", 0) {
                    val link = et.text.toString().trim()
                    core.accounts.upsertAccount(acc.copy(customGameLink = link, customGameName = ""))
                    core.resolveGameNameAsync(link) { name ->
                        core.accounts.upsertAccount(acc.copy(customGameLink = link, customGameName = name))
                        val updated = core.repo.loadInstances().map {
                            if (it.assignedAccountId == acc.id) it.copy(placeIdOrLink = link, gameName = name) else it
                        }
                        core.repo.saveInstances(updated)
                        host.refreshAll()
                    }
                    host.refreshAll()
                    true
                }
            )
        ).show()
    }

    private fun showAssignInstance(acc: SavedAccount) {
        val items = core.repo.loadInstances()
        if (items.isEmpty()) {
            host.toast("Add an instance in Library first")
            return
        }
        val entries = items.map { inst ->
            "${inst.accountLabel} (${inst.robloxUsername.ifBlank { "empty" }})" to {
                val cleared = core.repo.loadInstances().map {
                    if (it.assignedAccountId == acc.id) it.copy(assignedAccountId = "", robloxUsername = "") else it
                }
                core.repo.saveInstancesSync(cleared)
                core.assignAccount(inst.id, acc)
                host.toast("Assigned @${acc.username} to ${inst.accountLabel}")
                host.refreshAll()
            }
        }
        kit.menu("Assign @${acc.username}", entries)
    }

    private fun showPasteCookie() {
        val et = kit.input("Paste .ROBLOSECURITY cookie(s), user:cookie, or JSON", multiline = true)
        kit.sheet(
            "Paste cookie", "Supports single or bulk lines, user:cookie, user:pass:cookie, and JSON.", et,
            listOf(
                SheetAction("Cancel", 3) { true },
                SheetAction("Import & Verify", 0) {
                    val raw = et.text.toString()
                    val parsed = AccountRepository.parseBulkCookies(raw)
                    if (parsed.isEmpty()) {
                        host.toast("No valid _|WARNING:-DO-NOT-SHARE... cookie found")
                        return@SheetAction false
                    }
                    host.toast("Verifying ${parsed.size} account(s)\u2026")
                    core.io.execute {
                        var added = 0
                        for ((hint, ck) in parsed) {
                            val auth = RobloxApiHelper.verifyCookie(ck)
                            val saved = SavedAccount(
                                id = AccountRepository.newId(),
                                robloxUserId = auth.userId,
                                username = auth.username.ifBlank { hint ?: "roblox_user" },
                                displayName = auth.displayName.ifBlank { auth.username.ifBlank { hint ?: "Roblox" } },
                                cookie = ck,
                                avatarUrl = auth.avatarUrl,
                                status = when {
                                    auth.valid -> "Valid"
                                    auth.invalidCookie -> "Signed out"
                                    else -> "Saved"
                                },
                                lastCheckedMs = System.currentTimeMillis()
                            )
                            core.accounts.upsertAccount(saved)
                            added++
                        }
                        core.runMain {
                            host.toast("Imported $added account(s)")
                            host.refreshAll()
                        }
                    }
                    true
                }
            )
        ).show()
    }

    private fun checkSingleAccount(acc: SavedAccount) {
        host.toast("Checking @${acc.username}\u2026")
        core.io.execute {
            val auth = RobloxApiHelper.verifyCookie(acc.cookie)
            val nextStatus = when {
                auth.valid -> "Valid"
                auth.invalidCookie -> "Signed out"
                else -> acc.status
            }
            core.accounts.upsertAccount(
                acc.copy(
                    robloxUserId = if (auth.userId > 0L) auth.userId else acc.robloxUserId,
                    username = auth.username.ifBlank { acc.username },
                    displayName = auth.displayName.ifBlank { acc.displayName },
                    avatarUrl = auth.avatarUrl.ifBlank { acc.avatarUrl },
                    status = nextStatus,
                    lastCheckedMs = System.currentTimeMillis()
                )
            )
            core.runMain {
                host.toast("@${acc.username}: $nextStatus")
                host.refreshAll()
            }
        }
    }

    private fun checkAllAccounts() {
        val accs = core.accounts.loadAccounts()
        if (accs.isEmpty()) return
        host.toast("Checking ${accs.size} account(s)\u2026")
        core.io.execute {
            for (acc in accs) {
                val auth = RobloxApiHelper.verifyCookie(acc.cookie)
                val nextStatus = when {
                    auth.valid -> "Valid"
                    auth.invalidCookie -> "Signed out"
                    else -> acc.status
                }
                core.accounts.upsertAccount(
                    acc.copy(
                        robloxUserId = if (auth.userId > 0L) auth.userId else acc.robloxUserId,
                        username = auth.username.ifBlank { acc.username },
                        displayName = auth.displayName.ifBlank { acc.displayName },
                        avatarUrl = auth.avatarUrl.ifBlank { acc.avatarUrl },
                        status = nextStatus,
                        lastCheckedMs = System.currentTimeMillis()
                    )
                )
            }
            core.runMain {
                host.toast("Account check finished")
                host.refreshAll()
            }
        }
    }

    private fun autoAssignAll() {
        val accs = core.accounts.loadAccounts()
        val instances = core.repo.loadInstances()
        if (accs.isEmpty() || instances.isEmpty()) {
            host.toast("Need both accounts and instances")
            return
        }
        val assignedAccIds = instances.mapNotNull { it.assignedAccountId.takeIf { id -> id.isNotBlank() } }.toMutableSet()
        var count = 0
        val updated = instances.map { inst ->
            if (inst.assignedAccountId.isNotBlank()) {
                inst
            } else {
                val freeAcc = accs.firstOrNull { it.id !in assignedAccIds }
                if (freeAcc != null) {
                    assignedAccIds.add(freeAcc.id)
                    count++
                    inst.copy(
                        assignedAccountId = freeAcc.id,
                        robloxUsername = freeAcc.username,
                        lastInjectedCookieHash = "",
                        placeIdOrLink = if (freeAcc.customGameLink.isNotBlank()) freeAcc.customGameLink else inst.placeIdOrLink,
                        gameName = if (freeAcc.customGameName.isNotBlank()) freeAcc.customGameName else inst.gameName
                    )
                } else inst
            }
        }
        core.repo.saveInstances(updated)
        host.toast("Auto-assigned $count account(s)")
        host.refreshAll()
    }

    private fun exportAllCookies() {
        val accs = core.accounts.loadAccounts()
        if (accs.isEmpty()) {
            host.toast("No accounts to export")
            return
        }
        val joined = accs.joinToString("\n") { "${it.username}:${it.cookie}" }
        core.copySensitive("Kenshi Accounts", joined, 60_000L)
        host.toast("Exported ${accs.size} cookie(s) to clipboard (auto-clears in 60s)")
    }
}
