<div align="center">

# de-goop

### Keep the smartphone you already own. Ditch the brain rot.

**Turn any Android phone into a real, un-bypassable dumbphone** — using Android's built-in Device Owner (MDM) mode, managed locally from your own computer.

No overpriced brick phone. No monthly subscription. No "Ignore limit for 15 minutes" button.

[Latest Release](https://github.com/wjvdb/de-goop/releases/latest) • [Quick Start](#-quick-start) • [Full Guide](guide.md)

![Platform: Android](https://img.shields.io/badge/Phone-Android_Device_Owner-3DDC84?style=flat-square&logo=android&logoColor=white)
![Host: macOS | Linux | Windows](https://img.shields.io/badge/Host-macOS%20%7C%20Linux%20%7C%20Windows-555555?style=flat-square)
![Release](https://img.shields.io/github/v/release/wjvdb/de-goop?style=flat-square&color=blue)

</div>

---

## Quick Start


## **[CLICK HERE TO START](https://wjvdb.github.io/de-goop/)**

> **Fastest option (no computer needed):** open the QR provisioning page and scan the QR on the phone.

> **What gets blocked on a fresh install?** See [whatblock.md](whatblock.md).

> **Privacy disclaimer — Android's "your data may not be private" warning:** during Device Owner
> enrollment Android warns that your data may not be private, because a Device Owner *could*
> manage the device. **That is not the case with de-goop.** There is no company, no account, no
> remote admin, no telemetry, and no server collecting anything. All blocking, DNS filtering, and
> enforcement run locally on your phone, and **your personal data never leaves your phone** — the
> only network traffic is downloading the public hosts blocklist and the updates you choose to install.

> **Heads-up: localhosting is unstable from January 1, 2027 and deprecated from March 1, 2027.**
> The self-hosted localhost provisioning server (`setup.sh` / `setup.ps1` on port `4466`)
> stops being maintained from that date — enroll with **ADB** (below) or the **QR provisioning
> page** instead. Back up anything you care about first.


> QR enrollment only works on a freshly wiped phone but the ADB path below does **not** require a factory reset.

### 1. Enroll with ADB (recommended)

If USB debugging is enabled and **no Google/Samsung account is signed in** on the phone (Settings → Accounts must be empty), you can enroll with adb instead of factory-resetting:

**macOS / Linux:**
```bash
adb install -r "$HOME/de-goop-mdm/dumbphone-dpc.apk" && adb shell dpm set-device-owner com.local.dumbphonedpc/.DumbphoneDeviceAdminReceiver
```

**Windows (PowerShell):**
```powershell
adb install -r "$env:USERPROFILE\de-goop-mdm\dumbphone-dpc.apk"
if ($LASTEXITCODE -eq 0) { adb shell dpm set-device-owner com.local.dumbphonedpc/.DumbphoneDeviceAdminReceiver }
```

`$HOME/de-goop-mdm/dumbphone-dpc.apk` is the signed APK produced by the setup script — or download the latest from the [release page](https://github.com/wjvdb/de-goop/releases/latest). Once Device Owner is set, `DISALLOW_DEBUGGING_FEATURES` locks adb out by design.

### 2. Self-hosted setup (deprecated from March 1, 2027)

*Unstable from January 1, 2027. Kept for users who still need an unreleased, locally signed build — not the recommended path going forward.*

**Prerequisites**

You need **Python 3** and a **JDK (Java 17+)**. Don't have them? No worries—the setup script checks for both and offers to install them automatically (via Homebrew on macOS, your package manager on Linux, or `winget` on Windows), or prints manual commands if you prefer.

**Run the setup script on your computer**

**macOS / Linux (terminal):**
```bash
curl -LO https://github.com/wjvdb/de-goop/releases/latest/download/setup.sh
chmod +x setup.sh && ./setup.sh
```

**Windows (PowerShell):**
```powershell
iwr -useb https://github.com/wjvdb/de-goop/releases/latest/download/setup.ps1 -OutFile setup.ps1
powershell -ExecutionPolicy Bypass -File .\setup.ps1
```

The script automatically:
1. Generates your personal signing key
2. Signs the Android Device Owner app
3. Starts the local provisioning server on port `4466`
4. Opens your browser with a provisioning **QR code**

**Provision your Android phone**

1. **Factory-reset** your phone.
2. On the very first **Welcome** screen, **tap the welcome title 6 times** to unlock QR provisioning.
3. **Scan the QR code** in your browser—and let `de-goop` take it from there.

For day-to-day management, configuring blocklists, and troubleshooting, head to **[guide.md](guide.md)**.

---

## Preview

<p align="center">
  <img src="docs/app-screenshot.jpg" alt="de-goop on the phone" height="620" />
  <img src="docs/server-screenshot.jpg" alt="de-goop provisioning server" height="620" />
</p>

<p align="center"><sub>On the left: the on-device admin app. On the right: the local provisioning dashboard that generates the QR.</sub></p>

---

## Why not just buy a dumbphone (or install an app blocker)?

Buying a dedicated dumbphone usually means paying extra to lose good cameras, maps, banking, and group chats. Installing a regular screen-time app or minimalist launcher usually lasts three days—until boredom wins and you turn it off in Settings.

**`de-goop` takes the middle road:** you keep the hardware and the essential tools you actually need, and strip out the distraction "goop" at the **system level**.

Android ships with enterprise management (MDM) built right in—the same lock-down tools companies use on work phones. With `de-goop`, **you** are the IT admin, running a lightweight local server on your own machine. No root, no custom ROM, no cloud account, and no third party peeking at your phone.

---

## What you get

- **Real enforcement, not willpower** — Device Owner mode locks down an app denylist so distracting apps can't just creep back on during a weak moment.
- **Local DNS VPN + VPN-off mode** — Filter distractions locally at the network level, with a VPN-off mode when you need it.
- **Chrome URL blocking & network-wide DNS filtering** — Chrome enforces a managed `URLBlocklist` while the local DNS VPN filters hosts across the phone.
- **Silent app installs from your own server** — Push only the apps you approve straight from your computer (HTTP server on port `4466`).
- **Self-update from GitHub releases** — The app can check the latest release and update in place via the Updates tab.
- **100% yours & self-hosted** — Your signing key is generated locally on your computer. Signing keys, APKs, and downloaded blocklists stay out of git.
- **Works everywhere** — Setup runs on macOS, Linux, and Windows.

---

## Repository Layout

| Path | What it does |
| --- | --- |
| `dumbphone-dpc/` | Android Device Owner app (Kotlin / Gradle) |
| `server.py` | Local provisioning & managed-APK HTTP server (port `4466`) |
| `setup.sh` / `setup.ps1` | One-time setup scripts for macOS/Linux and Windows |
| `guide.md` | Full walkthrough and reference guide |

*Signing keys, APKs, and downloaded blocklists are intentionally excluded from the repository.*

---

## Who is this for?

- People eyeing a dumbphone who still need modern camera quality, maps, or essential apps.
- Anyone who keeps bypassing regular app blockers and screen-time timers.
- Tinkerers and privacy-minded folks who want **local-only control** without handing admin access on their phone to a cloud service or paying a subscription.

---

## Credits

- The local DNS filtering/VPN is based on and inspired by **[DNSNet](https://github.com/t895/DNSNet)** by [t895 (Charles Lombardo)](https://github.com/t895) (GPL-3.0). The design is borrowed; the implementation (Kotlin + the Rust tunnel core, written specifically for this project) is original work and is not a fork of DNSNet.
- **QR code generation** — server-side QR codes use [Nayuki's QR Code Generator library](https://www.nayuki.io/page/qr-code-generator-library) (MIT), vendored into `server.py`. In-app invite and blocklist export QR codes use [ZXing](https://github.com/zxing/zxing) core 3.5.3 (Apache 2.0).
- **Hosts blocklist data** — downloaded at runtime by the app (never bundled with this repo) from **[Steven Black's unified hosts](https://github.com/StevenBlack/hosts)**, licensed MIT.
- **Rust DNS core** — the `rust/degoop-dns` crate is original Rust code written for this project; see that directory for its own header comments about the design it borrows from DNSNet.

## License

The de-goop project is licensed under the MIT License — see [LICENSE](LICENSE).
Third-party components keep their own licenses, as noted in Credits.

## Use

de-goop is a personal tool. Use it on your own phones, with your own data, and with
the owner's permission if you are helping someone else set one up. Don't enroll phones
that aren't yours, don't share the provisioning QR code or local server URL with others,
and don't collect or keep enrollment data for devices you don't own.
