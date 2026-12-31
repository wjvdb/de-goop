package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Manages local APK installs and self-updates via Device Owner PackageInstaller. */
class AppManagerActivity : AppCompatActivity() {
    private val QR_SCAN_REQUEST_CODE = 77


    /** One APK file inside a split bundle (base + config splits installed in one session). */
    private data class ApkFile(val name: String, val url: String, val sha256: String)

    private data class ManagedApp(
        val name: String,
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
        val sizeMb: String,
        val sha256: String,
        val downloadUrl: String,
        val description: String,
        val source: String = "server",
        val blockedReason: String? = null,
        val apkFiles: List<ApkFile> = emptyList()
    )

    private lateinit var serverInput: EditText
    private lateinit var searchInput: EditText
    private lateinit var statusBanner: TextView
    private lateinit var modeBadge: TextView
    private lateinit var titleView: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var serverTabBtn: Button
    private lateinit var fdroidTabBtn: Button
    private lateinit var updatesTabBtn: Button
    private lateinit var lockDnsBtn: Button
    private lateinit var softLockBtn: Button
    private lateinit var vpnStatus: TextView
    private lateinit var vpnRestartBtn: Button
    private lateinit var vpnToggleBtn: Button
    private lateinit var externalVpnBtn: Button
    private lateinit var diagLog: TextView
    private lateinit var inviteTabBtn: Button
    private lateinit var blocksTabBtn: Button
    private lateinit var uninstallBtn: Button
    private lateinit var uninstallTimeoutBtn: Button
    private lateinit var uninstallStatus: TextView
    private var uninstallTick: Job? = null
    private var pleadDialog: androidx.appcompat.app.AlertDialog? = null
    private var pleadJob: Job? = null
    private var pleadShownForWindowEnd: Long = 0L
    private var blocklistScan: QrScanner? = null
    private var serverScan: QrScanner? = null
    private var scanOverlayMode: String = "blocklist"
    private var transferSession: BlocklistTransfer.ImportSession? = null
    private var scannerStatusView: TextView? = null
    private var scanOverlay: LinearLayout? = null
    private var scanSurfaceView: android.view.SurfaceView? = null
    private lateinit var serverRow: LinearLayout
    private lateinit var fdroidRow: LinearLayout
    private lateinit var updatesRow: LinearLayout
    private var blocksApps: List<Pair<String, String>>? = null
    private var loadingJob: Job? = null
    private var dotsJob: Job? = null
    private var githubLatest: GitHubUpdate.Latest? = null
    private var githubCheckJob: Job? = null
    private var githubLoading = false
    private var githubCheckFailed = false

    // SupervisorJob: a failing background coroutine (catalog fetch, tick)
    // must never cancel the scope or crash the whole process.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null
    private var uiGeneration = 0
    private var busyPackage: String? = null
    private var busyLabel: String = ""
    private var cachedApps: List<ManagedApp> = emptyList()
    private var mode: String = "server"
    // Hidden-by-default debug/label texts in the header. Hold the title for
    // 3+ seconds to reveal them; hold again to hide.
    private var batteryPromptDismissedThisSession = false
    private var detailsExpanded = false
    private var dialogShownOnResume = false
    private val detailsHandler = Handler(Looper.getMainLooper())
    private val detailsToggleRunnable = Runnable { toggleDetails() }

    private val installResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val msg = intent.getStringExtra(InstallResultReceiver.EXTRA_MESSAGE) ?: "Done"
            busyPackage = null
            busyLabel = ""
            statusBanner.text = msg
            renderApps()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        buildUi()
        uninstallTick = scope.launch {
            while (true) {
                delay(1000)
                updateUninstallUi()
            }
        }
        ContextCompat.registerReceiver(
            this,
            installResultReceiver,
            IntentFilter(InstallResultReceiver.ACTION_INSTALL_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        fetchCatalog()
        handlePromptIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handlePromptIntent(intent)
    }

    private fun handlePromptIntent(intent: Intent) {
        val pkg = intent.getStringExtra(EXTRA_PROMPT_BLOCK_PACKAGE) ?: return
        val label = intent.getStringExtra(EXTRA_PROMPT_BLOCK_LABEL) ?: pkg
        intent.removeExtra(EXTRA_PROMPT_BLOCK_PACKAGE)
        intent.removeExtra(EXTRA_PROMPT_BLOCK_LABEL)
        UsageLimitManager.markPrompted(this, pkg)
        confirmPermanentBlock(pkg, label, fromPrompt = true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == QR_SCAN_REQUEST_CODE) {
            val granted = results.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted && serverScan != null) {
                serverScan?.start()
                return
            }
            if (granted && blocklistScan != null) {
                blocklistScan?.start()
            } else {
                hideScanOverlay()
                transferSession = null
                statusBanner.text = "Camera permission needed — enable it in Settings."
                if (scanOverlayMode == "server") renderApps() else renderInviteUi()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dialogShownOnResume = false
        if (::lockDnsBtn.isInitialized) updateDnsUi(lockDnsBtn, softLockBtn)
        updateUninstallUi()
        if (cachedApps.isNotEmpty()) {
            renderApps()
        }
        maybePromptOverLimitApps()
        maybePromptBatteryExemption()
    }

    override fun onDestroy() {
        activeJob?.cancel()
        githubCheckJob?.cancel()
        uninstallTick?.cancel()
        pleadJob?.cancel()
        hideScanOverlay()
        transferSession = null
        try {
            unregisterReceiver(installResultReceiver)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    /** Pick a color for the current system theme (light or dark). */
    private fun themed(light: String, dark: String): Int {
        val night = resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return Color.parseColor(if (night) dark else light)
    }

    private fun dp(v: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun editorialTabButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            letterSpacing = 0.08f
            isAllCaps = true
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
            setPadding(dp(6), dp(8), dp(6), dp(8))
            minWidth = 0
            setSingleLine(true)
            setOnClickListener { onClick() }
        }
    }

    private fun editorialButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            letterSpacing = 0.08f
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minWidth = 0
            setOnClickListener { onClick() }
        }
    }

    private fun hairlineHorizontal(): android.view.View = android.view.View(this).apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(themed("#1A1D1B", "#F3EFE8"))
        }
    }

    private fun hairlineVertical(): android.view.View = android.view.View(this).apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(themed("#1A1D1B", "#F3EFE8"))
        }
    }

    private fun hairlineDividerDrawable(): android.graphics.drawable.Drawable = object : android.graphics.drawable.GradientDrawable() {
        override fun getIntrinsicHeight(): Int = dp(1)
        override fun getIntrinsicWidth(): Int = 1
        override fun draw(canvas: android.graphics.Canvas) {
            val lineColor = themed("#1A1D1B", "#F3EFE8")
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.color = lineColor
            canvas.drawRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), paint)
        }
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun savedServerUrl(): String {
        return prefs().getString(KEY_SERVER_URL, "") ?: ""
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(themed("#F9F7EF", "#26201A"))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(12))
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
        }

        titleView = TextView(this).apply {
            text = "DE-GOOP"
            textSize = 28f
            letterSpacing = -0.03f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            // Hold the title 3+ seconds to reveal the debug/label texts in
            // the header; hold again to hide them.
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        detailsHandler.removeCallbacks(detailsToggleRunnable)
                        detailsHandler.postDelayed(detailsToggleRunnable, DETAILS_HOLD_MS)
                        true
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL,
                    MotionEvent.ACTION_OUTSIDE -> {
                        detailsHandler.removeCallbacks(detailsToggleRunnable)
                        true
                    }
                    else -> false
                }
            }
        }

        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val isDo = dpm?.isDeviceOwnerApp(packageName) == true
        modeBadge = TextView(this).apply {
            text = if (isDo) {
                "Device Owner active — silent installs enabled. Social/media apps and third-party browsers are blocked; local DNS VPN and Chrome URLBlocklist filter the web."
            } else {
                "Standard mode (not Device Owner). App blocking is limited without device owner privileges."
            }
            textSize = 13f
            setTextColor(themed(if (isDo) "#047857" else "#B91C1C", if (isDo) "#6EE7B7" else "#F2A7A0"))
            setPadding(0, dp(4), 0, dp(10))
            // Debug/label text: hidden until the title is held 3+ seconds.
            visibility = android.view.View.GONE
        }

        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(10))
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
        }
        serverTabBtn = editorialTabButton("Server") { switchMode("server") }
        fdroidTabBtn = editorialTabButton("F-Droid") { switchMode("fdroid") }
        updatesTabBtn = editorialTabButton("Updates") { switchMode("updates") }
        inviteTabBtn = editorialTabButton("Invite") { switchMode("invite") }
        blocksTabBtn = editorialTabButton("My blocks") { switchMode("blocks") }
        tabRow.addView(serverTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(hairlineVertical(), LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        tabRow.addView(fdroidTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(hairlineVertical(), LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        tabRow.addView(updatesTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(hairlineVertical(), LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        tabRow.addView(inviteTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(hairlineVertical(), LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        tabRow.addView(blocksTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }

        serverInput = EditText(this).apply {
            setText(savedServerUrl())
            hint = "http://192.168.x.x:4466"
            isSingleLine = true
            textSize = 14f
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setHintTextColor(themed("#6A716D", "#A4988B"))
            setBackgroundColor(themed("#F3EFE4", "#26201A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val refreshBtn = editorialButton("Refresh") {
            val clean = normalizeBaseUrl(serverInput.text.toString())
            if (clean.isEmpty()) {
                statusBanner.text = "Enter a server IP first (e.g. http://192.168.1.42:4466)"
                return@editorialButton
            }
            serverInput.setText(clean)
            prefs().edit().putString(KEY_SERVER_URL, clean).apply()
            fetchCatalog()
        }

        val scanServerBtn = editorialButton("Scan QR") { startServerScan() }
        serverRow.addView(serverInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        serverRow.addView(refreshBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        serverRow.addView(scanServerBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })

        fdroidRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
            visibility = android.view.View.GONE
        }
        searchInput = EditText(this).apply {
            hint = "Search F-Droid (e.g. maps, notes)"
            isSingleLine = true
            textSize = 14f
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setHintTextColor(themed("#6A716D", "#A4988B"))
            setBackgroundColor(themed("#F3EFE4", "#26201A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val searchBtn = editorialButton("Search") { searchFdroid(searchInput.text.toString()) }
        fdroidRow.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        fdroidRow.addView(searchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        updatesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
            visibility = android.view.View.GONE
        }
        val updatesHint = TextView(this).apply {
            text = "Check installed apps for newer F-Droid versions."
            textSize = 13f
            setTextColor(themed("#5F6763", "#BEB5A6"))
        }
        val checkUpdatesBtn = editorialButton("Check") { checkFdroidUpdates() }
        updatesRow.addView(updatesHint, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        updatesRow.addView(checkUpdatesBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        statusBanner = TextView(this).apply {
            text = "Loading app catalog..."
            textSize = 13f
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, dp(8), 0, 0)
            visibility = android.view.View.GONE
        }

        header.addView(titleView)
        header.addView(hairlineHorizontal(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        header.addView(modeBadge)
        header.addView(tabRow)
        val serverControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
            setDividerDrawable(hairlineDividerDrawable())
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        }
        header.addView(serverControls)
        lockDnsBtn = editorialButton("Lock DNS (permanent)") {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            if (dpm?.isDeviceOwnerApp(packageName) != true) {
                Toast.makeText(this@AppManagerActivity, "Device Owner required", Toast.LENGTH_SHORT).show()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this@AppManagerActivity)
                    .setTitle("Lock DNS permanently?")
                    .setMessage("This switches DNS to social-media blocking and cannot be undone from the app. Make sure WhatsApp/Signal signup is complete first.")
                    .setPositiveButton("Lock") { _, _ ->
                        PrivateDnsManager.lock(this@AppManagerActivity)
                        updateDnsUi(lockDnsBtn, softLockBtn)
                        statusBanner.text = "DNS locked: social-media blocking active permanently."
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        softLockBtn = editorialButton("Soft lock (5 min)") {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            if (dpm?.isDeviceOwnerApp(packageName) != true) {
                Toast.makeText(this@AppManagerActivity, "Device Owner required", Toast.LENGTH_SHORT).show()
            } else if (!PrivateDnsManager.isSoftLocked(this@AppManagerActivity)) {
                PrivateDnsManager.enableSoftLock(this@AppManagerActivity)
                statusBanner.text = "Soft lock enabled: social blocking active. Unlock DNS for 5 minutes when ready."
                updateDnsUi(lockDnsBtn, softLockBtn)
            } else {
                val started = PrivateDnsManager.startSoftWindow(this@AppManagerActivity)
                if (started < 0) {
                    Toast.makeText(this@AppManagerActivity, "Cooling down — try again later", Toast.LENGTH_SHORT).show()
                } else {
                    statusBanner.text = "DNS unlocked for $started minutes…"
                    scope.launch {
                        delay(started * 60_000L)
                        PrivateDnsManager.enforceDefaultDns(this@AppManagerActivity)
                        updateDnsUi(lockDnsBtn, softLockBtn)
                    }
                    updateDnsUi(lockDnsBtn, softLockBtn)
                }
            }
        }
        serverControls.addView(lockDnsBtn)
        serverControls.addView(softLockBtn)
        vpnStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, dp(4), 0, 0)
            visibility = android.view.View.GONE
        }
        serverControls.addView(vpnStatus)
        vpnRestartBtn = editorialButton("Restart DNS VPN") {
            DnsVpnManager.restart(this@AppManagerActivity)
            statusBanner.text = "DNS VPN restart requested."
            updateDnsUi(lockDnsBtn, softLockBtn)
        }
        serverControls.addView(vpnRestartBtn)
        vpnToggleBtn = editorialButton("VPN") { onVpnToggleClick() }
        serverControls.addView(vpnToggleBtn)
        externalVpnBtn = editorialButton("External VPN") { onExternalVpnClick() }
        serverControls.addView(externalVpnBtn)
        diagLog = TextView(this).apply {
            textSize = 11f
            setTextColor(themed("#6A716D", "#A4988B"))
            setPadding(0, dp(4), 0, 0)
            visibility = android.view.View.GONE
        }
        serverControls.addView(diagLog)
        updateDnsUi(lockDnsBtn, softLockBtn)
        uninstallBtn = editorialButton("Factory reset phone") { onUninstallClick() }
        uninstallTimeoutBtn = editorialButton("Change timeout (+24 h)") {
            val raised = FactoryResetManager.extendTimeout(this@AppManagerActivity)
            Toast.makeText(
                this@AppManagerActivity,
                "Timeout raised to ${raised / 3_600_000L} h (can only be raised)",
                Toast.LENGTH_SHORT
            ).show()
            updateUninstallUi()
        }
        uninstallStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, dp(4), 0, 0)
            visibility = android.view.View.GONE
        }
        serverControls.addView(uninstallBtn)
        serverControls.addView(uninstallTimeoutBtn)
        serverControls.addView(uninstallStatus)
        val contactBtn = editorialButton("Contact developer") {
            val intent = Intent(Intent.ACTION_SENDTO).apply {
                data = android.net.Uri.parse("mailto:wimjan@daum.net")
                putExtra(Intent.EXTRA_SUBJECT, "de-goop feedback")
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this@AppManagerActivity, "No email app found (wimjan@daum.net)", Toast.LENGTH_LONG).show()
            }
        }
        serverControls.addView(contactBtn)
        updateUninstallUi()
        header.addView(serverRow)
        header.addView(fdroidRow)
        header.addView(updatesRow)
        header.addView(statusBanner)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
            setBackgroundColor(themed("#F9F7EF", "#26201A"))
        }

        val scroll = ScrollView(this).apply {
            addView(listContainer, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(themed("#1A1D1B", "#F3EFE8"))
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        updateTabUi()
    }

    private fun toggleDetails() {
        detailsExpanded = !detailsExpanded
        applyDetailsVisibility()
    }

    private fun applyDetailsVisibility() {
        val v = if (detailsExpanded) android.view.View.VISIBLE else android.view.View.GONE
        val server = mode == "server"
        modeBadge.visibility = v
        vpnStatus.visibility = if (server) v else android.view.View.GONE
        diagLog.visibility = if (server) v else android.view.View.GONE
        uninstallStatus.visibility = if (server) v else android.view.View.GONE
        statusBanner.visibility = v
    }

    private fun uiLive(gen: Int): Boolean = gen == uiGeneration

    private fun switchMode(newMode: String) {
        uiGeneration++
        loadingJob?.cancel()
        dotsJob?.cancel()
        activeJob?.cancel()
        githubCheckJob?.cancel()
        stopBlocklistScanOnly()
        mode = newMode
        updateTabUi()
        cachedApps = emptyList()
        when (mode) {
            "server" -> fetchCatalog()
            "updates" -> {
                statusBanner.text = "Checking updates (F-Droid + GitHub)..."
                renderApps()
                checkFdroidUpdates()
                checkGitHubUpdate()
            }
            "blocks" -> {
                statusBanner.text = "Block apps you installed yourself. A watched app will prompt you after 30 minutes of screen time."
                showBlocksLoading()
                val gen = uiGeneration
                loadingJob = scope.launch {
                    val apps = withContext(Dispatchers.IO) { installedAppsForBlocking() }
                    if (!uiLive(gen)) return@launch
                    blocksApps = apps
                    dotsJob?.cancel()
                    if (mode == "blocks") renderPersonalBlocks()
                }
            }
            "invite" -> {
                statusBanner.text = "Invite friend: scan the QR below or open the public page. No server hosting needed."
                renderInviteUi()
            }
            else -> {
                statusBanner.text = "Search F-Droid. Results are auto-filtered for social/media/distraction risk."
                renderApps()
            }
        }
    }

    private fun updateTabUi() {
        val server = mode == "server"
        serverRow.visibility = if (server) android.view.View.VISIBLE else android.view.View.GONE
        fdroidRow.visibility = if (mode == "fdroid") android.view.View.VISIBLE else android.view.View.GONE
        updatesRow.visibility = if (mode == "updates") android.view.View.VISIBLE else android.view.View.GONE
        serverTabBtn.alpha = if (mode == "server") 1f else 0.6f
        fdroidTabBtn.alpha = if (mode == "fdroid") 1f else 0.6f
        updatesTabBtn.alpha = if (mode == "updates") 1f else 0.6f
        inviteTabBtn.alpha = if (mode == "invite") 1f else 0.6f
        blocksTabBtn.alpha = if (mode == "blocks") 1f else 0.6f
        if (::vpnToggleBtn.isInitialized) {
            val v = if (server) android.view.View.VISIBLE else android.view.View.GONE
            vpnToggleBtn.visibility = v
            externalVpnBtn.visibility = v
            vpnRestartBtn.visibility = v
            vpnStatus.visibility = if (server && detailsExpanded) android.view.View.VISIBLE else android.view.View.GONE
            diagLog.visibility = if (server && detailsExpanded) android.view.View.VISIBLE else android.view.View.GONE
            uninstallBtn.visibility = v
            uninstallStatus.visibility = if (server && detailsExpanded) android.view.View.VISIBLE else android.view.View.GONE
            if (server) updateDnsUi(lockDnsBtn, softLockBtn) else {
                lockDnsBtn.visibility = android.view.View.GONE
                softLockBtn.visibility = android.view.View.GONE
                uninstallTimeoutBtn.visibility = android.view.View.GONE
            }
        }
    }

    private fun fetchCatalog() {
        val baseUrl = normalizeBaseUrl(serverInput.text.toString())
        if (baseUrl.isEmpty()) {
            statusBanner.text = "Enter a server IP first (e.g. http://192.168.1.42:4466)"
            return
        }
        statusBanner.text = "Fetching $baseUrl/api/apps..."

        activeJob?.cancel()
        val gen = uiGeneration
        activeJob = scope.launch {
            try {
                val apps = withContext(Dispatchers.IO) {
                    val conn = URL("$baseUrl/api/apps").openConnection() as HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 10000
                    conn.requestMethod = "GET"
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        throw IllegalStateException("Server returned HTTP ${conn.responseCode}")
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val arr = json.getJSONArray("apps")
                    List(arr.length()) { idx ->
                        val o = arr.getJSONObject(idx)
                        val apkFiles = if (o.has("apks")) {
                            val apkArr = o.getJSONArray("apks")
                            List(apkArr.length()) { k ->
                                val f = apkArr.getJSONObject(k)
                                ApkFile(
                                    name = f.getString("name"),
                                    url = f.getString("url"),
                                    sha256 = f.optString("sha256", "")
                                )
                            }
                        } else emptyList()
                        ManagedApp(
                            name = o.optString("name", o.optString("label")),
                            packageName = o.getString("packageName"),
                            versionCode = o.getLong("versionCode"),
                            versionName = o.optString("versionName", "1.0"),
                            sizeMb = o.optString("sizeMb", "?"),
                            sha256 = o.optString("sha256", ""),
                            downloadUrl = o.getString("downloadUrl"),
                            description = o.optString("description", ""),
                            apkFiles = apkFiles
                        )
                    }
                }
                if (!uiLive(gen)) return@launch
                cachedApps = apps
                statusBanner.text = "${apps.size} app(s) available from $baseUrl"
                renderApps()
            } catch (e: Exception) {
                if (!uiLive(gen)) return@launch
                statusBanner.text = "Could not reach $baseUrl (${e.message})"
                renderApps()
            }
        }
    }

    private fun installedVersionCode(pkg: String): Long? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(pkg, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun installedVersionName(pkg: String): String? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(pkg, 0)
            }
            info.versionName
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun renderApps() {
        listContainer.removeAllViews()
        if (mode == "updates") {
            listContainer.addView(renderGitHubCard(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) })
        }
        if (mode == "server") {
            listContainer.addView(renderMessengerGuide(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) })
        }
        if (cachedApps.isEmpty()) {
            val msg = when (mode) {
                "server" -> "No apps loaded yet. Verify your PC IP/port (4466) and tap Refresh."
                "updates" -> "No F-Droid updates found (or not checked yet)."
                else -> "Search F-Droid above. Results auto-hide likely social/media apps."
            }
            val empty = TextView(this).apply {
                text = msg
                setTextColor(themed("#6A716D", "#A4988B"))
                textSize = 14f
            }
            listContainer.addView(empty)
            return
        }

        for (app in cachedApps) {
            val installedCode = installedVersionCode(app.packageName)
            val installedName = installedVersionName(app.packageName)
            val isThisBusy = busyPackage == app.packageName

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(themed("#FFFDF8", "#2C2620"))
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }

            val nameView = TextView(this).apply {
                text = app.name
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(themed("#1A1D1B", "#F3EFE8"))
            }

            val pkgView = TextView(this).apply {
                text = app.packageName
                textSize = 12f
                setTextColor(themed("#5F6763", "#C5BBAE"))
                setPadding(0, dp(2), 0, dp(4))
            }

            val descView = TextView(this).apply {
                text = app.description
                textSize = 13f
                setTextColor(themed("#5F6763", "#BEB5A6"))
            }

            val verText = when {
                mode == "updates" && installedCode != null && app.versionCode > installedCode ->
                    "Installed: v$installedName ($installedCode)  →  F-Droid update: v${app.versionName} (${app.versionCode})"
                mode == "updates" ->
                    "Installed: v${installedName ?: "?"} (${installedCode ?: "?"})  •  F-Droid: v${app.versionName} (${app.versionCode})"
                mode == "fdroid" && installedCode == null ->
                    "Not installed  •  F-Droid suggested v${app.versionName} (${app.versionCode})"
                mode == "fdroid" && installedCode != null ->
                    "Installed: v$installedName ($installedCode)  •  F-Droid: v${app.versionName} (${app.versionCode})"
                installedCode == null ->
                    "Not installed  •  Server: v${app.versionName} (${app.versionCode})  •  ${app.sizeMb} MB"
                app.versionCode > installedCode ->
                    "Installed: v$installedName ($installedCode)  →  Update: v${app.versionName} (${app.versionCode})  •  ${app.sizeMb} MB"
                else ->
                    "Installed: v$installedName ($installedCode)  •  Up to date  •  ${app.sizeMb} MB"
            }

            val verView = TextView(this).apply {
                text = verText
                textSize = 12.5f
                setTextColor(
                    themed(
                        if (installedCode != null && app.versionCode > installedCode) "#B45309" else "#64748B",
                        if (installedCode != null && app.versionCode > installedCode) "#FCD34D" else "#A4988B"
                    )
                )
                setPadding(0, dp(6), 0, dp(10))
            }

            if (app.blockedReason != null) {
                val blocked = TextView(this).apply {
                    text = "Blocked by content policy: ${app.blockedReason}"
                    textSize = 12.5f
                    setTextColor(themed("#8A3A2F", "#F2B29A"))
                    setPadding(0, 0, 0, dp(8))
                }
                card.addView(nameView)
                card.addView(pkgView)
                if (app.description.isNotBlank()) card.addView(descView)
                card.addView(verView)
                card.addView(blocked)
                listContainer.addView(card, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) })
                continue
            }

            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

            val installBtn = editorialButton("") { startInstall(app) }.apply {
                text = when {
                    isThisBusy -> busyLabel.ifBlank { "Working..." }
                    installedCode == null -> "Install"
                    app.versionCode > installedCode -> "Update"
                    else -> "Reinstall"
                }
                isEnabled = busyPackage == null
            }
            btnRow.addView(installBtn)

            if (installedCode != null) {
                val launchIntent = packageManager.getLaunchIntentForPackage(app.packageName)
                if (launchIntent != null && app.packageName != packageName) {
                    val openBtn = editorialButton("Open") {
                        try { startActivity(launchIntent) } catch (_: Exception) {
                            Toast.makeText(this@AppManagerActivity, "Could not launch ${app.name}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    btnRow.addView(openBtn, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(8) })
                }
            }

            card.addView(nameView)
            card.addView(pkgView)
            if (app.description.isNotBlank()) card.addView(descView)
            card.addView(verView)
            card.addView(btnRow)

            listContainer.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) })
        }
    }

    private fun startInstall(app: ManagedApp) {
        if (AppBlocklist.isBlocked(this, app.packageName)) {
            Toast.makeText(this, "Blocked by policy: ${app.packageName}", Toast.LENGTH_SHORT).show()
            return
        }
        val reason = app.blockedReason ?: moderationReason(app.name, app.packageName, app.description)
        if (reason != null) {
            Toast.makeText(this, "Blocked by content policy: $reason", Toast.LENGTH_LONG).show()
            return
        }
        if (isManagedMessenger(app)) {
            // Managed builds must be checksum-verified AND attest-gated; no other path exists.
            if (app.sha256.isBlank()) {
                Toast.makeText(this, "Patched Messenger build needs a checksum from the server before install", Toast.LENGTH_LONG).show()
                return
            }
            requireFeedRemovalAttestation(app) { proceedInstall(app, allowUnverified = false) }
            return
        }
        if (app.sha256.isBlank()) {
            // The artifact has no checksum available (e.g. F-Droid). Require explicit
            // operator confirmation before downloading and installing an unverified APK.
            AlertDialog.Builder(this)
                .setTitle("Unverified install")
                .setMessage("${app.name} has no checksum available (F-Droid does not provide one via this API). The download will NOT be verified before install. Install anyway?")
                .setPositiveButton("Install anyway") { _, _ -> proceedInstall(app, allowUnverified = true) }
                .setNegativeButton("Cancel") { _, _ -> }
                .show()
            return
        }
        proceedInstall(app, allowUnverified = false)
    }

    /** The managed Messenger build is the only managed package with special install rules. */
    private fun isManagedMessenger(app: ManagedApp): Boolean =
        app.packageName == DnsConfig.MANAGED_MESSENGER_PACKAGE

    /**
     * The only install path for the managed Messenger build: an explicit operator
     * attestation that the build contains the feed removal. Fails closed — declining
     * (or not checking the box) aborts the install. This is not an automated
     * bytecode check.
     */
    private fun requireFeedRemovalAttestation(app: ManagedApp, onProceed: () -> Unit) {
        val checkbox = android.widget.CheckBox(this).apply {
            text = "I verified this build contains the feed removal"
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setPadding(0, dp(12), 0, 0)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Patched Messenger — feed removal required")
            .setMessage(
                "${app.name}\n${app.packageName}\n\n" +
                "Only Messenger builds with the feed removal may be installed. " +
                "Verify the patch really removes the feed (no feed button/tab) before installing. " +
                "Unsigned or unverified builds are never installed."
            )
            .setView(checkbox)
            .setPositiveButton("Install") { _, _ -> onProceed() }
            .setNegativeButton("Cancel") { _, _ ->
                Toast.makeText(this, "Install cancelled — feed removal not attested", Toast.LENGTH_LONG).show()
            }
            .show()
        val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positive.isEnabled = false
        checkbox.setOnCheckedChangeListener { _, checked -> positive.isEnabled = checked }
    }

    /** Guided steps for the managed Messenger build — shown at the top of the Server tab. */
    private fun renderMessengerGuide(): TextView = TextView(this).apply {
        text = "Messenger — patched build (Morphe-style flow)\n\n" +
            "de-goop never hosts or redistributes the official Messenger APK — it guides you, exactly like Morphe.\n" +
            "1. Obtain the official Messenger APK from an authorized source (e.g. Play Store).\n" +
            "2. Patch it offline (Morphe) — keep the feed removal, use the managed package id:\n" +
            "   ${DnsConfig.MANAGED_MESSENGER_PACKAGE}\n" +
            "3. Serve the patched build via the server (apks/) and install here — installs are only\n" +
            "   allowed after you attest that this build contains the feed removal."
        textSize = 11.5f
        setTextColor(themed("#6E3B32", "#EFC39F"))
        setBackgroundColor(themed("#FBF1E8", "#2C2620"))
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun proceedInstall(app: ManagedApp, allowUnverified: Boolean) {
        if (isManagedMessenger(app) && allowUnverified) {
            // Never let an unverifiable Messenger build through this path.
            statusBanner.text = "Refused: patched Messenger install requires verification"
            Toast.makeText(this, "Patched Messenger install requires a checksum — no unverified path", Toast.LENGTH_LONG).show()
            return
        }
        busyPackage = app.packageName
        busyLabel = "Starting..."
        statusBanner.text = "Installing ${app.name}..."
        renderApps()
        val gen = uiGeneration

        scope.launch {
            try {
                val resolved = if (mode == "fdroid" || mode == "updates") {
                    withContext(Dispatchers.IO) { resolveFdroidDownload(app) }
                } else app
                val reason2 = resolved.blockedReason ?: moderationReason(resolved.name, resolved.packageName, resolved.description)
                if (reason2 != null) {
                    throw SecurityException("Blocked by content policy: $reason2")
                }
                val files = if (resolved.apkFiles.isNotEmpty()) {
                    resolved.apkFiles.map { InstallableApk(it.name, it.url, it.sha256) }
                } else {
                    listOf(InstallableApk("base.apk", resolved.downloadUrl, resolved.sha256))
                }
                ApkInstaller.downloadAndInstall(
                    context = applicationContext,
                    packageName = resolved.packageName,
                    files = files,
                    allowUnverified = allowUnverified,
                    onProgress = { label ->
                        busyLabel = label
                        if (uiLive(gen)) {
                            statusBanner.text = "${app.name}: $label"
                            renderApps()
                        }
                    }
                )
                // commit() returned: the system installer now owns the session. For self-updates
                // the process is killed mid-install, so this banner is the last thing shown —
                // success/failure arrives via InstallResultReceiver toast (and app restart).
                busyPackage = null
                busyLabel = ""
                if (uiLive(gen)) {
                    statusBanner.text =
                        "${app.name}: committed to system installer — wait ~30s, a toast will confirm"
                    renderApps()
                }
            } catch (e: Exception) {
                busyPackage = null
                busyLabel = ""
                if (uiLive(gen)) {
                    statusBanner.text = "Failed ${app.name}: ${e.message}"
                    renderApps()
                }
                Toast.makeText(this@AppManagerActivity, "Failed ${app.name}: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun searchFdroid(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            Toast.makeText(this, "Enter a search term", Toast.LENGTH_SHORT).show()
            return
        }
        activeJob?.cancel()
        val gen = uiGeneration
        statusBanner.text = "Searching F-Droid for \"$q\"..."
        activeJob = scope.launch {
            try {
                val apps = withContext(Dispatchers.IO) {
                    val url = "https://search.f-droid.org/api/search_apps?q=" + java.net.URLEncoder.encode(q, "UTF-8")
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 10000
                    conn.readTimeout = 15000
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("User-Agent", "DumbphoneMDM/1.0")
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        throw IllegalStateException("Search HTTP ${conn.responseCode}")
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(body)
                    val arr = root.optJSONArray("apps") ?: org.json.JSONArray()
                    val out = mutableListOf<ManagedApp>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val name = o.optString("name", "").trim()
                        val summary = o.optString("summary", "").trim()
                        val pkgUrl = o.optString("url", "")
                        val pkg = pkgUrl.substringAfterLast('/').trim()
                        if (pkg.isBlank() || !pkg.contains('.')) continue
                        val reason = moderationReason(name, pkg, summary)
                        if (reason != null) continue
                        out.add(
                            ManagedApp(
                                name = name.ifBlank { pkg },
                                packageName = pkg,
                                versionCode = 0L,
                                versionName = "?",
                                sizeMb = "?",
                                sha256 = "",
                                downloadUrl = "",
                                description = summary,
                                source = "fdroid",
                                blockedReason = null
                            )
                        )
                    }
                    out
                }
                if (!uiLive(gen)) return@launch
                cachedApps = apps
                statusBanner.text = "${apps.size} allowed result(s) shown (social/media results filtered out)."
                renderApps()
            } catch (e: Exception) {
                if (!uiLive(gen)) return@launch
                statusBanner.text = "F-Droid search failed: ${e.message}"
                renderApps()
            }
        }
    }

    private fun resolveFdroidDownload(app: ManagedApp): ManagedApp {
        val resolved = resolveFdroidPackage(app) ?: throw IllegalStateException("No installable version found")

        // Best-effort metadata moderation from fdroiddata YAML (categories/antifeatures).
        val metaReason = fetchFdroidMetadataReason(resolved.packageName, resolved.name, resolved.description)
        val finalReason = resolved.blockedReason ?: metaReason ?: moderationReason(resolved.name, resolved.packageName, resolved.description)
        if (finalReason != null) {
            return resolved.copy(blockedReason = finalReason)
        }
        return resolved.copy(blockedReason = null)
    }

    private fun fetchFdroidMetadataReason(packageName: String, name: String, summary: String): String? {
        return try {
            val conn = URL("https://gitlab.com/fdroid/fdroiddata/-/raw/master/metadata/${java.net.URLEncoder.encode(packageName, "UTF-8")}.yml").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "DumbphoneMDM/1.0")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val text = conn.inputStream.bufferedReader().use { it.readText().take(20000) }
            val categories = Regex("(?m)^Categories:\\s*\\n((?:\\s*-.*\\n)+)").find(text)?.groupValues?.get(1).orEmpty()
            val anti = Regex("(?m)^AntiFeatures:.*?(?=^[A-Za-z]|\\z)", RegexOption.DOT_MATCHES_ALL).find(text)?.value.orEmpty()
            moderationReason(name, packageName, summary, categories + "\n" + anti)
        } catch (_: Exception) {
            null
        }
    }

    private fun checkFdroidUpdates() {
        activeJob?.cancel()
        val gen = uiGeneration
        statusBanner.text = "Checking F-Droid for updates..."
        renderApps()
        activeJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val pmApps = packageManager.getInstalledApplications(0)
                    val candidates = pmApps.map { it.packageName }
                        .filter { it != packageName }
                        .filter { !it.startsWith("android") && !it.startsWith("com.android.") }
                        .sorted()
                    val updates = mutableListOf<ManagedApp>()
                    var checked = 0
                    for (pkg in candidates) {
                        checked++
                        if (checked % 10 == 0) {
                            val c = checked
                            withContext(Dispatchers.Main) {
                                if (uiLive(gen)) {
                                    statusBanner.text = "Checking F-Droid updates... ($c/${candidates.size})"
                                }
                            }
                        }
                        val installedCode = installedVersionCode(pkg) ?: continue
                        val info = try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                            } else {
                                @Suppress("DEPRECATION")
                                packageManager.getPackageInfo(pkg, 0)
                            }
                        } catch (_: Exception) { null } ?: continue
                        val label = try {
                            packageManager.getApplicationLabel(info.applicationInfo).toString()
                        } catch (_: Exception) { pkg.substringAfterLast('.') }
                        val app = ManagedApp(
                            name = label,
                            packageName = pkg,
                            versionCode = 0L,
                            versionName = "?",
                            sizeMb = "?",
                            sha256 = "",
                            downloadUrl = "",
                            description = "Installed app",
                            source = "fdroid"
                        )
                        val reason = moderationReason(label, pkg, "")
                        if (reason != null) continue
                        val resolved = try { resolveFdroidPackage(app) } catch (_: Exception) { null } ?: continue
                        if (resolved.versionCode > installedCode) {
                            updates.add(resolved)
                        }
                    }
                    updates.sortedBy { it.name.lowercase() }
                }
                if (!uiLive(gen)) return@launch
                cachedApps = result
                statusBanner.text = if (result.isEmpty()) {
                    "No F-Droid updates found for installed apps."
                } else {
                    "${result.size} F-Droid update(s) available."
                }
                renderApps()
            } catch (e: Exception) {
                if (!uiLive(gen)) return@launch
                statusBanner.text = "Update check failed: ${e.message}"
                renderApps()
            }
        }
    }

    private fun checkGitHubUpdate() {
        githubCheckJob?.cancel()
        githubCheckFailed = false
        githubLoading = true
        renderApps()
        val gen = uiGeneration
        githubCheckJob = scope.launch {
            val latest = GitHubUpdate.fetchLatest()
            githubLoading = false
            githubCheckFailed = latest == null
            githubLatest = latest
            if (uiLive(gen)) renderApps()
        }
    }

    private fun startGitHubUpdate() {
        val latest = githubLatest ?: return
        val currentCode = installedVersionCode(packageName)
        if (currentCode != null && latest.versionCode <= currentCode) return
        busyPackage = packageName
        busyLabel = "Starting..."
        statusBanner.text = "Updating de-goop to v${latest.versionName}..."
        renderApps()
        val gen = uiGeneration
        scope.launch {
            try {
                ApkInstaller.downloadAndInstall(
                    context = applicationContext,
                    packageName = packageName,
                    files = listOf(InstallableApk("dumbphone-dpc.apk", latest.apkUrl, latest.sha256)),
                    onProgress = { label ->
                        busyLabel = label
                        if (uiLive(gen)) {
                            statusBanner.text = "de-goop: $label"
                            renderApps()
                        }
                    }
                )
                busyPackage = null
                busyLabel = ""
                if (uiLive(gen)) {
                    statusBanner.text =
                        "de-goop: committed to system installer — wait ~30s, a toast will confirm"
                    renderApps()
                }
            } catch (e: Exception) {
                busyPackage = null
                busyLabel = ""
                if (uiLive(gen)) {
                    statusBanner.text = "de-goop update failed: ${e.message}"
                    renderApps()
                }
                Toast.makeText(this@AppManagerActivity, "de-goop update failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderGitHubCard(): LinearLayout {
        val currentCode = installedVersionCode(packageName)
        val currentName = installedVersionName(packageName)
        val latest = githubLatest
        val isBusy = busyPackage == packageName

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val nameView = TextView(this).apply {
            text = "de-goop (this app)"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
        }

        val pkgView = TextView(this).apply {
            text = packageName
            textSize = 12f
            setTextColor(themed("#5F6763", "#C5BBAE"))
            setPadding(0, dp(2), 0, dp(4))
        }

        val hasUpdate = latest != null && currentCode != null && latest.versionCode > currentCode
        val updateLabel = latest?.versionName ?: ""

        val verText = when {
            githubLoading -> "Checking GitHub for updates..."
            githubCheckFailed -> "Could not reach the GitHub release — tap Check to retry."
            latest == null -> "Current: v$currentName ($currentCode)"
            hasUpdate -> "Current: v$currentName ($currentCode)  →  Latest: v${latest.versionName} (${latest.versionCode})"
            else -> "Up to date: v$currentName ($currentCode)"
        }

        val verView = TextView(this).apply {
            text = verText
            textSize = 12.5f
            setTextColor(
                themed(
                    if (hasUpdate) "#B45309" else "#64748B",
                    if (hasUpdate) "#FCD34D" else "#A4988B"
                )
            )
            setPadding(0, dp(6), 0, dp(10))
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val btn = editorialButton("") {
            when {
                isBusy -> {}
                githubLoading -> {}
                githubCheckFailed -> checkGitHubUpdate()
                latest == null -> checkGitHubUpdate()
                hasUpdate -> startGitHubUpdate()
            }
        }.apply {
            text = when {
                isBusy -> busyLabel.ifBlank { "Working..." }
                githubLoading -> "Checking..."
                githubCheckFailed -> "Check"
                latest == null -> "Check"
                hasUpdate -> "Update to v$updateLabel"
                else -> "Up to date"
            }
            isEnabled = !isBusy && !githubLoading && (githubCheckFailed || latest == null || hasUpdate)
        }
        btnRow.addView(btn)

        card.addView(nameView)
        card.addView(pkgView)
        card.addView(verView)
        card.addView(btnRow)
        return card
    }

    private fun resolveFdroidPackage(app: ManagedApp): ManagedApp? {
        val conn = URL("https://f-droid.org/api/v1/packages/${java.net.URLEncoder.encode(app.packageName, "UTF-8")}").openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 10000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "DumbphoneMDM/1.0")
        if (conn.responseCode == HttpURLConnection.HTTP_NOT_FOUND) return null
        if (conn.responseCode != HttpURLConnection.HTTP_OK) {
            throw IllegalStateException("F-Droid package lookup HTTP ${conn.responseCode}")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val json = JSONObject(body)
        val suggested = json.optLong("suggestedVersionCode", -1L)
        val packages = json.optJSONArray("packages")
        var versionName = app.versionName
        var versionCode = suggested
        if (packages != null) {
            for (i in 0 until packages.length()) {
                val p = packages.getJSONObject(i)
                if (p.optLong("versionCode", -1L) == suggested) {
                    versionName = p.optString("versionName", versionName)
                    break
                }
            }
            if (versionCode <= 0L && packages.length() > 0) {
                val p = packages.getJSONObject(0)
                versionCode = p.optLong("versionCode", 0L)
                versionName = p.optString("versionName", versionName)
            }
        }
        if (versionCode <= 0L) return null
        val downloadUrl = "https://f-droid.org/repo/${java.net.URLEncoder.encode(app.packageName, "UTF-8")}_$versionCode.apk"
        return app.copy(versionCode = versionCode, versionName = versionName, downloadUrl = downloadUrl)
    }

    private fun moderationReason(name: String, packageName: String, summary: String, extraMetadata: String = ""): String? {
        val hay = "$name $packageName $summary $extraMetadata".lowercase()

        // only block clear social/video/media-distraction packages by package tokens; be careful not to overblock.
        val pkg = packageName.lowercase()
        val hardPkgHits = listOf(
            "youtube", "tiktok", "musically", "instagram", "facebook", "snapchat", "xiaohongshu", "rednote",
            "reddit", "twitter", "pinterest", "tumblr", "twitch", "bereal", "linkedin",
            "threads", "bsky", "bluesky", "shortvideo", "reels", "likee", "kwai", "douyin",
            "netflix", "disney", "hulu", "hbomax", "primevideo", "peacock", "crunchyroll", "tubitv", "pluto",
            "rumble", "bigo", "livu", "azar", "tango", "trovo",
            "flipboard", "smartnews", "newsbreak", "inshorts", "dailyhunt", "googlequicksearchbox",
            "temu", "shein", "aliexpress", "wish", "dhgate", "banggood", "joom", "lazada", "shopcider",
            "tinder", "hinge", "bumble", "grindr", "badoo", "okcupid", "happn", "feeld", "taimi", "yubo", "wizz",
            "polymarket", "draftkings", "fanduel", "bet365", "betmgm", "caesars", "unibet", "stake",
            "genshin", "honkai", "roblox", "clashofclans", "clashroyale", "coinmaster", "slotomania", "pokemongo",
            "character.ai", "replika", "kindroid", "janitor", "crushon", "polybuzz", "talkie",
            "duolingo", "headway", "blinkist", "shortform", "deepstash", "strava", "sweatcoin"
        )
        if (hardPkgHits.any { pkg.contains(it) || hay.contains(it) }) return "social/video app package"

        val blockedKeywords = listOf(
            "social network", "social media", "short video", "short-form video", "reels", "tiktok", "douyin", "kuaishou",
            "instagram", "facebook", "youtube", "snapchat", "pinterest", "bereal", "twitch", "rumble", "kick streaming",
            "video streaming", "streaming video", "livestream", "live stream", "drama shorts", "short drama", "vertical drama",
            "porn", "adult", "gambling", "casino", "sports betting", "sportsbook", "betting", "dating", "hookup",
            "nsfw", "imageboard", "infinite scroll", "messenger for facebook",
            "news aggregator", "newsfeed", "news feed", "shopping", "marketplace", "cheap deals",
            "ai companion", "chatbot companion", "roleplay ai", "microlearning", "brain training", "habit tracker"
        )
        for (k in blockedKeywords) {
            if (hay.contains(k)) return "matches blocked keyword: $k"
        }

        val blockedCategories = listOf("social network", "online media player", "multimedia")
        for (c in blockedCategories) {
            if (extraMetadata.lowercase().contains(c) && (hay.contains("video") || hay.contains("social") || hay.contains("fediverse") || hay.contains("youtube") || hay.contains("stream") || hay.contains("chat"))) {
                return "matches blocked media/social category"
            }
        }

        // Heuristic: youtube frontends / fediverse / media clients often declare NonFreeNet + video-ish names
        if (hay.contains("newpipe") || hay.contains("libretube") || hay.contains("invidious") || hay.contains("piped")) {
            return "video/social frontend"
        }
        if (hay.contains("fediverse") || hay.contains("mastodon") || hay.contains("lemmy") || hay.contains("pleroma")) {
            return "social/fediverse client"
        }

        // If app is already denied by DPC denylist/browser rule, block.
        if (AppBlocklist.isBlocked(this, packageName)) return "blocked by device policy"

        return null
    }

    private fun showBlocksLoading() {
        listContainer.removeAllViews()
        val base = "You've been stuck inside for so long\nYou've forgotten how the sun feels"
        val loadingText = TextView(this).apply {
            text = base + " ."
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            maxLines = Int.MAX_VALUE
            setSingleLine(false)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
        }
        listContainer.addView(loadingText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        dotsJob = scope.launch {
            val frames = listOf(" .", " ..", " ...")
            var i = 0
            while (isActive) {
                loadingText.text = base + frames[i % 3]
                i++
                delay(333)
            }
        }
    }

    private fun renderPersonalBlocks() {
        listContainer.removeAllViews()

        val hasAccess = UsageLimitManager.hasUsageAccess(this)
        val accessCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        accessCard.addView(TextView(this).apply {
            text = if (hasAccess) "Usage access: granted" else "Usage access needed for 30-minute screen-time prompts"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed(if (hasAccess) "#047857" else "#B45309", if (hasAccess) "#6EE7B7" else "#FCD34D"))
        })
        accessCard.addView(TextView(this).apply {
            text = "Pick apps to watch. After 30 minutes of screen time today, de-goop will ask if you want to block them permanently."
            textSize = 12.5f
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, dp(4), 0, if (hasAccess) 0 else dp(8))
        })
        if (!hasAccess) {
            accessCard.addView(editorialButton("Grant usage access") {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this@AppManagerActivity, "Could not open Usage Access settings", Toast.LENGTH_SHORT).show()
                }
            })
        }
        listContainer.addView(accessCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        val urlCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(themed("#FFFDF8", "#2C2620"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        urlCard.addView(TextView(this).apply {
            text = "Block a website in Chrome"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
        })
        urlCard.addView(TextView(this).apply {
            text = "Adds a domain to Chrome's MDM URL blocklist (e.g. example.com)."
            textSize = 12.5f
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, dp(4), 0, dp(8))
        })
        val urlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val urlInput = EditText(this).apply {
            hint = "example.com"
            isSingleLine = true
            textSize = 14f
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setHintTextColor(themed("#6A716D", "#A4988B"))
            setBackgroundColor(themed("#F3EFE4", "#26201A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val addUrlBtn = editorialButton("Block URL") {
            val domain = ChromePolicyManager.addUserBlockedDomain(this@AppManagerActivity, urlInput.text.toString())
            if (domain == null) {
                Toast.makeText(this@AppManagerActivity, "Enter a valid domain (e.g. example.com)", Toast.LENGTH_SHORT).show()
            } else {
                urlInput.setText("")
                Toast.makeText(this@AppManagerActivity, "Blocked in Chrome: $domain", Toast.LENGTH_SHORT).show()
                renderPersonalBlocks()
            }
        }
        urlRow.addView(urlInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        urlRow.addView(addUrlBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        urlCard.addView(urlRow)
        val custom = ChromePolicyManager.getUserBlockedDomains(this).sorted()
        if (custom.isNotEmpty()) {
            urlCard.addView(TextView(this).apply {
                text = "Your blocked sites: ${custom.joinToString(", ")}"
                textSize = 12f
                setTextColor(themed("#6A716D", "#A4988B"))
                setPadding(0, dp(8), 0, 0)
            })
        }
        listContainer.addView(urlCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        if (blocksApps == null) blocksApps = installedAppsForBlocking()
        val apps = blocksApps!!
        if (apps.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "No user-installed apps found."
                textSize = 14f
                setTextColor(themed("#6A716D", "#A4988B"))
            })
            return
        }

        for ((pkg, label) in apps) {
            val blocked = AppBlocklist.getUserBlockedPackages(this).contains(pkg) || AppBlocklist.isBlocked(this, pkg)
            val watched = UsageLimitManager.watchedPackages(this).contains(pkg)
            val usedMs = if (hasAccess) UsageLimitManager.usageMs(this, pkg) else 0L

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(themed("#FFFDF8", "#2C2620"))
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            card.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(themed("#1A1D1B", "#F3EFE8"))
            })
            card.addView(TextView(this).apply {
                text = pkg
                textSize = 12f
                setTextColor(themed("#5F6763", "#C5BBAE"))
                setPadding(0, dp(2), 0, dp(4))
            })
            val status = when {
                blocked && AppBlocklist.getUserBlockedPackages(this).contains(pkg) -> "Permanently blocked by you"
                blocked -> "Blocked by policy"
                watched && hasAccess -> "Watching • ${usedMs / 60000L} min used today / ${UsageLimitManager.limitMinutes()} min limit"
                watched -> "Watching for 30-minute limit"
                hasAccess -> "${usedMs / 60000L} min used today"
                else -> "Not watched"
            }
            card.addView(TextView(this).apply {
                text = status
                textSize = 12.5f
                setTextColor(
                    if (blocked) themed("#8A3A2F", "#F2B29A")
                    else themed("#5F6763", "#BEB5A6")
                )
                setPadding(0, 0, 0, dp(8))
            })

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val watchBtn = editorialButton("") {
                UsageLimitManager.setWatched(this@AppManagerActivity, pkg, !watched)
                if (!watched) UsageLimitManager.clearPrompted(this@AppManagerActivity, pkg)
                renderPersonalBlocks()
            }.apply {
                text = if (watched) "Stop watching" else "Watch 30 min"
                isEnabled = !blocked
            }
            row.addView(watchBtn)
            val blockBtn = editorialButton("") { confirmPermanentBlock(pkg, label, fromPrompt = false) }.apply {
                text = if (AppBlocklist.getUserBlockedPackages(this@AppManagerActivity).contains(pkg)) "Blocked" else "Block now"
                isEnabled = !AppBlocklist.getUserBlockedPackages(this@AppManagerActivity).contains(pkg)
            }
            row.addView(blockBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
            card.addView(row)

            listContainer.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) })
        }
    }

    private fun installedAppsForBlocking(): List<Pair<String, String>> {
        val pmApps = packageManager.getInstalledApplications(0)
        return pmApps.asSequence()
            .map { it.packageName to try { packageManager.getApplicationLabel(it).toString() } catch (_: Exception) { it.packageName } }
            .filter { (pkg, _) -> pkg != packageName }
            .filter { (pkg, _) -> !AppBlocklist.isProtectedPackage(pkg) }
            .filter { (pkg, _) -> packageManager.getLaunchIntentForPackage(pkg) != null || !isSystemPackage(pkg) || pkg == "com.android.chrome" }
            .sortedBy { it.second.lowercase() }
            .toList()
    }

    private fun isSystemPackage(pkg: String): Boolean = try {
        val info = packageManager.getApplicationInfo(pkg, 0)
        (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
    } catch (_: Exception) {
        false
    }

    private fun confirmPermanentBlock(pkg: String, label: String, fromPrompt: Boolean) {
        val isChrome = pkg == "com.android.chrome"
        if (isChrome && fromPrompt) {
            showChromeLimitPrompt(label)
            return
        }
        val mins = UsageLimitManager.usageMs(this, pkg) / 60000L
        val reason = if (fromPrompt) "You've used $label for $mins minutes today. That much time in one app can become an addiction.\n\n" else ""
        val first = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Permanently block $label?")
            .setMessage("${reason}This will permanently block $pkg on this device${if (pkg == "com.android.chrome") "" else " and remove it from storage"}. This cannot be removed in de-goop.")
            .setPositiveButton("Continue") { _, _ ->
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Confirm permanent block")
                    .setMessage("Second confirmation: block $label ($pkg) permanently?")
                    .setPositiveButton("Block permanently") { _, _ ->
                        applyPermanentBlock(pkg, label)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton(if (fromPrompt) "Not now" else "Cancel", null)
        if (fromPrompt) {
            first.setNeutralButton("Stop watching") { _, _ ->
                UsageLimitManager.setWatched(this, pkg, false)
                UsageLimitManager.clearPrompted(this, pkg)
                if (mode == "blocks") renderPersonalBlocks()
            }
        }
        first.show()
    }

    private fun showChromeLimitPrompt(label: String) {
        val input = EditText(this).apply {
            hint = "example.com (site to block in Chrome)"
            isSingleLine = true
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(this@AppManagerActivity).apply {
                text = "You used $label for more than 30 minutes today. Add a distracting site to block in Chrome, or open My blocks to block the app."
                textSize = 14f
            })
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Chrome screen-time limit")
            .setView(container)
            .setNegativeButton("Not now", null)
            .setNeutralButton("My blocks") { _, _ -> mode = "blocks"; updateTabUi(); renderPersonalBlocks() }
            .setPositiveButton("Block URL") { _, _ ->
                val domain = ChromePolicyManager.addUserBlockedDomain(this, input.text.toString())
                if (domain == null) {
                    Toast.makeText(this, "Enter a valid domain (e.g. example.com)", Toast.LENGTH_SHORT).show()
                    UsageLimitManager.clearPrompted(this, "com.android.chrome")
                } else {
                    Toast.makeText(this, "Blocked in Chrome: $domain", Toast.LENGTH_SHORT).show()
                    if (mode == "blocks") renderPersonalBlocks()
                }
            }
            .show()
    }

    private fun applyPermanentBlock(pkg: String, label: String) {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(this)
        if (dpm?.isDeviceOwnerApp(packageName) == true) {
            AppBlocklist.blockPackages(this, dpm, admin, arrayOf(pkg))
        }
        val added = AppBlocklist.addPermanentBlock(this, pkg)
        UsageLimitManager.setWatched(this, pkg, false)
        UsageLimitManager.markPrompted(this, pkg)
        statusBanner.text = if (added) "$label permanently blocked." else "$label was already blocked."
        if (mode == "blocks") renderPersonalBlocks()
    }

    private fun promptEligible(): Boolean =
        !isFinishing && !isDestroyed && pleadDialog?.isShowing != true && !dialogShownOnResume

    private fun maybePromptOverLimitApps() {
        if (!promptEligible()) return
        if (!UsageLimitManager.hasUsageAccess(this)) return
        val pkg = UsageLimitManager.allOverLimitApps(this).firstOrNull() ?: return
        val label = try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) { pkg }
        UsageLimitManager.markPrompted(this, pkg)
        dialogShownOnResume = true
        confirmPermanentBlock(pkg, label, fromPrompt = true)
    }

    private fun maybePromptBatteryExemption() {
        if (!promptEligible()) return
        if (batteryPromptDismissedThisSession) return
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        dialogShownOnResume = true
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Allow unrestricted battery usage?")
            .setMessage("de-goop keeps the DNS VPN and the blocking watchdog running in the background. Allow unrestricted battery usage so it isn't throttled by the OS.")
            .setPositiveButton("Allow") { _, _ ->
                try {
                    startActivity(
                        android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(android.net.Uri.parse("package:$packageName"))
                    )
                } catch (_: Exception) {}
            }
            .setNegativeButton("Later") { _, _ -> batteryPromptDismissedThisSession = true }
            .show()
    }

    private fun renderInviteUi() {
        listContainer.removeAllViews()

        // ---- public invite QR (unchanged) ----
        val checksum = InviteQr.signatureChecksum(this@AppManagerActivity)
        val qr = InviteQr.qrBitmap(InviteQr.payload(checksum))
        if (qr != null) {
            val image = android.widget.ImageView(this).apply { setImageBitmap(qr) }
            listContainer.addView(image, LinearLayout.LayoutParams(dp(280), dp(280)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            })
        }
        listContainer.addView(TextView(this).apply {
            text = "Share the QR with the other phone — or open the public page and scan the QR there. Both phones need internet to download the app; nothing is hosted on this phone."
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, dp(4), 0, dp(12))
        })
        val linkBtn = editorialButton("Open public page") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(InviteQr.PUBLIC_PAGE_URL)))
            } catch (e: Exception) {
                statusBanner.text = "Could not open browser: ${e.message}"
            }
        }
        listContainer.addView(linkBtn)
        val copyBtn = editorialButton("Copy invite link") {
            val clip = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            clip?.setPrimaryClip(android.content.ClipData.newPlainText("invite link", InviteQr.PUBLIC_PAGE_URL))
            statusBanner.text = "Invite link copied — send it to the other phone."
        }
        listContainer.addView(copyBtn)

        // ---- custom blocklist export / import ----
        listContainer.addView(TextView(this).apply {
            text = "Custom blocklist"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed("#1A1D1B", "#F3EFE8"))
            setPadding(0, dp(20), 0, dp(8))
        })
        val summary = BlocklistTransfer.summary(this)
        listContainer.addView(TextView(this).apply {
            text = "${summary.apps} apps  \u2022  ${summary.watched} watches  \u2022  ${summary.websites} websites"
            textSize = 12.5f
            setTextColor(themed("#5F6763", "#BEB5A6"))
            setPadding(0, 0, 0, dp(10))
        })
        val parts = BlocklistTransfer.parts(this)
        if (parts.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "Nothing to export yet — block an app or website in \u201CMy blocks\u201D first."
                textSize = 13f
                setTextColor(themed("#6A716D", "#A4988B"))
            })
        } else {
            val multi = parts.size > 1
            listContainer.addView(TextView(this).apply {
                text = if (multi) "Export QR — ${parts.size} parts (large blocklist)" else "Export QR"
                textSize = 11f
                setTextColor(themed("#6A716D", "#A4988B"))
                setPadding(0, 0, 0, dp(6))
            })
            parts.forEach { part ->
                val bitmap = InviteQr.qrBitmap(part.text, 480)
                if (bitmap != null) {
                    listContainer.addView(android.widget.ImageView(this).apply { setImageBitmap(bitmap) },
                        LinearLayout.LayoutParams(dp(220), dp(220)).apply { gravity = Gravity.CENTER_HORIZONTAL })
                }
                listContainer.addView(TextView(this).apply {
                    text = if (multi) "Part ${part.index} of ${part.total}" else "Single QR"
                    textSize = 11f
                    setTextColor(themed("#6A716D", "#A4988B"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, dp(10))
                })
            }
        }

        val importBtn = editorialButton("Scan QR to import your blocklist") { startBlocklistScan() }
        listContainer.addView(importBtn)
        listContainer.addView(TextView(this).apply {
            text = "Importing adds entries only — anything already in your blocklist is kept. The camera will take over the whole screen while scanning."
            textSize = 12f
            setTextColor(themed("#6A716D", "#A4988B"))
            setPadding(0, dp(8), 0, 0)
        })
    }

    private fun startBlocklistScan() {
        transferSession = BlocklistTransfer.ImportSession()
        addScanOverlay("blocklist")
        val scanner = QrScanner(this@AppManagerActivity, scanSurfaceView!!) { text -> onQrScanned(text) }
        blocklistScan = scanner
        if (!scanner.isPermissionGranted()) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), QR_SCAN_REQUEST_CODE)
            return
        }
        scanner.start()
    }

    private fun addScanOverlay(mode: String) {
        if (scanOverlay != null) return
        scanOverlayMode = mode
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        val surfaceView = android.view.SurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0).apply { weight = 1f }
        }
        root.addView(surfaceView)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
            setPadding(dp(16), dp(12), dp(16), dp(14))
        }
        val statusLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(12)
        }
        scannerStatusView = TextView(this).apply {
            text = if (mode == "server")
                "Scan the server QR from the provisioning page to connect."
            else
                "Scan the QR codes from the other phone to import your blocklist."
            textSize = 13f
            setTextColor(android.graphics.Color.WHITE)
            layoutParams = statusLp
        }
        bar.addView(scannerStatusView)
        val stopBtn = editorialButton("Stop") {
            if (mode == "server") stopServerScan() else stopBlocklistScan()
        }.apply {
            setBackgroundColor(themed("#3A3F3C", "#4A4038"))
            setTextColor(android.graphics.Color.WHITE)
        }
        bar.addView(stopBtn)
        root.addView(bar)
        (window.decorView as android.view.ViewGroup).addView(root)
        scanOverlay = root
        scanSurfaceView = surfaceView
    }

    private fun hideScanOverlay() {
        blocklistScan?.stop()
        blocklistScan = null
        serverScan?.stop()
        serverScan = null
        scanOverlay?.let { (window.decorView as android.view.ViewGroup).removeView(it) }
        scanOverlay = null
        scanSurfaceView = null
        scannerStatusView = null
    }

    /** Scan a server-URL QR from the provisioning page and fill the Server field. */
    private fun startServerScan() {
        if (scanOverlay != null) {
            Toast.makeText(this, "Finish the current scan first", Toast.LENGTH_SHORT).show()
            return
        }
        addScanOverlay("server")
        serverScan = QrScanner(this@AppManagerActivity, scanSurfaceView!!) { text -> onServerScanned(text) }
        if (!(serverScan?.isPermissionGranted() ?: false)) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), QR_SCAN_REQUEST_CODE)
            return
        }
        serverScan?.start()
    }

    /** Parse a server-URL QR payload (http/https URL, host:port, or bare host). */
    private fun parseServerQrPayload(text: String): String {
        val raw = text.trim().trimEnd('/')
        if (raw.isEmpty() || raw.length > 200) throw IllegalArgumentException("empty payload")
        val withScheme = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
        val m = Regex("^(https?)://([^:/?#]+)(?::(\\d+))?/?$", RegexOption.IGNORE_CASE).matchEntire(withScheme)
            ?: throw IllegalArgumentException("not a server URL")
        val scheme = m.groupValues[1].lowercase()
        val host = m.groupValues[2]
        if (!Regex("^[0-9A-Za-z.\\-:]+$").matches(host)) throw IllegalArgumentException("bad host")
        val port = m.groupValues[3].ifEmpty { "4466" }.toIntOrNull() ?: throw IllegalArgumentException("bad port")
        if (port < 1 || port > 65535) throw IllegalArgumentException("bad port")
        return "$scheme://$host:$port"
    }

    private fun onServerScanned(text: String) {
        val clean = try {
            parseServerQrPayload(text)
        } catch (e: Exception) {
            scannerStatusView?.text = "That QR is not a de-goop server URL — try another."
            serverScan?.resetScanLatch()
            return
        }
        hideScanOverlay()
        serverInput.setText(clean)
        prefs().edit().putString(KEY_SERVER_URL, clean).apply()
        statusBanner.text = "Server set to $clean"
        fetchCatalog()
        Toast.makeText(this, "Server set to $clean", Toast.LENGTH_SHORT).show()
    }

    private fun stopServerScan() {
        hideScanOverlay()
        statusBanner.text = "Server QR scan cancelled"
    }

    private fun stopBlocklistScan() {
        hideScanOverlay()
        transferSession = null
        renderInviteUi()
    }

    private fun onQrScanned(text: String) {
        // keep the scanner alive for the next part
        blocklistScan?.resetScanLatch()
        val session = transferSession ?: return
        val json = try { org.json.JSONObject(text) } catch (_: Exception) {
            scannerStatusView?.text = "That QR is not a valid blocklist — try another."
            return
        }
        if (json.optString("t") != BlocklistTransfer.TYPE) {
            scannerStatusView?.text = "That QR is not a de-goop blocklist — try another."
            return
        }
        // single-part payload: the scanned text is the export JSON itself
        if (!json.has("d")) {
            hideScanOverlay()
            finishMerge(json)
            return
        }
        val outcome = session.addPart(json)
        when (outcome) {
            is BlocklistTransfer.ImportSession.Result.Progress -> {
                statusBanner.text = "Scanned part ${outcome.index} of ${outcome.total} — keep scanning."
                scannerStatusView?.text = "Part ${outcome.index} of ${outcome.total} scanned. Scan the next."
            }
            is BlocklistTransfer.ImportSession.Result.Complete -> {
                hideScanOverlay()
                finishMerge(json = org.json.JSONObject().apply {
                    put("t", BlocklistTransfer.TYPE)
                    put("v", BlocklistTransfer.VERSION)
                    put("a", outcome.apps)
                    put("w", outcome.watched)
                    put("s", outcome.websites)
                })
            }
            is BlocklistTransfer.ImportSession.Result.Failure -> {
                scannerStatusView?.text = "Could not parse the QR (${outcome.reason}) — try the next one."
            }
        }
    }

    private fun stopBlocklistScanOnly() {
        hideScanOverlay()
        transferSession = null
    }

    private fun finishMerge(json: org.json.JSONObject) {
        val apps = json.optJSONArray("a") as? org.json.JSONArray ?: org.json.JSONArray()
        val watched = json.optJSONArray("w") as? org.json.JSONArray ?: org.json.JSONArray()
        val websites = json.optJSONArray("s") as? org.json.JSONArray ?: org.json.JSONArray()
        val result = BlocklistTransfer.merge(this@AppManagerActivity, apps, watched, websites)
        transferSession = null
        statusBanner.text = "Imported ${result.appsAdded} apps, ${result.watchedAdded} watches, ${result.websitesAdded} websites."
        Toast.makeText(this, "Added ${result.appsAdded} apps, ${result.watchedAdded} watches, ${result.websitesAdded} websites", Toast.LENGTH_LONG).show()
        renderInviteUi()
    }

    private fun onVpnToggleClick() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        if (dpm?.isDeviceOwnerApp(packageName) != true) {
            Toast.makeText(this, "Device Owner required", Toast.LENGTH_SHORT).show()
            return
        }
        if (DnsVpnManager.isVpnOff(this)) {
            scope.launch {
                withContext(Dispatchers.IO) { DnsVpnManager.setVpnOff(this@AppManagerActivity, false) }
                statusBanner.text = "Built-in DNS VPN enabled."
                updateDnsUi(lockDnsBtn, softLockBtn)
            }
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Turn off built-in DNS VPN?")
            .setMessage(
                "The built-in VPN will stop and stay off, including after restarts. " +
                    "Filtering will use Private DNS only (${PrivateDnsManager.FILTERED_HOST}): " +
                    "ads, malware, porn and gambling blocked; WhatsApp and Signal allowed. " +
                    "Social/addictive sites stay blocked in Chrome and disallowed apps stay blocked."
            )
            .setPositiveButton("Turn VPN off") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { DnsVpnManager.setVpnOff(this@AppManagerActivity, true) }
                    statusBanner.text = "Built-in VPN off — filtered Private DNS active."
                    updateDnsUi(lockDnsBtn, softLockBtn)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The local DNS VPN replaces the remote Private DNS lock buttons. */
    private fun onExternalVpnClick() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        if (dpm?.isDeviceOwnerApp(packageName) != true) {
            Toast.makeText(this, "Device Owner required", Toast.LENGTH_SHORT).show()
            return
        }
        if (DnsVpnManager.isExternalVpnMode(this)) {
            DnsVpnManager.disableExternalVpnMode(this)
            statusBanner.text = "Switching back to de-goop local DNS VPN…"
            updateDnsUi(lockDnsBtn, softLockBtn)
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Allow another VPN?")
            .setMessage(
                "This switches Private DNS to strict blocking (${PrivateDnsManager.SOCIAL_HOST}) " +
                    "and pauses the de-goop local VPN so you can connect another VPN within 2 minutes.\n\n" +
                    "While active, WhatsApp and Signal are NOT excluded from filtering. " +
                    "When the other VPN disconnects, de-goop automatically switches back."
            )
            .setPositiveButton("Allow other VPN") { _, _ ->
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        DnsVpnManager.enableExternalVpnMode(this@AppManagerActivity)
                    }
                    statusBanner.text = if (ok) {
                        "Strict remote DNS active — connect your other VPN now (auto-reverts when it disconnects)."
                    } else {
                        "Could not enable strict remote DNS — kept de-goop local VPN active."
                    }
                    updateDnsUi(lockDnsBtn, softLockBtn)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateDnsUi(lockDnsBtn: Button, softLockBtn: Button) {
        lockDnsBtn.visibility = android.view.View.GONE
        softLockBtn.visibility = android.view.View.GONE
        if (!::vpnStatus.isInitialized) return
        val externalMode = DnsVpnManager.isExternalVpnMode(this)
        val vpnOff = DnsVpnManager.isVpnOff(this)
        if (::vpnToggleBtn.isInitialized) {
            vpnToggleBtn.text = if (vpnOff) {
                "Turn on DNS VPN"
            } else {
                "Turn off VPN (filtered DNS only)"
            }
            vpnToggleBtn.visibility = if (mode == "server") android.view.View.VISIBLE else android.view.View.GONE
        }
        if (::externalVpnBtn.isInitialized) {
            externalVpnBtn.visibility = if (mode == "server" && !vpnOff) android.view.View.VISIBLE else android.view.View.GONE
            externalVpnBtn.text = if (externalMode) {
                "Switch back to de-goop VPN"
            } else {
                "Allow another VPN (strict DNS)"
            }
        }
        if (::vpnRestartBtn.isInitialized) {
            vpnRestartBtn.visibility = if (mode != "server" || vpnOff || externalMode) android.view.View.GONE else android.view.View.VISIBLE
        }
        val diag = DnsVpnManager.diag(this)
            ?.split("|", limit = 2)?.getOrNull(1)?.takeIf { it.isNotBlank() }
        val base = when {
            vpnOff -> "DNS VPN: OFF — filtered Private DNS active (ads/malware/porn/gambling blocked, WhatsApp/Signal allowed)"
            externalMode -> {
                val vpnUp = DnsVpnManager.hasActiveVpnTransport(this)
                val graceSec = ((DnsVpnManager.externalVpnGraceUntil(this) - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                val detail = if (vpnUp) {
                    "external VPN connected"
                } else {
                    "waiting for external VPN (${graceSec}s left)"
                }
                "DNS VPN: paused ($detail) — strict remote DNS active (WhatsApp/Signal NOT excluded)"
            }
            else -> {
                val age = DnsVpnManager.heartbeatAgeMs(this)
                val rules = try {
                    if (DnsRust.available()) DnsRust.nativeBlocklistCount() else -1L
                } catch (_: Throwable) { -1L }
                val rulesLabel = if (rules >= 0) "$rules rules" else "native lib unavailable"
                when {
                    !DnsVpnManager.isRunning(this) -> "DNS VPN: not running (will reconnect)"
                    age == null -> "DNS VPN: running ($rulesLabel), no heartbeat yet"
                    age > 10 * 60_000L -> "DNS VPN: STALE (heartbeat ${age / 60_000} min ago, $rulesLabel) — restart to reconnect"
                    else -> "DNS VPN: running (heartbeat ${age / 1000}s ago, $rulesLabel) — local hosts filter, Signal/WhatsApp allowed, Android Auto and the patched Messenger excluded"
                }
            }
        }
        vpnStatus.text = if (diag != null) "$base\nLast: $diag" else base
        if (::diagLog.isInitialized) {
            diagLog.text = try {
                val f = java.io.File(filesDir, "dns-trace.log")
                if (f.isFile) f.readLines().takeLast(6).joinToString("\n") else ""
            } catch (_: Exception) { "" }
        }
    }

    private fun onUninstallClick() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        if (dpm?.isDeviceOwnerApp(packageName) != true) {
            Toast.makeText(this, "Device Owner required", Toast.LENGTH_SHORT).show()
            return
        }
        when (FactoryResetManager.phase(this)) {
            FactoryResetManager.PHASE_IDLE -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Start factory reset countdown?")
                .setMessage(
                    "Factory reset becomes available after " +
                        "${FactoryResetManager.timeoutMs(this) / 3_600_000L} h, then stays available " +
                        "for a 24 h window. If the window passes unused, it resets. " +
                        "You can raise the timeout (never lower) while the sequence is active."
                )
                .setPositiveButton("Start") { _, _ ->
                    FactoryResetManager.start(this)
                    updateUninstallUi()
                }
                .setNegativeButton("Cancel", null)
                .show()
            FactoryResetManager.PHASE_WINDOW -> showStickAroundDialog()
        }
    }

    private fun loadPleadDrawable(): Drawable? = try {
        val source = ImageDecoder.createSource(assets, "stop-it-get-some-help.gif")
        ImageDecoder.decodeDrawable(source).also {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it is AnimatedImageDrawable) it.start()
        }
    } catch (_: Exception) {
        try { assets.open("stop-it-get-some-help.gif").use { Drawable.createFromStream(it, null) } }
        catch (_: Exception) { null }
    }

    private fun showStickAroundDialog() {
        if (isFinishing || isDestroyed || pleadDialog?.isShowing == true) return
        val drawable = loadPleadDrawable()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        if (drawable != null) {
            val img = ImageView(this).apply {
                setImageDrawable(drawable)
                adjustViewBounds = true
                maxHeight = dp(220)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            container.addView(img, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val message = TextView(this).apply {
            text = "Stop it, get some help. Please stick around — your phone is fine."
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(4))
        }
        container.addView(message)
        val countdown = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        container.addView(countdown)

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Please stick around")
            .setView(container)
            .setPositiveButton("Factory reset anyway") { _, _ ->
                if (!FactoryResetManager.performFactoryReset(this@AppManagerActivity)) {
                    Toast.makeText(this@AppManagerActivity, "Factory reset could not be started", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("I'll stay") { _, _ ->
                FactoryResetManager.reset(this@AppManagerActivity)
                statusBanner.text = "Glad you're staying."
                updateUninstallUi()
            }
            .setCancelable(false)
            .create()
        pleadDialog = dialog
        dialog.setOnDismissListener {
            pleadJob?.cancel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable is AnimatedImageDrawable) {
                drawable.stop()
            }
        }
        dialog.show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
        pleadJob?.cancel()
        pleadJob = scope.launch {
            val totalSeconds = FactoryResetManager.PLEAD_MS / 1000L
            for (left in totalSeconds downTo 1L) {
                countdown.text = "Factory reset unlocks in $left s…"
                delay(1000L)
            }
            countdown.text = "If you really want to go, the button is yours."
            if (dialog.isShowing) {
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = true
            }
        }
    }

    /** Refresh factory reset button labels/visibility from persisted state. */
    private fun updateUninstallUi() {
        if (!::uninstallBtn.isInitialized) return
        val now = System.currentTimeMillis()
        val timeoutHours = FactoryResetManager.timeoutMs(this) / 3_600_000L
        val phase = FactoryResetManager.phase(this)
        when (phase) {
            FactoryResetManager.PHASE_COUNTDOWN -> {
                uninstallBtn.text = "Factory reset in ${formatRemaining(FactoryResetManager.phaseEnd(this) - now)}"
                uninstallBtn.isEnabled = false
                uninstallTimeoutBtn.visibility = android.view.View.VISIBLE
                uninstallTimeoutBtn.text = "Change timeout (+24 h) — now $timeoutHours h"
                uninstallStatus.text = "Countdown running. The timeout can be raised (never lowered) until the reset."
            }
            FactoryResetManager.PHASE_WINDOW -> {
                uninstallBtn.text = "Factory reset now — window ${formatRemaining(FactoryResetManager.phaseEnd(this) - now)}"
                uninstallBtn.isEnabled = true
                uninstallTimeoutBtn.visibility = android.view.View.VISIBLE
                uninstallTimeoutBtn.text = "Change timeout (+24 h) — now $timeoutHours h"
                uninstallStatus.text = "Factory reset window open."
                val windowEnd = FactoryResetManager.phaseEnd(this)
                if (pleadShownForWindowEnd != windowEnd && !isFinishing && !isDestroyed) {
                    showStickAroundDialog()
                    pleadShownForWindowEnd = windowEnd
                }
            }
            else -> {
                uninstallBtn.text = "Factory reset phone"
                uninstallBtn.isEnabled = true
                uninstallTimeoutBtn.visibility = android.view.View.GONE
                uninstallStatus.text = "Factory reset starts with a $timeoutHours h countdown, then a 24 h window."
            }
        }
        if (mode != "server") {
            uninstallBtn.visibility = android.view.View.GONE
            uninstallTimeoutBtn.visibility = android.view.View.GONE
            uninstallStatus.visibility = android.view.View.GONE
        }
    }

    private fun formatRemaining(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d:%02d".format(totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)
    }

    companion object {
        private const val PREFS_NAME = "mdm_apps"
        private const val KEY_SERVER_URL = "server_url"
        // Title hold duration that reveals/hides the debug/label texts.
        const val DETAILS_HOLD_MS = 3000L
        const val EXTRA_PROMPT_BLOCK_PACKAGE = "prompt_block_package"
        const val EXTRA_PROMPT_BLOCK_LABEL = "prompt_block_label"
    }
}
