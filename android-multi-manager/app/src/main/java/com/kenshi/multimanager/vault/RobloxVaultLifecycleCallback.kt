package com.kenshi.multimanager.vault

import android.app.Activity
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.webkit.CookieManager
import com.kenshi.multimanager.root.RobloxCookieInjector
import org.json.JSONObject
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.BActivityThread
import top.niunaijun.blackbox.app.configuration.AppLifecycleCallback
import java.io.File

/**
 * In-process BlackBox lifecycle callback for:
 * 1) Injecting .ROBLOSECURITY cookies into CookieManager + Chromium SQLite DB before Roblox starts.
 * 2) Syncing rotated .ROBLOSECURITY cookies back to CryptoVault when Roblox refreshes tokens.
 * 3) Applying low-graphics + audio mute tweaks directly inside the sandboxed GlobalBasicSettings_13.xml.
 */
object RobloxVaultLifecycleCallback : AppLifecycleCallback() {

    private val cookieExtractRegex = Regex("""\.ROBLOSECURITY=(_\|WARNING:[^;\s]+)""")

    override fun beforeApplicationOnCreate(
        packageName: String?,
        processName: String?,
        application: Application?,
        userId: Int
    ) {
        val pkg = packageName.orEmpty().lowercase()
        if (application == null || (!pkg.contains("roblox") && !pkg.startsWith("com.roblox"))) return

        val hostCtx = runCatching { BlackBoxCore.getContext() }.getOrNull() ?: application

        // 1. Apply profile graphics/audio tweaks locally in sandboxed filesDir
        runCatching {
            val ctrlFile = File(File(hostCtx.filesDir, "kenshi_ctrl"), "u_$userId.json")
            if (ctrlFile.exists()) {
                val ctrl = JSONObject(ctrlFile.readText(Charsets.UTF_8))
                val lowGfx = ctrl.optBoolean("lowGfx", true)
                val muteAudio = ctrl.optBoolean("muteAudio", true)
                patchSandboxSettingsXml(application, lowGfx, muteAudio)
            }
        }

        // 2. Inject vault cookie into both CookieManager and WebView SQLite DB
        val vaultPair = CryptoVault.readInstanceCookie(hostCtx, userId) ?: return
        val vaultCookie = RobloxCookieInjector.extractCookie(vaultPair.first)
        if (!vaultCookie.startsWith("_|WARNING:") || vaultCookie.length < 40) return

        runCatching {
            val cm = CookieManager.getInstance()
            val existingRaw = cm.getCookie("https://www.roblox.com").orEmpty()
            val existingCookie = cookieExtractRegex.find(existingRaw)?.groupValues?.getOrNull(1).orEmpty()
            if (existingCookie.isBlank() || CryptoVault.sha256Short(existingCookie) != CryptoVault.sha256Short(vaultCookie)) {
                applyCookieToManager(cm, vaultCookie)
            }
        }

        runCatching {
            injectIntoLocalWebViewDb(application, vaultCookie)
        }
    }

    override fun onActivityPaused(activity: Activity) {
        syncRotatedCookie(activity)
    }

    override fun onActivityStopped(activity: Activity) {
        syncRotatedCookie(activity)
    }

    private fun syncRotatedCookie(activity: Activity) {
        val pkg = activity.packageName.orEmpty().lowercase()
        if (!pkg.contains("roblox") && !pkg.startsWith("com.roblox")) return
        val userId = BActivityThread.getUserId()
        if (userId < 0) return
        val hostCtx = runCatching { BlackBoxCore.getContext() }.getOrNull() ?: return

        runCatching {
            val raw = CookieManager.getInstance().getCookie("https://www.roblox.com").orEmpty()
            val current = cookieExtractRegex.find(raw)?.groupValues?.getOrNull(1).orEmpty()
            if (current.startsWith("_|WARNING:") && current.length >= 40) {
                val existing = CryptoVault.readInstanceCookie(hostCtx, userId)?.first.orEmpty()
                if (existing.isNotBlank() && CryptoVault.sha256Short(existing) != CryptoVault.sha256Short(current)) {
                    CryptoVault.writeInstanceCookie(hostCtx, userId, current)
                }
            }
        }
    }

    fun applyCookieToManager(cm: CookieManager, cookie: String) {
        cm.setAcceptCookie(true)
        val cookieHeader = ".ROBLOSECURITY=$cookie; Path=/; Domain=.roblox.com; Secure; HttpOnly"
        cm.setCookie("https://www.roblox.com", cookieHeader)
        cm.setCookie("https://roblox.com", cookieHeader)
        cm.setCookie("https://apis.roblox.com", cookieHeader)
        cm.flush()
    }

    private fun injectIntoLocalWebViewDb(context: Context, cookie: String) {
        val dataDir = context.dataDir ?: return
        val webViewDir = File(dataDir, "app_webview/Default").apply { mkdirs() }
        val dbFile = File(webViewDir, "Cookies")
        File(webViewDir, "Cookies-wal").delete()
        File(webViewDir, "Cookies-shm").delete()
        File(webViewDir, "Cookies-journal").delete()

        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.use { sqlite ->
            runCatching { sqlite.rawQuery("PRAGMA journal_mode=DELETE", null).close() }
            val hasCookies = sqlite.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='cookies'",
                null
            ).use { it.moveToFirst() }
            if (!hasCookies) {
                RobloxCookieInjector.createChromiumCookiesSchemaPublic(sqlite)
            }
            val cols = RobloxCookieInjector.readColumnsPublic(sqlite, "cookies")
            val nowSec = System.currentTimeMillis() / 1000L
            val createdUtc = (nowSec + 11644473600L) * 1_000_000L
            val expiresUtc = createdUtc + (365L * 24L * 3600L * 1_000_000L)

            sqlite.beginTransaction()
            try {
                sqlite.delete(
                    "cookies",
                    "name = ? AND (host_key LIKE ? OR host_key LIKE ?)",
                    arrayOf(".ROBLOSECURITY", "%roblox.com%", "%.roblox.com%")
                )
                val cv = ContentValues()
                fun put(name: String, value: Any) {
                    if (name !in cols) return
                    when (value) {
                        is String -> cv.put(name, value)
                        is Int -> cv.put(name, value)
                        is Long -> cv.put(name, value)
                        is ByteArray -> cv.put(name, value)
                    }
                }
                put("creation_utc", createdUtc)
                put("host_key", ".roblox.com")
                put("top_frame_site_key", "")
                put("name", ".ROBLOSECURITY")
                put("value", cookie)
                put("encrypted_value", ByteArray(0))
                put("path", "/")
                put("expires_utc", expiresUtc)
                put("is_secure", 1)
                put("is_httponly", 1)
                put("last_access_utc", createdUtc)
                put("has_expires", 1)
                put("is_persistent", 1)
                put("priority", 1)
                put("samesite", 0)
                put("source_scheme", 2)
                put("source_port", 443)
                put("is_same_party", 0)
                put("last_update_utc", createdUtc)
                put("source_type", 0)
                put("has_cross_site_ancestor", 0)
                sqlite.insertOrThrow("cookies", null, cv)
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }
        }
    }

    private fun patchSandboxSettingsXml(context: Context, lowGfx: Boolean, muteAudio: Boolean) {
        if (!lowGfx && !muteAudio) return
        val candidates = listOf(
            File(context.filesDir, "GlobalBasicSettings_13.xml"),
            File(context.filesDir, "appData/GlobalBasicSettings_13.xml")
        )
        for (f in candidates) {
            if (!f.exists()) continue
            var xml = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            if (lowGfx) {
                xml = xml.replace(
                    Regex("""(<int name="(?:SavedQualityLevel|GraphicsQualityLevel|QualityLevel)">)[^<]*(</int>)""")
                ) { m -> m.groupValues[1] + "1" + m.groupValues[2] }
            }
            if (muteAudio) {
                xml = xml.replace(
                    Regex("""(<float name="MasterVolume">)[^<]*(</float>)""")
                ) { m -> m.groupValues[1] + "0" + m.groupValues[2] }
            }
            runCatching { f.writeText(xml, Charsets.UTF_8) }
        }
    }
}
