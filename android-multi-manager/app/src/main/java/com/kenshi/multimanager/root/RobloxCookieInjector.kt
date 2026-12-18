package com.kenshi.multimanager.root

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * Pure Android-SDK SQLite cookie injector for Roblox (.ROBLOSECURITY).
 * Works on any rooted ROM without requiring external `/system/bin/sqlite3`.
 */
object RobloxCookieInjector {

    fun extractCookie(rawInput: String): String {
        val trimmed = rawInput.trim()
        val idx = trimmed.indexOf("_|WARNING:")
        return if (idx >= 0) trimmed.substring(idx).trim() else trimmed
    }

    fun injectCookie(
        context: Context,
        packageName: String,
        userId: Int,
        rawInput: String
    ): Pair<Boolean, String> {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank()) return false to "Invalid package name"
        val uid = userId.coerceAtLeast(0)
        val cookie = extractCookie(rawInput)
        if (!cookie.startsWith("_|WARNING:") || cookie.length < 40) {
            return false to "Invalid cookie format (must start with _|WARNING:-DO-NOT-SHARE...)"
        }

        if (!RootShell.isRootAvailable()) {
            return false to "Root permission required"
        }

        RootShell.forceStop(safePkg, uid)
        Thread.sleep(250L)

        val userBase = "/data/user/$uid/$safePkg"
        val legacyBase = if (uid == 0) "/data/data/$safePkg" else userBase

        val detectScript = """
            BASE="$userBase"
            if [ ! -d "${'$'}BASE" ] && [ -d "$legacyBase" ]; then BASE="$legacyBase"; fi
            mkdir -p "${'$'}BASE/app_webview/Default" 2>/dev/null || true
            DB=""
            for p in \
              "${'$'}BASE/app_webview/Default/Cookies" \
              "${'$'}BASE/app_webview/Cookies" \
              "${'$'}BASE/WebView/Default/Cookies"; do
              if [ -f "${'$'}p" ]; then
                DB="${'$'}p"
                break
              fi
            done
            if [ -z "${'$'}DB" ]; then
              DB="${'$'}BASE/app_webview/Default/Cookies"
              echo "NEW:${'$'}DB"
            else
              echo "EXISTS:${'$'}DB"
            fi
        """.trimIndent()

        val detectRes = RootShell.exec(detectScript, timeoutMs = 4000L).output.lineSequence().lastOrNull().orEmpty().trim()
        val exists = detectRes.startsWith("EXISTS:")
        val remoteDbPath = detectRes.removePrefix("EXISTS:").removePrefix("NEW:").trim()
            .ifBlank { "$userBase/app_webview/Default/Cookies" }

        val tempDb = File(context.cacheDir, "kenshi_tmp_cookies_${uid}.db")
        runCatching {
            if (tempDb.exists()) tempDb.delete()
            File("${tempDb.absolutePath}-wal").delete()
            File("${tempDb.absolutePath}-shm").delete()
            File("${tempDb.absolutePath}-journal").delete()
        }

        if (exists) {
            val copyInCmd = """
                cp "$remoteDbPath" "${tempDb.absolutePath}" && chmod 666 "${tempDb.absolutePath}"
            """.trimIndent()
            val cpRes = RootShell.exec(copyInCmd, timeoutMs = 4000L)
            if (cpRes.exitCode != 0 || !tempDb.exists()) {
                return false to "Failed to read WebView cookie DB"
            }
        }

        var db: SQLiteDatabase? = null
        try {
            val sqliteDb = SQLiteDatabase.openOrCreateDatabase(tempDb, null)
            db = sqliteDb
            runCatching { sqliteDb.rawQuery("PRAGMA journal_mode=DELETE", null).close() }

            if (!tableExists(sqliteDb, "cookies")) {
                createChromiumCookiesSchema(sqliteDb)
            }

            val cols = readColumns(sqliteDb, "cookies")
            val nowSec = System.currentTimeMillis() / 1000L
            val createdUtc = (nowSec + 11644473600L) * 1_000_000L
            val expiresUtc = createdUtc + (365L * 24L * 3600L * 1_000_000L)

            sqliteDb.beginTransaction()
            try {
                sqliteDb.delete(
                    "cookies",
                    "name = ? AND (host_key LIKE ? OR host_key LIKE ?)",
                    arrayOf(".ROBLOSECURITY", "%roblox.com%", "%.roblox.com%")
                )

                val cv = ContentValues()
                fun putIfCol(name: String, value: Any) {
                    if (name !in cols) return
                    when (value) {
                        is String -> cv.put(name, value)
                        is Int -> cv.put(name, value)
                        is Long -> cv.put(name, value)
                        is ByteArray -> cv.put(name, value)
                    }
                }

                putIfCol("creation_utc", createdUtc)
                putIfCol("host_key", ".roblox.com")
                putIfCol("top_frame_site_key", "")
                putIfCol("name", ".ROBLOSECURITY")
                putIfCol("value", cookie)
                putIfCol("encrypted_value", ByteArray(0))
                putIfCol("path", "/")
                putIfCol("expires_utc", expiresUtc)
                putIfCol("is_secure", 1)
                putIfCol("is_httponly", 1)
                putIfCol("last_access_utc", createdUtc)
                putIfCol("has_expires", 1)
                putIfCol("is_persistent", 1)
                putIfCol("priority", 1)
                putIfCol("samesite", 0)
                putIfCol("source_scheme", 2)
                putIfCol("source_port", 443)
                putIfCol("is_same_party", 0)
                putIfCol("last_update_utc", createdUtc)
                putIfCol("source_type", 0)
                putIfCol("has_cross_site_ancestor", 0)

                val inserted = sqliteDb.insertOrThrow("cookies", null, cv)
                if (inserted < 0L) {
                    throw IllegalStateException("Insert returned -1")
                }
                sqliteDb.setTransactionSuccessful()
            } finally {
                sqliteDb.endTransaction()
            }
            sqliteDb.close()
            db = null
        } catch (t: Throwable) {
            runCatching { db?.close() }
            runCatching { tempDb.delete() }
            return false to "SQLite inject error: ${t.message}"
        }

        val pushCmd = """
            BASE="$userBase"
            if [ ! -d "${'$'}BASE" ] && [ -d "$legacyBase" ]; then BASE="$legacyBase"; fi
            OWNER=${'$'}(stat -c '%u:%g' "${'$'}BASE" 2>/dev/null || echo "")
            TARGET_DIR=${'$'}(dirname "$remoteDbPath")
            mkdir -p "${'$'}TARGET_DIR"
            rm -f "${remoteDbPath}-wal" "${remoteDbPath}-shm" "${remoteDbPath}-journal" 2>/dev/null || true
            cp "${tempDb.absolutePath}" "$remoteDbPath"
            chmod 600 "$remoteDbPath"
            if [ -n "${'$'}OWNER" ]; then
              chown -R "${'$'}OWNER" "${'$'}BASE/app_webview" 2>/dev/null || true
            fi
            for sp in "${'$'}BASE/shared_prefs"/*.xml; do
              if [ -f "${'$'}sp" ]; then
                sed -i -E 's/<boolean name="cookie_migrated" value="true"/<boolean name="cookie_migrated" value="false"/g' "${'$'}sp" 2>/dev/null || true
                sed -i -E '/cookie_versionb/d;/cookie_migration_result/d' "${'$'}sp" 2>/dev/null || true
              fi
            done
            rm -f "${'$'}BASE/files/appData/cookies" "${'$'}BASE/files/cookies" 2>/dev/null || true
            restorecon -R "${'$'}BASE/app_webview" 2>/dev/null || true
        """.trimIndent()

        val pushRes = RootShell.exec(pushCmd, timeoutMs = 5000L)
        runCatching { tempDb.delete() }

        return if (pushRes.exitCode == 0) {
            true to "Cookie injected into $safePkg (User $uid)"
        } else {
            false to "Failed writing cookie DB: ${pushRes.output}"
        }
    }

    fun createChromiumCookiesSchemaPublic(db: SQLiteDatabase) = createChromiumCookiesSchema(db)

    fun readColumnsPublic(db: SQLiteDatabase, table: String): Set<String> = readColumns(db, table)

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean {
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
            arrayOf(table)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun readColumns(db: SQLiteDatabase, table: String): Set<String> {
        val set = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) {
                    set.add(cursor.getString(nameIdx))
                }
            }
        }
        return set
    }

    private fun createChromiumCookiesSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meta(
                key LONGVARCHAR NOT NULL UNIQUE PRIMARY KEY,
                value LONGVARCHAR
            )
            """.trimIndent()
        )
        db.execSQL("INSERT OR REPLACE INTO meta (key, value) VALUES ('version', '21')")
        db.execSQL("INSERT OR REPLACE INTO meta (key, value) VALUES ('last_compatible_version', '21')")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cookies(
                creation_utc INTEGER NOT NULL,
                host_key TEXT NOT NULL,
                top_frame_site_key TEXT NOT NULL,
                name TEXT NOT NULL,
                value TEXT NOT NULL,
                encrypted_value BLOB NOT NULL,
                path TEXT NOT NULL,
                expires_utc INTEGER NOT NULL,
                is_secure INTEGER NOT NULL,
                is_httponly INTEGER NOT NULL,
                last_access_utc INTEGER NOT NULL,
                has_expires INTEGER NOT NULL,
                is_persistent INTEGER NOT NULL,
                priority INTEGER NOT NULL,
                samesite INTEGER NOT NULL,
                source_scheme INTEGER NOT NULL,
                source_port INTEGER NOT NULL,
                last_update_utc INTEGER NOT NULL,
                source_type INTEGER NOT NULL,
                has_cross_site_ancestor INTEGER NOT NULL,
                UNIQUE (host_key, top_frame_site_key, name, path, source_scheme, source_port, has_cross_site_ancestor)
            )
            """.trimIndent()
        )
    }
}
