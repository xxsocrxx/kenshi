package com.kenshi.multimanager.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.kenshi.multimanager.data.AccountRepository
import com.kenshi.multimanager.model.SavedAccount
import com.kenshi.multimanager.util.RobloxApiHelper
import java.util.concurrent.Executors

/**
 * In-app Roblox Browser Login: signs user in via isolated WebView, extracts `.ROBLOSECURITY`,
 * verifies account identity, and saves it straight to Kenshi Vault.
 */
class BrowserLoginActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var captured = false

    @Volatile
    private var checking = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070D17"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0D1526"))
            setPadding(24, 14, 24, 14)
        }

        tvStatus = TextView(this).apply {
            text = "Sign in to Roblox to save account into Vault"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(tvStatus)

        val btnCancel = Button(this).apply {
            text = "Cancel"
            textSize = 12f
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        topBar.addView(btnCancel)
        root.addView(topBar)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
        }
        root.addView(webView)
        setContentView(root)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
        cm.removeAllCookies {
            cm.flush()
            mainHandler.post {
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        return false
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        checkCookieNow()
                    }
                }
                webView.loadUrl("https://www.roblox.com/login")
                schedulePoll()
            }
        }
    }

    private fun schedulePoll() {
        mainHandler.postDelayed({
            if (!isFinishing && !captured) {
                checkCookieNow()
                schedulePoll()
            }
        }, 1600L)
    }

    private fun checkCookieNow() {
        if (captured || checking) return
        val raw = runCatching {
            CookieManager.getInstance().getCookie("https://www.roblox.com").orEmpty()
        }.getOrDefault("")
        val match = Regex("""\.ROBLOSECURITY=([^;]+)""").find(raw) ?: return
        val cookieVal = match.groupValues[1].trim()
        if (!cookieVal.startsWith("_|WARNING:") || cookieVal.length < 40) return

        checking = true
        tvStatus.text = "Captured login cookie — verifying account..."
        executor.execute {
            val auth = RobloxApiHelper.verifyCookie(cookieVal)
            if (auth.invalidCookie) {
                checking = false
                mainHandler.post { tvStatus.text = "Waiting for valid Roblox sign-in..." }
                return@execute
            }

            val repo = AccountRepository(this)
            val saved = repo.upsertAccount(
                SavedAccount(
                    id = AccountRepository.newId(),
                    robloxUserId = auth.userId,
                    username = auth.username.ifBlank { "roblox_user" },
                    displayName = auth.displayName.ifBlank { auth.username },
                    cookie = cookieVal,
                    avatarUrl = auth.avatarUrl,
                    status = if (auth.valid) "Valid" else "Saved",
                    lastCheckedMs = System.currentTimeMillis()
                )
            )
            captured = true
            mainHandler.post {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                Toast.makeText(this, "Saved @${saved.username} to Vault", Toast.LENGTH_LONG).show()
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        runCatching { webView.destroy() }
        super.onDestroy()
    }
}
