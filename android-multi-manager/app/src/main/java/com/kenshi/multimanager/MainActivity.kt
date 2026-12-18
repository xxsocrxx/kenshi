package com.kenshi.multimanager

import android.app.ActivityOptions
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.kenshi.multimanager.service.FloatingReturnService
import com.kenshi.multimanager.service.SessionHost
import com.kenshi.multimanager.service.SessionRuntimeState
import com.kenshi.multimanager.ui.AccountsTab
import com.kenshi.multimanager.ui.BrowserLoginActivity
import com.kenshi.multimanager.ui.KenshiCore
import com.kenshi.multimanager.ui.LibraryTab
import com.kenshi.multimanager.ui.SessionsTab
import com.kenshi.multimanager.ui.SettingsTab
import com.kenshi.multimanager.ui.Themes
import com.kenshi.multimanager.ui.UiKit
import java.util.Locale

class MainActivity : AppCompatActivity() {

    enum class Tab(val label: String) {
        SESSIONS("Sessions"),
        LIBRARY("Library"),
        ACCOUNTS("Accounts"),
        SETTINGS("Settings")
    }

    lateinit var core: KenshiCore
    lateinit var kit: UiKit
    lateinit var sessionsTab: SessionsTab
    lateinit var libraryTab: LibraryTab
    lateinit var accountsTab: AccountsTab
    lateinit var settingsTab: SettingsTab

    private var currentTab: Tab = Tab.SESSIONS
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastUiRefreshMs = 0L

    private lateinit var contentHost: FrameLayout
    private var tvRamMeta: TextView? = null
    private var tvCpuMeta: TextView? = null
    private var pbRam: ProgressBar? = null
    private var pbCpu: ProgressBar? = null
    private var tvBridgeMeta: TextView? = null
    private val navItems = HashMap<Tab, TextView>()

    private var pendingArchiveCallback: ((Uri) -> Unit)? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = pendingArchiveCallback
        pendingArchiveCallback = null
        if (uri != null && cb != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            cb(uri)
        }
    }

    private val browserLoginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            refreshAll()
        }
    }

    private val runtimeListener: () -> Unit = {
        val now = System.currentTimeMillis()
        if (now - lastUiRefreshMs >= 450L) {
            lastUiRefreshMs = now
            mainHandler.post {
                if (!isFinishing) {
                    updateTelemetryBars()
                    if (currentTab == Tab.SESSIONS) sessionsTab.refresh()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Display-0 Guard: never let Kenshi MainActivity stay trapped inside a VirtualDisplay
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val dispId = display?.displayId ?: 0
            if (dispId != 0) {
                val relaunch = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val opts = ActivityOptions.makeBasic().apply { setLaunchDisplayId(0) }
                startActivity(relaunch, opts.toBundle())
                finish()
                return
            }
        }

        core = KenshiCore(this)
        applyOrientationAndTheme(recreateUi = false)
        buildShell()
        SessionHost.startMonitorOnly(this)
    }

    override fun onResume() {
        super.onResume()
        SessionRuntimeState.markUiInteraction()
        stopService(Intent(this, FloatingReturnService::class.java))
        SessionRuntimeState.addListener(runtimeListener)
        sessionsTab.onResume()
        refreshAll()
    }

    override fun onPause() {
        SessionRuntimeState.removeListener(runtimeListener)
        sessionsTab.onPause()
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SessionRuntimeState.markUiInteraction()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    fun pickArchive(onPicked: (Uri) -> Unit) {
        pendingArchiveCallback = onPicked
        openDocumentLauncher.launch(arrayOf("*/*"))
    }

    fun openBrowserLogin() {
        browserLoginLauncher.launch(Intent(this, BrowserLoginActivity::class.java))
    }

    fun applyOrientationAndTheme(recreateUi: Boolean = true) {
        val g = core.settings()
        if (g.keepScreenAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        requestedOrientation = when (g.screenOrientationMode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (recreateUi) {
            buildShell()
        }
    }

    private fun buildShell() {
        val g = core.settings()
        val palette = Themes.of(g.uiLookTheme)
        kit = UiKit(this, palette)
        window.statusBarColor = palette.bg
        window.navigationBarColor = palette.bg

        sessionsTab = SessionsTab(this, core, kit)
        libraryTab = LibraryTab(this, core, kit)
        accountsTab = AccountsTab(this, core, kit)
        settingsTab = SettingsTab(this, core, kit)
        navItems.clear()

        val wide = resources.configuration.screenWidthDp >= 560
        contentHost = FrameLayout(this)

        if (wide) {
            val root = kit.hbox().apply { setBackgroundColor(palette.bg) }
            root.addView(buildSidebar(palette), kit.lp(kit.dp(205), kit.match()))
            root.addView(View(this).apply { setBackgroundColor(palette.border) }, kit.lp(1, kit.match()))
            root.addView(contentHost, kit.lp(0, kit.match(), 1f))
            setContentView(root)
        } else {
            val root = kit.vbox().apply { setBackgroundColor(palette.bg) }
            root.addView(contentHost, kit.lp(kit.match(), 0, 1f))
            root.addView(kit.divider())
            root.addView(buildBottomBar(palette), kit.lp(kit.match(), kit.wrap()))
            setContentView(root)
        }

        showTab(currentTab)
    }

    private fun buildSidebar(palette: com.kenshi.multimanager.ui.Palette): View {
        val sb = kit.vbox().apply {
            setBackgroundColor(palette.surface)
            setPadding(kit.dp(12), kit.dp(14), kit.dp(12), kit.dp(12))
        }

        val brand = kit.hbox().apply { setPadding(kit.dp(4), 0, 0, kit.dp(14)) }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_kenshi_logo)
        }
        brand.addView(logo, kit.lp(kit.dp(32), kit.dp(32)).apply { marginEnd = kit.dp(10) })
        val bcol = kit.vbox()
        bcol.addView(kit.text("Kenshi", 15f, palette.text, true))
        bcol.addView(kit.muted("Cloner", 11f))
        brand.addView(bcol)
        sb.addView(brand)

        sb.addView(kit.sectionLabel("Instances"))
        sb.addView(navButton(Tab.SESSIONS))
        sb.addView(navButton(Tab.LIBRARY))

        sb.addView(kit.sectionLabel("Setup"))
        sb.addView(navButton(Tab.ACCOUNTS))
        sb.addView(navButton(Tab.SETTINGS))

        sb.addView(View(this), kit.lp(1, 0, 1f))

        // Bottom telemetry
        val ramRow = kit.hbox()
        ramRow.addView(kit.muted("RAM", 10.5f), kit.lp(0, kit.wrap(), 1f))
        tvRamMeta = kit.text("0.0 / 0.0 GB", 10.5f, palette.text, true)
        ramRow.addView(tvRamMeta)
        sb.addView(ramRow)
        pbRam = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        sb.addView(pbRam, kit.lp(kit.match(), kit.dp(8)).apply { topMargin = kit.dp(3); bottomMargin = kit.dp(8) })

        val cpuRow = kit.hbox()
        cpuRow.addView(kit.muted("CPU", 10.5f), kit.lp(0, kit.wrap(), 1f))
        tvCpuMeta = kit.text("0%", 10.5f, palette.text, true)
        cpuRow.addView(tvCpuMeta)
        sb.addView(cpuRow)
        pbCpu = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        sb.addView(pbCpu, kit.lp(kit.match(), kit.dp(8)).apply { topMargin = kit.dp(3); bottomMargin = kit.dp(10) })

        tvBridgeMeta = kit.text(SessionRuntimeState.screenBridgeStatus, 10.5f, palette.green, true)
        sb.addView(tvBridgeMeta)
        sb.addView(kit.muted("Kenshi ${BuildConfig.VERSION_NAME}", 10f).apply { setPadding(0, kit.dp(3), 0, 0) })
        return sb
    }

    private fun buildBottomBar(palette: com.kenshi.multimanager.ui.Palette): View {
        val bar = kit.hbox().apply {
            setBackgroundColor(palette.surface)
            setPadding(kit.dp(6), kit.dp(6), kit.dp(6), kit.dp(8))
        }
        Tab.values().forEach { tab ->
            val tv = navButton(tab).apply {
                gravity = Gravity.CENTER
                setPadding(kit.dp(4), kit.dp(10), kit.dp(4), kit.dp(10))
            }
            bar.addView(tv, kit.lp(0, kit.wrap(), 1f))
        }
        return bar
    }

    private fun navButton(tab: Tab): TextView {
        val tv = kit.text(tab.label, 13f, kit.p.muted, true).apply {
            setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
            setOnClickListener { showTab(tab) }
        }
        navItems[tab] = tv
        return tv
    }

    fun showTab(tab: Tab) {
        currentTab = tab
        navItems.forEach { (t, view) ->
            if (t == tab) {
                view.background = kit.rounded(kit.p.surface2, 10, kit.p.border)
                view.setTextColor(kit.p.text)
            } else {
                view.background = null
                view.setTextColor(kit.p.muted)
            }
        }
        contentHost.removeAllViews()
        val page = when (tab) {
            Tab.SESSIONS -> sessionsTab.build()
            Tab.LIBRARY -> libraryTab.build()
            Tab.ACCOUNTS -> accountsTab.build()
            Tab.SETTINGS -> settingsTab.build()
        }
        contentHost.addView(page, FrameLayout.LayoutParams(kit.match(), kit.match()))
    }

    fun refreshAll() {
        updateTelemetryBars()
        when (currentTab) {
            Tab.SESSIONS -> sessionsTab.refresh()
            Tab.LIBRARY -> libraryTab.refresh()
            Tab.ACCOUNTS -> accountsTab.refresh()
            Tab.SETTINGS -> settingsTab.refresh()
        }
    }

    private fun updateTelemetryBars() {
        val snap = SessionRuntimeState.telemetry
        tvRamMeta?.text = String.format(Locale.US, "%.1f / %.1f GB", snap.ramUsedGb, snap.ramTotalGb)
        pbRam?.progress = snap.ramPercent
        tvCpuMeta?.text = "${snap.totalCpuPercent}%"
        pbCpu?.progress = snap.totalCpuPercent
        tvBridgeMeta?.text = SessionRuntimeState.screenBridgeStatus
    }
}
