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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Manages local APK installs and self-updates via Device Owner PackageInstaller. */
class AppManagerActivity : AppCompatActivity() {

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
    private lateinit var lockDnsBtn: Button
    private lateinit var softLockBtn: Button
    private lateinit var vpnStatus: TextView
    private lateinit var vpnRestartBtn: Button
    private lateinit var vpnToggleBtn: Button
    private lateinit var externalVpnBtn: Button
    private lateinit var diagLog: TextView
    private lateinit var inviteTabBtn: Button
    private lateinit var uninstallBtn: Button
    private lateinit var uninstallTimeoutBtn: Button
    private lateinit var uninstallStatus: TextView
    private var uninstallTick: Job? = null
    private var pleadDialog: androidx.appcompat.app.AlertDialog? = null
    private var pleadJob: Job? = null
    private var pleadShownForWindowEnd: Long = 0L
    private var inviteServer: InviteServer? = null
    private lateinit var serverRow: LinearLayout
    private lateinit var fdroidRow: LinearLayout

    // SupervisorJob: a failing background coroutine (catalog fetch, tick)
    // must never cancel the scope or crash the whole process.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null
    private var busyPackage: String? = null
    private var busyLabel: String = ""
    private var cachedApps: List<ManagedApp> = emptyList()
    private var mode: String = "server"
    // Hidden-by-default debug/label texts in the header. Hold the title for
    // 3+ seconds to reveal them; hold again to hide.
    private var detailsExpanded = false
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
    }

    override fun onResume() {
        super.onResume()
        if (::lockDnsBtn.isInitialized) updateDnsUi(lockDnsBtn, softLockBtn)
        updateUninstallUi()
        if (cachedApps.isNotEmpty()) {
            renderApps()
        }
    }

    override fun onDestroy() {
        activeJob?.cancel()
        uninstallTick?.cancel()
        pleadJob?.cancel()
        inviteServer?.stop()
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

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun savedServerUrl(): String {
        return prefs().getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(themed("#EFF6F4", "#0F172A"))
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
            setBackgroundColor(themed("#FFFFFF", "#1E293B"))
        }

        titleView = TextView(this).apply {
            text = "de-goop"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(themed("#16232E", "#F1F5F9"))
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
            setTextColor(Color.parseColor(if (isDo) "#047857" else "#B91C1C"))
            setPadding(0, dp(4), 0, dp(10))
            // Debug/label text: hidden until the title is held 3+ seconds.
            visibility = android.view.View.GONE
        }

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        serverTabBtn = Button(this).apply {
            text = "Server"
            textSize = 12f
            setSingleLine(true)
            setOnClickListener { switchMode("server") }
        }
        fdroidTabBtn = Button(this).apply {
            text = "F-Droid"
            textSize = 12f
            setSingleLine(true)
            setOnClickListener { switchMode("fdroid") }
        }
        tabRow.addView(serverTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        inviteTabBtn = Button(this).apply {
            text = "Invite"
            textSize = 12f
            setSingleLine(true)
            setOnClickListener { switchMode("invite") }
        }
        tabRow.addView(fdroidTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tabRow.addView(inviteTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }

        serverInput = EditText(this).apply {
            setText(savedServerUrl())
            hint = "http://192.168.86.100:4466"
            isSingleLine = true
            textSize = 14f
            setTextColor(themed("#16232E", "#F1F5F9"))
            setHintTextColor(themed("#64748B", "#94A3B8"))
            setBackgroundColor(themed("#EFF6F4", "#0F172A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val refreshBtn = Button(this).apply {
            text = "Refresh"
            setOnClickListener {
                val clean = normalizeBaseUrl(serverInput.text.toString())
                serverInput.setText(clean)
                prefs().edit().putString(KEY_SERVER_URL, clean).apply()
                fetchCatalog()
            }
        }

        serverRow.addView(serverInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        serverRow.addView(refreshBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
            setTextColor(themed("#16232E", "#F1F5F9"))
            setHintTextColor(themed("#64748B", "#94A3B8"))
            setBackgroundColor(themed("#EFF6F4", "#0F172A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val searchBtn = Button(this).apply {
            text = "Search"
            setOnClickListener { searchFdroid(searchInput.text.toString()) }
        }
        fdroidRow.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        fdroidRow.addView(searchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        statusBanner = TextView(this).apply {
            text = "Loading app catalog..."
            textSize = 13f
            setTextColor(themed("#475569", "#CBD5E1"))
            setPadding(0, dp(8), 0, 0)
            visibility = android.view.View.GONE
        }

        header.addView(titleView)
        header.addView(modeBadge)
        header.addView(tabRow)
        lockDnsBtn = Button(this).apply {
            text = "Lock DNS (permanent)"
            setOnClickListener {
                val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                if (dpm?.isDeviceOwnerApp(packageName) != true) {
                    Toast.makeText(this@AppManagerActivity, "Device Owner required", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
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
        softLockBtn = Button(this).apply {
            setOnClickListener {
                val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                if (dpm?.isDeviceOwnerApp(packageName) != true) {
                    Toast.makeText(this@AppManagerActivity, "Device Owner required", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (!PrivateDnsManager.isSoftLocked(this@AppManagerActivity)) {
                    PrivateDnsManager.enableSoftLock(this@AppManagerActivity)
                    statusBanner.text = "Soft lock enabled: social blocking active. Unlock DNS for 5 minutes when ready."
                    updateDnsUi(lockDnsBtn, softLockBtn)
                    return@setOnClickListener
                }
                val started = PrivateDnsManager.startSoftWindow(this@AppManagerActivity)
                if (started < 0) {
                    Toast.makeText(this@AppManagerActivity, "Cooling down — try again later", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                statusBanner.text = "DNS unlocked for $started minutes…"
                scope.launch {
                    delay(started * 60_000L)
                    PrivateDnsManager.enforceDefaultDns(this@AppManagerActivity)
                    updateDnsUi(lockDnsBtn, softLockBtn)
                }
                updateDnsUi(lockDnsBtn, softLockBtn)
            }
        }
        header.addView(lockDnsBtn)
        header.addView(softLockBtn)
        vpnStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(themed("#475569", "#CBD5E1"))
            setPadding(0, dp(4), 0, 0)
            visibility = android.view.View.GONE
        }
        header.addView(vpnStatus)
        vpnRestartBtn = Button(this).apply {
            text = "Restart DNS VPN"
            setOnClickListener {
                DnsVpnManager.restart(this@AppManagerActivity)
                statusBanner.text = "DNS VPN restart requested."
                updateDnsUi(lockDnsBtn, softLockBtn)
            }
        }
        header.addView(vpnRestartBtn)
        vpnToggleBtn = Button(this).apply {
            setOnClickListener { onVpnToggleClick() }
        }
        header.addView(vpnToggleBtn)
        externalVpnBtn = Button(this).apply {
            setOnClickListener { onExternalVpnClick() }
        }
        header.addView(externalVpnBtn)
        diagLog = TextView(this).apply {
            textSize = 11f
            setTextColor(themed("#64748B", "#94A3B8"))
            setPadding(0, dp(4), 0, 0)
            visibility = android.view.View.GONE
        }
        header.addView(diagLog)
        updateDnsUi(lockDnsBtn, softLockBtn)
        uninstallBtn = Button(this).apply {
            setOnClickListener { onUninstallClick() }
        }
        uninstallTimeoutBtn = Button(this).apply {
            text = "Change timeout (+24 h)"
            setOnClickListener {
                val raised = FactoryResetManager.extendTimeout(this@AppManagerActivity)
                Toast.makeText(
                    this@AppManagerActivity,
                    "Timeout raised to ${raised / 3_600_000L} h (can only be raised)",
                    Toast.LENGTH_SHORT
                ).show()
                updateUninstallUi()
            }
        }
        uninstallStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(themed("#475569", "#CBD5E1"))
            setPadding(0, dp(4), 0, 0)
            visibility = android.view.View.GONE
        }
        header.addView(uninstallBtn)
        header.addView(uninstallTimeoutBtn)
        header.addView(uninstallStatus)
        updateUninstallUi()
        header.addView(serverRow)
        header.addView(fdroidRow)
        header.addView(statusBanner)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        val scroll = ScrollView(this).apply {
            addView(listContainer, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
        modeBadge.visibility = v
        vpnStatus.visibility = v
        diagLog.visibility = v
        uninstallStatus.visibility = v
        statusBanner.visibility = v
    }

    private fun switchMode(newMode: String) {
        mode = newMode
        updateTabUi()
        cachedApps = emptyList()
        when (mode) {
            "server" -> fetchCatalog()
            "invite" -> {
                statusBanner.text = "Invite friend: host the provisioning page from this phone."
                renderInviteUi()
            }
            else -> {
                statusBanner.text = "Search F-Droid. Results are auto-filtered for social/media/distraction risk."
                renderApps()
            }
        }
    }

    private fun updateTabUi() {
        serverRow.visibility = if (mode == "server") android.view.View.VISIBLE else android.view.View.GONE
        fdroidRow.visibility = if (mode == "fdroid") android.view.View.VISIBLE else android.view.View.GONE
        serverTabBtn.alpha = if (mode == "server") 1f else 0.6f
        fdroidTabBtn.alpha = if (mode == "fdroid") 1f else 0.6f
        inviteTabBtn.alpha = if (mode == "invite") 1f else 0.6f
    }

    private fun fetchCatalog() {
        val baseUrl = normalizeBaseUrl(serverInput.text.toString())
        statusBanner.text = "Fetching $baseUrl/api/apps..."

        activeJob?.cancel()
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
                cachedApps = apps
                statusBanner.text = "${apps.size} app(s) available from $baseUrl"
                renderApps()
            } catch (e: Exception) {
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
        if (cachedApps.isEmpty()) {
            val msg = if (mode == "server")
                "No apps loaded yet. Verify your PC IP/port (4466) and tap Refresh."
            else
                "Search F-Droid above. Results auto-hide likely social/media apps."
            val empty = TextView(this).apply {
                text = msg
                setTextColor(themed("#64748B", "#94A3B8"))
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
                setBackgroundColor(themed("#FFFFFF", "#1E293B"))
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }

            val nameView = TextView(this).apply {
                text = app.name
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(themed("#16232E", "#F1F5F9"))
            }

            val pkgView = TextView(this).apply {
                text = app.packageName
                textSize = 12f
                setTextColor(themed("#0F766E", "#5EEAD4"))
                setPadding(0, dp(2), 0, dp(4))
            }

            val descView = TextView(this).apply {
                text = app.description
                textSize = 13f
                setTextColor(themed("#475569", "#CBD5E1"))
            }

            val verText = when {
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
                    Color.parseColor(
                        if (installedCode != null && app.versionCode > installedCode) "#B45309" else "#64748B"
                    )
                )
                setPadding(0, dp(6), 0, dp(10))
            }

            if (app.blockedReason != null) {
                val blocked = TextView(this).apply {
                    text = "Blocked by content policy: ${app.blockedReason}"
                    textSize = 12.5f
                    setTextColor(themed("#B91C1C", "#FCA5A5"))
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

            val installBtn = Button(this).apply {
                text = when {
                    isThisBusy -> busyLabel.ifBlank { "Working..." }
                    installedCode == null -> "Install"
                    app.versionCode > installedCode -> "Update"
                    else -> "Reinstall"
                }
                isEnabled = busyPackage == null
                setOnClickListener { startInstall(app) }
            }
            btnRow.addView(installBtn)

            if (installedCode != null) {
                val launchIntent = packageManager.getLaunchIntentForPackage(app.packageName)
                if (launchIntent != null && app.packageName != packageName) {
                    val openBtn = Button(this).apply {
                        text = "Open"
                        setOnClickListener {
                            try { startActivity(launchIntent) } catch (_: Exception) {
                                Toast.makeText(this@AppManagerActivity, "Could not launch ${app.name}", Toast.LENGTH_SHORT).show()
                            }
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
        busyPackage = app.packageName
        busyLabel = "Starting..."
        statusBanner.text = "Installing ${app.name}..."
        renderApps()

        scope.launch {
            try {
                val resolved = if (mode == "fdroid") {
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
                    onProgress = { label ->
                        busyLabel = label
                        statusBanner.text = "${app.name}: $label"
                        renderApps()
                    }
                )
                // commit() returned: the system installer now owns the session. For self-updates
                // the process is killed mid-install, so this banner is the last thing shown —
                // success/failure arrives via InstallResultReceiver toast (and app restart).
                busyPackage = null
                busyLabel = ""
                statusBanner.text =
                    "${app.name}: committed to system installer — wait ~30s, a toast will confirm"
                renderApps()
            } catch (e: Exception) {
                busyPackage = null
                busyLabel = ""
                statusBanner.text = "Failed ${app.name}: ${e.message}"
                Toast.makeText(this@AppManagerActivity, statusBanner.text, Toast.LENGTH_LONG).show()
                renderApps()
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
                val total = apps.size
                cachedApps = apps
                statusBanner.text = "${apps.size} allowed result(s) shown (social/media results filtered out)."
                renderApps()
            } catch (e: Exception) {
                statusBanner.text = "F-Droid search failed: ${e.message}"
                renderApps()
            }
        }
    }

    private fun resolveFdroidDownload(app: ManagedApp): ManagedApp {
        val conn = URL("https://f-droid.org/api/v1/packages/${app.packageName}").openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "DumbphoneMDM/1.0")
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
        if (versionCode <= 0L) throw IllegalStateException("No installable version found")

        // Best-effort metadata moderation from fdroiddata YAML (categories/antifeatures).
        val metaReason = fetchFdroidMetadataReason(app.packageName, app.name, app.description)
        val finalReason = app.blockedReason ?: metaReason ?: moderationReason(app.name, app.packageName, app.description)
        if (finalReason != null) {
            return app.copy(versionCode = versionCode, versionName = versionName, blockedReason = finalReason)
        }

        val downloadUrl = "https://f-droid.org/repo/${app.packageName}_$versionCode.apk"
        return app.copy(versionCode = versionCode, versionName = versionName, downloadUrl = downloadUrl, blockedReason = null)
    }

    private fun fetchFdroidMetadataReason(packageName: String, name: String, summary: String): String? {
        return try {
            val conn = URL("https://gitlab.com/fdroid/fdroiddata/-/raw/master/metadata/$packageName.yml").openConnection() as HttpURLConnection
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

    private fun moderationReason(name: String, packageName: String, summary: String, extraMetadata: String = ""): String? {
        val hay = "$name $packageName $summary $extraMetadata".lowercase()

        val hardPackages = listOf(
            "youtube", "instagram", "facebook", "tiktok", "snapchat", "reddit", "twitter", "x.android",
            "pinterest", "tumblr", "twitch", "bereal", "linkedin", "threads", "bluesky", "mastodon",
            "discord", "telegram", "whatsapp", "netflix", "spotify", "primevideo", "hulu"
        )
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

    private fun renderInviteUi() {
        listContainer.removeAllViews()
        val server = inviteServer
        if (server == null) {
            val startBtn = Button(this).apply {
                text = "Start hosting (invite friend)"
                setOnClickListener {
                    try {
                        inviteServer = InviteServer(this@AppManagerActivity, 8787)
                        inviteServer?.start()
                        statusBanner.text = "Hosting ${inviteServer?.url} — keep this phone awake and on Wi-Fi."
                    } catch (e: Exception) {
                        statusBanner.text = "Could not start server: ${e.message}"
                    }
                    renderInviteUi()
                }
            }
            listContainer.addView(startBtn)
            return
        }
        val qr = server.qrBitmap()
        if (qr != null) {
            val image = android.widget.ImageView(this).apply { setImageBitmap(qr) }
            listContainer.addView(image, LinearLayout.LayoutParams(dp(280), dp(280)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            })
        }
        listContainer.addView(TextView(this).apply {
            text = "Scan this QR with the other phone, or open ${server.url} on it.\nBoth phones must be on the same Wi-Fi; keep this phone awake."
            setTextColor(themed("#475569", "#CBD5E1"))
            setPadding(0, dp(4), 0, dp(12))
        })
        val stopBtn = Button(this).apply {
            text = "Stop hosting"
            setOnClickListener {
                server.stop()
                inviteServer = null
                renderInviteUi()
            }
        }
        listContainer.addView(stopBtn)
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
        }
        if (::externalVpnBtn.isInitialized) {
            externalVpnBtn.visibility = if (vpnOff) android.view.View.GONE else android.view.View.VISIBLE
            externalVpnBtn.text = if (externalMode) {
                "Switch back to de-goop VPN"
            } else {
                "Allow another VPN (strict DNS)"
            }
        }
        if (::vpnRestartBtn.isInitialized) {
            vpnRestartBtn.visibility = if (vpnOff || externalMode) android.view.View.GONE else android.view.View.VISIBLE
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
                    else -> "DNS VPN: running (heartbeat ${age / 1000}s ago, $rulesLabel) — local hosts filter, Signal/WhatsApp allowed, Android Auto excluded"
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
    }

    private fun formatRemaining(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d:%02d".format(totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)
    }

    companion object {
        private const val PREFS_NAME = "mdm_apps"
        private const val KEY_SERVER_URL = "server_url"
        private const val DEFAULT_SERVER_URL = "http://192.168.86.100:4466"
        // Title hold duration that reveals/hides the debug/label texts.
        const val DETAILS_HOLD_MS = 3000L
    }
}
