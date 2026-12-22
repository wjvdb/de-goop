# de-goop

Android Device Owner "dumbphone" MDM: QR provisioning, app denylist enforcement,
a filtered WebView browser, Chrome URL blocking, and silent app installation
from a local server. Works on Linux, macOS, and Windows.

## Quick start (one time)

Prerequisites: **Python 3** and a **JDK** (Java 17+). The setup script checks for them and
offers to install them automatically if they are missing (Homebrew on macOS, your package
manager on Linux, winget on Windows) — or shows manual install commands if you decline.

**macOS / Linux:**

```bash
curl -LO https://github.com/wjvdb/de-goop/releases/latest/download/setup.sh
chmod +x setup.sh && ./setup.sh
```

**Windows (PowerShell):**

```powershell
iwr -useb https://github.com/wjvdb/de-goop/releases/latest/download/setup.ps1 -OutFile setup.ps1
powershell -ExecutionPolicy Bypass -File .\setup.ps1
```

The script auto-generates your signing key, signs the app, starts the server on
port 4466, and opens the browser with the provisioning QR code. Then factory-reset
the phone, tap the welcome title 6 times, and scan the QR.

Full details: [guide.md](guide.md).

## Layout

- `server.py` — provisioning & managed-APK HTTP server (port 4466)
- `dumbphone-dpc/` — Android Device Owner app (Kotlin/Gradle)
- `setup.sh` / `setup.ps1` — one-time setup for macOS/Linux and Windows
- `guide.md` — full guide

Signing keys, APKs and downloaded blocklists are intentionally not committed.
