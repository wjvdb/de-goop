# de-goop — quick start

de-goop turns an Android phone into a locked-down "dumbphone" using a Device Owner MDM.
One command sets up the server on your computer; then you enroll the phone with a QR code.

## What you need

- **Python 3** and a **JDK** (Java 17+, includes `keytool`)
- A Windows, macOS, or Linux computer that will stay on the same Wi-Fi network as the phone

The setup script checks for both and **offers to install them automatically** if they are
missing (macOS: Homebrew, Linux: your package manager with sudo, Windows: winget).
Answer **n** at the prompt to install them yourself — the script will show you the manual
install commands and stop.

That's it. The setup script handles everything else: it downloads the Android build tools,
generates your own signing key, signs the app, starts the server, and opens the browser for you.

## One-time setup

**macOS / Linux:**

```bash
curl -LO https://github.com/wjvdb/de-goop/releases/latest/download/setup.sh
chmod +x setup.sh
./setup.sh
```

**Windows (PowerShell):**

```powershell
iwr -useb https://github.com/wjvdb/de-goop/releases/latest/download/setup.ps1 -OutFile setup.ps1
powershell -ExecutionPolicy Bypass -File .\setup.ps1
```

The script will:

1. Create `~/de-goop-mdm/` (or `%USERPROFILE%\de-goop-mdm`) and generate a **new signing key** for you.
2. Download and sign the de-goop app (`dumbphone-dpc.apk`).
3. Start the provisioning server on **port 4466**.
4. **Open your browser** to `http://localhost:4466` — the QR code is there.

Keep this computer on and connected to the same Wi-Fi as the phone while enrolling.

## Enroll the phone

1. **Factory reset** the phone (or use a fresh one) so it shows the welcome/setup screen.
2. On the welcome screen, tap the title area **6 times quickly** to open the QR setup camera.
3. Connect to Wi-Fi, then **scan the QR code** shown in your browser.
4. The phone downloads de-goop, becomes Device Owner, and locks down.

After enrollment, open **de-goop** on the phone — your Device Owner policy app and MDM apps manager:

- **Server / F-Droid / Invite** tabs: install approved APKs from your local server, browse F-Droid, or host the provisioning page for a friend.
- **DNS VPN toggle**: on by default, routing DNS through a local VPN with the Steven Black hosts blocklist (ads, malware, porn, gambling); WhatsApp/Signal and Android Auto are allowed. **Turn off VPN (filtered DNS only)** switches to strict Control D filtered Private DNS without an always-on VPN.
- **Factory reset phone**: starts a **168-hour** countdown (raisable in 24-hour steps, never lowered), followed by a 24-hour window. When the window opens, de-goop shows a 30-second "please stick around" prompt before enabling the reset button; **I'll stay** cancels it.
- **My blocks** — block apps, track screen time per app, and block sites in Chrome — see below.
- `DISALLOW_CONFIG_DATE_TIME` is enforced only during the factory-reset countdown.

## My blocks — blocking apps, time-usage warnings, sites in Chrome

The **My blocks** tab sets the guardrails:

**Block apps.** Each installed app shows a **Block now** button; two confirmations later it
is permanently blocked (the app stays suspended and cannot be removed in de-goop). The card
also shows whether the block comes from built-in policy or from you.
Built-in policy already blocks social/media apps, third-party browsers, Tor Browser and
Tor Browser Alpha; WhatsApp/Telegram, Secure SMS, Google Maps, Play Store and the launcher,
System UI and setup-wizard components are never blocked. Your permanent blocks stick —
de-goop re-applies them on every policy sweep.

**Screen-time warnings (30-minute limit).** Tap **Watch 30 min** on an app to arm the
limit. Usage access must be granted first — de-goop will prompt you to turn it on
(Settings → Usage access). The card shows how much time you've used the app over the last 24 hours. Once an app crosses **30 minutes** of screen time over the last 24 hours,
de-goop nags once per app:
"Permanently block this app?" — or not: open My blocks, block the app, or just stop
watching. The prompt fires for user-installed apps, Chrome, and any app you explicitly
watch.

**Block sites in Chrome.** Chrome is kept (it is the System WebView provider, so it is
hidden instead of suspended) and is locked down with a managed **URLBlocklist**: a set of
default social/streaming domains (YouTube, Netflix, X, Instagram, TikTok, Facebook,
Reddit, Snapchat, Twitch, Vimeo, … — see the app source) plus anything you add yourself with the
**Block a website in Chrome** field — enter a bare domain, e.g. `example.com` (all
subdomains are blocked). Chrome is also configured at the MDM level: no NTP feed
suggestions, notifications disabled, SafeSearch and YouTube restricted mode forced on,
and Chrome's built-in DNS-over-HTTPS and async DNS client are disabled so lookups go
through the Android resolver into the local DNS filter.

**Note the split:** Chrome is unusable as a browser (hidden + URLBlocklist) yet still
works for in-app WebViews; every other browser is blocked entirely.

## Invite a friend (no computer needed)

de-goop can host the provisioning page **on the phone itself**. Open de-goop →
**Invite friend** tab → **Start hosting**. It shows a QR code and a local URL; the other
phone (same Wi-Fi) can scan the QR during setup, or open the URL to download the app
directly. Tap **Stop hosting** when done. The host phone must stay awake while hosting.

## Updating

Re-run the setup script any time — it re-signs and restarts the server. On the phone, open
de-goop and use **Update** to install the newest version in place.

## Configuration (optional)

Environment variables customize locations:

| Variable | Default | Purpose |
| --- | --- | --- |
| `DEGOOP_HOME` | `~/de-goop-mdm` | Data dir: APK, keys, `apks/`, logs |
| `MDM_PORT` | `4466` | Server port |
| `ANDROID_HOME` | auto-detected | Android SDK, used for `aapt2`/`apksigner` |

Drop extra APKs (or folders with `base.apk` + splits) into `$DEGOOP_HOME/apks/` and they
appear in de-goop's app list.

## Security notes

- Your signing key is generated locally and never leaves your machine. Keep
  `$DEGOOP_HOME/degoop-release.jks` safe — it signs all future updates.
- The server is a plain HTTP server on your LAN; don't expose port 4466 to the internet.
- `DISALLOW_FACTORY_RESET` and `DISALLOW_DEBUGGING_FEATURES` are enforced after enrollment;
  recovery-mode wipe still works if you ever need to reset the phone.

## License & use

de-goop is a personal tool: use it on your own phones and with your own data. It is
licensed MIT — see the [LICENSE](LICENSE) file in the repository. Download the hosts
blocklist at runtime as documented (see the README), don't redistribute it, and don't
enroll anyone else's device without their permission.
