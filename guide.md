# Android Dumbphone MDM & Auto-Updating WebView Browser — Ubuntu Server Setup Guide

A complete guide to provisioning a permanent, distraction-free Android device using an Ubuntu workstation for building, signing, and QR-based provisioning.

---

## 1. Architecture & Design Guarantees

This deployment architecture turns a commercial Android device into an intentional, minimalist communications tool while retaining modern communication tools, navigation, and vehicle integration.

### Ephemeral Infrastructure Model
The Ubuntu build machine acts solely as a build-and-provisioning gateway. It checks out source dependencies, builds the monolithic DPC (Device Policy Controller) and filtered browser APK, signs the package, generates the QR enrollment payload, and exposes a temporary local HTTP endpoint for device provisioning. Once the Android target finishes QR enrollment, the Ubuntu server shuts down; the device maintains all enforcement policies offline and indefinitely.

### Zero-Glimpse Provisioning
Lockdown mechanisms trigger synchronously during `DeviceAdminReceiver.onProfileProvisioningComplete()`. Default web browsers, social media applications, and targeted social/video platforms are disabled before the initial Android desktop launcher executes. The setup avoids unlock codes, bypass timers, or persistent debugging bridges.

### Default-Allow + Targeted Denylist Enforcement
Rather than restricting the handset to a brittle pre-compiled allowlist, the device uses a default-allow policy coupled with active targeted enforcement:

* **Default Permissive Foundation:** All conventional applications—including WhatsApp, Beeper, regional banking tools, enterprise authenticators, mapping/navigation utilities, and new Google Play Store downloads—are permitted to install and execute freely by default without needing to be pre-registered.
* **Targeted Social & Video Denylist:** Enforcement targets a dedicated denylist of algorithmic and feed-based platforms (YouTube, TikTok, Instagram, Facebook, X/Twitter, Reddit, Snapchat, Threads, Bluesky, Pinterest, Tumblr, Twitch, BeReal, LinkedIn, and their Lite counterparts) alongside third-party browsers (Chrome, Samsung Internet, Firefox, Edge, Brave, Opera, Vivaldi, DuckDuckGo, Kiwi, Tor, Via, and OEM alternatives).
* **Dynamic Browser Interception on Install:** Because Google Play Store installation remains unlocked for daily utilities, `PackageChangeReceiver` listens to `ACTION_PACKAGE_ADDED` events and immediately suspends and hides any newly installed package that either matches the denylist or registers an HTTP/HTTPS web browser intent filter, dynamically neutralizing any third-party browser installed from the store.

### Host Interception & Network Integrity
* **System WebView Integration:** The embedded browser engine uses the Android System WebView, maintained via official system channel updates. Outbound requests are intercepted through `shouldInterceptRequest()` and matched against Steven Black’s consolidated `gambling-porn-social` dataset (~163,681 domain rules), refreshed in the background every 24 hours using AndroidX `WorkManager`.
* **Zero-Tunnel Transport:** Device policies lock encrypted DNS lookups (`DISALLOW_CONFIG_PRIVATE_DNS`) to secure endpoints (such as NextDNS or Control D over TLS). This enforces domain blocking across third-party chat web views without local VPN abstractions (`VpnService`), ensuring full compatibility with wired and wireless Android Auto interfaces.

---

## 2. Upstream Repositories, Blocklists & Toolchain

The build pipeline relies on specific upstream repositories, platform packages, and remote rule definitions.

| Artifact / Tool | Target Version / Link | Purpose |
| :--- | :--- | :--- |
| **Ubuntu Packages** | `openjdk-17-jdk`, `git`, `curl`, `unzip`, `python3`, `qrencode`, `xxd` | Ubuntu build environment and packaging dependencies |
| **Android SDK Tools** | Command-Line Tools `11076708_latest` (API 34, Build-Tools 34.0.0) | Headless compilation, DEX transformation, and APK signing |
| **AndroidPhoneManager** | [TTeuber/AndroidPhoneManager](https://github.com/TTeuber/AndroidPhoneManager) | Reference implementation for policy suspension and state monitoring |
| **Android Lockdown DPC** | [ShalomMaman/android-lockdown-dpc](https://github.com/ShalomMaman/android-lockdown-dpc) | Reference implementation for QR payload parsing and profile setup |
| **Unadly Android** | [salahu01/unadly-android](https://github.com/salahu01/unadly-android) | Reference logic for WebView request interception (`shouldInterceptRequest`) |
| **Steven Black Blocklist** | `gambling-porn-social/hosts` | Baseline and runtime domain denylist for in-app web navigation |

---

## 3. Step 1: Ubuntu Server Toolchain & Source Setup

Run the following commands on an Ubuntu 22.04 or 24.04 LTS installation to configure the Android build environment, pull source repositories, and download baseline assets:

```bash
# Update repositories and install base system utilities
sudo apt-get update && sudo apt-get install -y \
    openjdk-17-jdk \
    git \
    curl \
    unzip \
    python3 \
    qrencode \
    xxd

# Configure dedicated Android SDK directory
sudo mkdir -p /opt/android-sdk/cmdline-tools
cd /tmp
curl -O https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
sudo unzip -q commandlinetools-linux-11076708_latest.zip -d /opt/android-sdk/cmdline-tools
sudo mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest
rm -f commandlinetools-linux-11076708_latest.zip

# Set environment paths
cat << 'EOF' >> ~/.bashrc
export ANDROID_HOME=/opt/android-sdk
export PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0
EOF
export ANDROID_HOME=/opt/android-sdk
export PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0

# Accept SDK licenses and install required toolchains
yes | sdkmanager --licenses > /dev/null
sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"

# Set up local workspace and clone reference implementations
mkdir -p ~/dumbphone-mdm && cd ~/dumbphone-mdm
git clone https://github.com/TTeuber/AndroidPhoneManager.git
git clone https://github.com/ShalomMaman/android-lockdown-dpc.git
git clone https://github.com/salahu01/unadly-android.git

# Download Steven Black consolidated domain blocklist
curl -sL https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/gambling-porn-social/hosts \
    -o ~/dumbphone-mdm/hosts-baseline.txt

# Validate blocklist integrity
TOTAL_LINES=$(wc -l < ~/dumbphone-mdm/hosts-baseline.txt)
ZERO_ENTRIES=$(grep -c "^0\.0\.0\.0 " ~/dumbphone-mdm/hosts-baseline.txt)
echo "Blocklist validated: $TOTAL_LINES lines total, $ZERO_ENTRIES mapped domain records."
```

---

## 4. Step 2: Monolithic DPC Implementation Details

The consolidated target package (`com.local.dumbphonedpc`) combines device management, app monitoring, shared denylist logic, and filtered web navigation into a single application.

### Module A: Device Administration & Targeted Denylist (`AppBlocklist.kt` & `DumbphoneDeviceAdminReceiver.kt`)

Defines the centralized denylist with automated browser detection (`AppBlocklist.kt`) and configures device administration policies (`DumbphoneDeviceAdminReceiver.kt`), leaving standard app installation enabled while immediately hiding and suspending prohibited apps.

```kotlin
package com.local.dumbphonedpc

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.UserManager

object AppBlocklist {
    val DENYLIST_PACKAGES = setOf(
        // Feed-based social media and short-form video platforms
        "com.google.android.youtube", "com.google.android.apps.youtube.mango",
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
        "com.instagram.android", "com.instagram.lite",
        "com.instagram.barcelona", // Threads
        "com.facebook.katana", "com.facebook.lite",
        "com.twitter.android", "com.twitter.android.lite",
        "com.reddit.frontpage", "com.snapchat.android",
        "xyz.blueskyweb.app", "org.joinmastodon.android",
        "com.pinterest", "com.tumblr", "tv.twitch.android.app",
        "com.bereal.ft", "com.linkedin.android", "com.linkedin.android.lite",
        // Third-party web browsers
        "com.android.chrome", "com.sec.android.app.sbrowser", "com.sec.android.app.sbrowser.lite",
        "org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.focus",
        "com.microsoft.emmx", "com.brave.browser", "com.opera.browser", "com.opera.mini.native",
        "com.opera.touch", "com.opera.gx", "com.vivaldi.browser", "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser", "org.torproject.torbrowser", "mark.via.gp", "org.ecosia.android",
        "com.mi.globalbrowser"
    )

    fun isBlocked(context: Context, packageName: String): Boolean {
        if (packageName == context.packageName || packageName == "com.local.dumbphonedpc") return false
        if (DENYLIST_PACKAGES.contains(packageName)) return true

        // Detect any third-party web browser responding to HTTP/HTTPS intent queries
        val pm = context.packageManager
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
        val handlers = pm.queryIntentActivities(browserIntent, PackageManager.MATCH_ALL)
        return handlers.any { it.activityInfo?.packageName == packageName }
    }
}

class DumbphoneDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = getComponentName(context)

        dpm.setProfileName(admin, "Offline MDM Enforcer")

        // Enforce user policy restrictions (DISALLOW_INSTALL_APPS omitted to allow Play Store downloads)
        val restrictions = arrayOf(
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_CONFIG_PRIVATE_DNS
        )
        for (res in restrictions) {
            dpm.addUserRestriction(admin, res)
        }

        // Configure Private DNS over TLS endpoint
        try {
            dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, "dns.nextdns.io")
        } catch (_: SecurityException) {}

        // Query installed applications and suspend/hide targeted social apps and browsers
        val installedApps = context.packageManager.getInstalledApplications(0)
        val toBlock = installedApps.map { it.packageName }.filter { AppBlocklist.isBlocked(context, it) }.toTypedArray()
        if (toBlock.isNotEmpty()) {
            dpm.setPackagesSuspended(admin, toBlock, true)
            for (pkg in toBlock) {
                dpm.setApplicationHidden(admin, pkg, true)
            }
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {}

    companion object {
        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, DumbphoneDeviceAdminReceiver::class.java)
        }
    }
}
```

### Module B: Lifecycle and Installation Monitor (`PackageChangeReceiver.kt`)

Monitors device boot cycles and package installation events, immediately suspending and hiding newly installed applications that match the denylist or register browser intents, while leaving utility and messaging apps unaffected.

```kotlin
package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(context)

        if (!dpm.isDeviceOwnerApp(context.packageName)) return

        when (intent.action) {
            Intent.ACTION_PACKAGE_ADDED -> {
                val addedPackage = intent.data?.schemeSpecificPart
                if (addedPackage != null && AppBlocklist.isBlocked(context, addedPackage)) {
                    dpm.setPackagesSuspended(admin, arrayOf(addedPackage), true)
                    dpm.setApplicationHidden(admin, addedPackage, true)
                }
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                val installed = context.packageManager.getInstalledApplications(0)
                val toSuspend = installed
                    .map { it.packageName }
                    .filter { AppBlocklist.isBlocked(context, it) }
                    .toTypedArray()
                
                if (toSuspend.isNotEmpty()) {
                    dpm.setPackagesSuspended(admin, toSuspend, true)
                    for (pkg in toSuspend) {
                        dpm.setApplicationHidden(admin, pkg, true)
                    }
                }
            }
        }
    }
}
```

### Module C: WebView Engine & Background Synchronizer

Provides a system-level web view with hardcoded network-level blocking, combined with a daily task to pull blocklist updates from upstream repositories.

#### Domain Interception View (`FilteredWebViewActivity.kt`)

```kotlin
package com.local.dumbphonedpc

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Collections
import java.util.HashSet

class FilteredWebViewActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val blockedHosts: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        loadBlocklist()

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.safeBrowsingEnabled = true

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val host = request?.url?.host?.lowercase() ?: return super.shouldInterceptRequest(view, request)
                if (blockedHosts.contains(host)) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream("Blocked".toByteArray()))
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        intent?.data?.let { uri ->
            webView.loadUrl(uri.toString())
        } ?: webView.loadUrl("https://en.wikipedia.org")
    }

    private fun loadBlocklist() {
        CoroutineScope(Dispatchers.IO).launch {
            val localHosts = File(filesDir, "hosts.txt")
            val stream = if (localHosts.exists()) localHosts.inputStream() else assets.open("hosts.txt")
            val parsedHosts = HashSet<String>()
            
            stream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("0.0.0.0 ")) {
                        val parts = line.split(" ")
                        if (parts.size >= 2) parsedHosts.add(parts[1].trim().lowercase())
                    }
                }
            }
            withContext(Dispatchers.Main) {
                blockedHosts.clear()
                blockedHosts.addAll(parsedHosts)
            }
        }
    }
}
```

#### Rule Reconciliation Worker (`HostsSyncWorker.kt`)

```kotlin
package com.local.dumbphonedpc

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class HostsSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val targetUrl = "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/gambling-porn-social/hosts"
        val tempFile = File(applicationContext.filesDir, "hosts.tmp")
        val destinationFile = File(applicationContext.filesDir, "hosts.txt")

        try {
            val connection = URL(targetUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = "GET"

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext Result.retry()
            }

            connection.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            // Verify payload integrity before swapping files
            val validSync = tempFile.bufferedReader().useLines { lines ->
                lines.any { it.startsWith("0.0.0.0 ") }
            }

            if (validSync && tempFile.length() > 1024 * 1024) {
                if (destinationFile.exists()) destinationFile.delete()
                tempFile.renameTo(destinationFile)
                Result.success()
            } else {
                tempFile.delete()
                Result.failure()
            }
        } catch (e: Exception) {
            if (tempFile.exists()) tempFile.delete()
            Result.retry()
        }
    }
}
```

---

## 5. Step 3: Compiling, Signing & Generating the Provisioning QR Code

Run these build steps inside the `~/dumbphone-mdm` directory on the Ubuntu machine:

```bash
cd ~/dumbphone-mdm/android-lockdown-dpc

# Embed the baseline blocklist directly into the build assets
mkdir -p app/src/main/assets/
cp ~/dumbphone-mdm/hosts-baseline.txt app/src/main/assets/hosts.txt

# Generate a release keystore for application signing
keytool -genkeypair -v \
    -keystore ~/dumbphone-mdm/dumbphone-release.jks \
    -alias dumbphone-key \
    -keyalg RSA \
    -keysize 4096 \
    -validity 10000 \
    -storepass "SecureMdmStorePass987!" \
    -keypass "SecureMdmStorePass987!" \
    -dname "CN=Local MDM, OU=DPC Engineering, O=Offline Systems, L=Local, ST=State, C=US"

# Compile and package the release APK
./gradlew clean assembleRelease

# Align and sign the compiled package using apksigner
zipalign -v -p 4 app/build/outputs/apk/release/app-release-unsigned.apk ~/dumbphone-mdm/dumbphone-dpc.apk
apksigner sign \
    --ks ~/dumbphone-mdm/dumbphone-release.jks \
    --ks-key-alias dumbphone-key \
    --ks-pass pass:"SecureMdmStorePass987!" \
    --key-pass pass:"SecureMdmStorePass987!" \
    --out ~/dumbphone-mdm/dumbphone-dpc.apk \
    ~/dumbphone-mdm/dumbphone-dpc.apk

# Extract the SHA-256 signing certificate fingerprint required for QR provisioning
CERT_SHA256_HEX=$(apksigner verify --print-certs ~/dumbphone-mdm/dumbphone-dpc.apk | grep "Signer #1 certificate SHA-256 digest:" | awk '{print $6}')
CERT_SHA256_BASE64=$(echo "$CERT_SHA256_HEX" | xxd -r -p | base64 | tr '+/' '-_' | tr -d '=')

# Identify local network IP address
LOCAL_SERVER_IP=$(ip -4 addr show scope global | grep -oP '(?<=inet\s)\d+(\.\d+){3}' | head -n1)

# Generate the MDM enrollment JSON configuration
cat << EOF > ~/dumbphone-mdm/provisioning.json
{
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": "com.local.dumbphonedpc/com.local.dumbphonedpc.DumbphoneDeviceAdminReceiver",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": "http://${LOCAL_SERVER_IP}:8080/dumbphone-dpc.apk",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": "${CERT_SHA256_BASE64}",
  "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true,
  "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": true
}
EOF

# Render enrollment QR configurations for the terminal and image output
qrencode -t ANSIUTF8 < ~/dumbphone-mdm/provisioning.json
qrencode -o ~/dumbphone-mdm/provisioning-qr.png < ~/dumbphone-mdm/provisioning.json

# Serve the APK file over a local HTTP port
cd ~/dumbphone-mdm
echo "Hosting enrollment assets on ${LOCAL_SERVER_IP}:8080. Terminate with Ctrl+C after device setup."
python3 -m http.server 8080 --bind 0.0.0.0
```

---

## 6. Step 4: Device Enrollment & Post-Setup Verification

### Pre-Enrollment Preparation
1. You no longer need to pre-collect package IDs for banking, transit, or utility applications: the default-allow model automatically permits standard Play Store apps to install and function normally without code edits.
2. Review `AppBlocklist.DENYLIST_PACKAGES` to verify that all unwanted social feeds, video apps, or specific OEM browsers are represented before compiling the final APK.

### Factory Reset & Initial Onboarding
1. Reset the Android device to clear all user data and existing policies.
2. From the initial **Welcome** / **Start** screen, tap the blank space around the title **6 times in rapid succession**.
3. When the setup camera launches, connect to the local Wi-Fi subnet shared by the Ubuntu machine (`http://${LOCAL_SERVER_IP}:8080`).
4. Align the device camera with the terminal QR code generated by `qrencode`. The system will download the signed APK, verify its certificate checksum, and assign Device Owner management rights.

### System Verification Checklist
- [ ] **System application validation:** Confirm Google Chrome, YouTube, and default OEM browser packages are disabled or hidden.
- [ ] **Targeted denylist & browser interception enforcement:** Install any banking app or daily utility from the Google Play Store and verify it installs and runs normally; then attempt installing a denylisted social media app (e.g., Instagram, Reddit) or third-party web browser (e.g., Firefox) and verify immediate suspension and hiding.
- [ ] **Communication and utility functions:** Confirm WhatsApp, Beeper, dialer, camera, and navigation systems work normally.
- [ ] **Blocklist host filtering:** Open the internal WebView browser and navigate to a known social media or gambling site; verify the domain is blocked with an empty response.
- [ ] **Network and accessory routing:** Connect the handset to an automobile head unit via USB or wireless pairing; confirm Android Auto projection initializes cleanly without local VPN interference.
- [ ] **Build server cleanup:** Stop the temporary Python HTTP server on the Ubuntu workstation (`Ctrl+C`).